package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.config.SyncFtpSessionPoolProperties;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.function.Supplier;

/**
 * FTP 会话池（20260927 提速方案二，代码设计 5.3 补充）：
 * 工厂层透明复用物理连接——open 借、closeQuietly 还，上层（扫描/批快照/
 * 批下载/劈分）零改动。F-06 的批内复用之外，消灭每检查 2 次、每扫描块
 * 1 次的 connect+login+QUIT 固定开销（Serv-U 实测约 1-2 秒/次）。
 *
 * 安全不变式：
 * 1. 一条连接任一时刻只被一个线程持有（借出期间即 FtpSession 属主，
 *    5.3 独占纪律不变；归还后池才可转借）。
 * 2. 带脏或在途传输的连接绝不回池：IO 异常、completePendingCommand=false，
 *    或 RETR 已成功打开而完成确认未成功（transferPending）——中途读流、
 *    关流、写本地文件失败都会跳过完成确认，控制连接残留未消费的传输应答，
 *    回池即毒害下任借用者（重试借回毒连接、协议失步假空 LIST 污染扫描），
 *    一律真关（20260927 外审 P1）。
 * 3. 闲置超过 idle-probe 的连接借出前 NOOP 验活，失败丢弃——服务端空闲
 *    回收（Serv-U）的半开连接不在业务命令上炸失败计数。
 * 4. 桶键=host:port|username|remoteRoot：xxx5 四账号同台 Serv-U，凭据
 *    不同绝不可互借（借错=下进别人家目录）。
 * 5. 借出即发独立句柄：句柄自管关闭状态（二次 close 静默、关闭后操作
 *    响亮拒绝），旧句柄在载体转借后 close 不产生第二次归还——独占不变式
 *    不依赖上层调用纪律（20260927 外审 5 节）。
 * 关闭：destroy 置停用标记并真关全部空闲连接；借出中的由调用方既有
 * close 路径走"停用即真关"。
 */
@Component
public class FtpSessionPool implements DisposableBean {

    private final SyncFtpSessionPoolProperties properties;
    private final Supplier<FtpOperations> connectionFactory;
    private final SyncMetrics metrics;
    private final ConcurrentHashMap<String, ConcurrentLinkedDeque<PooledConnection>> buckets =
            new ConcurrentHashMap<>();
    private volatile boolean shutdown;

    /** 生产构造：物理连接=commons-net 实现（限速 wrap 语义不变）；
     *  双构造器场景显式指定装配入口（测试构造器包内可见） */
    @org.springframework.beans.factory.annotation.Autowired
    public FtpSessionPool(SyncFtpSessionPoolProperties properties,
                          ThrottleRegistry throttleRegistry,
                          com.ykys.dicomparser.application.support.ScanProgress scanProgress,
                          SyncMetrics metrics) {
        // F9：LIST 逐行心跳经 ScanProgress ThreadLocal 通道——扫描线程有
        // 绑定才触碰，下载/其他线程空操作
        this(properties, () -> new CommonsNetFtpOperations(throttleRegistry, scanProgress::touch),
                metrics);
    }

    /** 测试构造：注入假连接工厂（无网络） */
    FtpSessionPool(SyncFtpSessionPoolProperties properties,
                   Supplier<FtpOperations> connectionFactory,
                   SyncMetrics metrics) {
        this.properties = properties;
        this.connectionFactory = connectionFactory;
        this.metrics = metrics;
    }

    /**
     * 借出已连接已登录的会话句柄（每次借出新建、包住共享载体）。池停用/
     * 桶空时新建连接（行为=现状）。新建的连接/登录失败抛原始 IOException
     * （由工厂包装为 InitialFtpException，消息关键字供 FtpFailurePolicy
     * 分类，与池化前一致）。
     */
    FtpOperations acquire(FtpEndpoint endpoint) throws IOException {
        if (!properties.isEnabled() || shutdown) {
            return new PooledFtpOperations(connectNew(endpoint));
        }
        String key = bucketKey(endpoint);
        ConcurrentLinkedDeque<PooledConnection> bucket =
                buckets.computeIfAbsent(key, k -> new ConcurrentLinkedDeque<>());
        long now = System.currentTimeMillis();
        while (true) {
            PooledConnection pooled = bucket.pollLast();
            if (pooled == null) {
                break;
            }
            long idleMillis = now - pooled.idleSinceMillis;
            if (idleMillis > properties.getMaxIdleSeconds() * 1000L) {
                pooled.hardClose();
                metrics.increment("sync_ftp_pool_borrow_total", "outcome=evicted");
                continue;
            }
            if (idleMillis > properties.getIdleProbeSeconds() * 1000L
                    && !pooled.probeAlive()) {
                pooled.hardClose();
                metrics.increment("sync_ftp_pool_borrow_total", "outcome=probe-failed");
                continue;
            }
            metrics.increment("sync_ftp_pool_borrow_total", "outcome=hit");
            return new PooledFtpOperations(pooled);
        }
        metrics.increment("sync_ftp_pool_borrow_total", "outcome=miss");
        return new PooledFtpOperations(connectNew(endpoint, key));
    }

    /** 新建物理连接并登录；失败真关后原样上抛 */
    private PooledConnection connectNew(FtpEndpoint endpoint) throws IOException {
        return connectNew(endpoint, bucketKey(endpoint));
    }

    private PooledConnection connectNew(FtpEndpoint endpoint, String key) throws IOException {
        FtpOperations raw = connectionFactory.get();
        try {
            raw.connectAndLogin(endpoint);
        } catch (Exception e) {
            raw.closeQuietly();
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            }
            throw new IOException("FTP connect/login failed", e);
        }
        return new PooledConnection(raw, key);
    }

    private void release(PooledConnection carrier) {
        if (shutdown || !properties.isEnabled()) {
            carrier.hardClose();
            return;
        }
        ConcurrentLinkedDeque<PooledConnection> bucket = buckets.get(carrier.bucketKey);
        if (bucket == null || bucket.size() >= properties.getMaxPerEndpoint()) {
            carrier.hardClose();
            return;
        }
        carrier.idleSinceMillis = System.currentTimeMillis();
        bucket.offerLast(carrier);
    }

    /** 桶键：host:port|username|remoteRoot——同服务器多账号（xxx5 四码）绝不可互借 */
    static String bucketKey(FtpEndpoint endpoint) {
        String root = endpoint.getRemoteRoot() == null ? "" : endpoint.getRemoteRoot();
        return endpoint.getHost() + ":" + endpoint.getPort()
                + "|" + endpoint.getUsername() + "|" + root;
    }

    @Override
    public void destroy() {
        shutdown = true;
        for (ConcurrentLinkedDeque<PooledConnection> bucket : buckets.values()) {
            PooledConnection pooled;
            while ((pooled = bucket.poll()) != null) {
                pooled.hardClose();
            }
        }
    }

    /**
     * 载体：物理连接与其池化状态。桶内存放与流转的都是载体
     * （载体生命周期=物理连接生命周期），借出时被独立句柄包住。
     */
    static final class PooledConnection {
        final FtpOperations delegate;
        final String bucketKey;
        volatile boolean dirty;
        /** RETR 已成功打开、完成确认未至的在途标记：此后任何提前退出路径
         *  都绕过完成确认，协议状态未知，禁止回池（借由句柄关闭兜底真关） */
        volatile boolean transferPending;
        /** 归还时刻（测试可篡改模拟长闲置；借出期间无意义） */
        volatile long idleSinceMillis;

        PooledConnection(FtpOperations delegate, String bucketKey) {
            this.delegate = delegate;
            this.bucketKey = bucketKey;
        }

        /** 借出前验活（仅池在持有期间调用；失败置脏随后 hardClose） */
        boolean probeAlive() {
            try {
                if (!delegate.probeAlive()) {
                    dirty = true;
                    return false;
                }
                return true;
            } catch (RuntimeException e) {
                dirty = true;
                return false;
            }
        }

        void hardClose() {
            delegate.closeQuietly();
        }

        /** 干净、无在途传输且连接仍在，才可回池转借 */
        boolean reusable() {
            return !dirty && !transferPending && delegate.isConnected();
        }
    }

    /**
     * 借出句柄（每次借出新建，包住共享载体）：脏/在途置位于载体，句柄自管
     * 关闭状态——二次 close 静默、关闭后操作响亮拒绝（IllegalStateException），
     * 旧句柄在载体转借后 close 因自身已关不产生第二次归还。全部行为对
     * 上层透明——FtpSession/DownloadSession 语义零变化。
     */
    final class PooledFtpOperations implements FtpOperations {

        /** 载体（包内可见：测试篡改 idleSinceMillis 模拟长闲置用） */
        final PooledConnection carrier;
        private volatile boolean closed;

        PooledFtpOperations(PooledConnection carrier) {
            this.carrier = carrier;
        }

        private void assertOpen() {
            if (closed) {
                throw new IllegalStateException("FTP 会话句柄已关闭，禁止继续操作");
            }
        }

        @Override
        public void connectAndLogin(FtpEndpoint endpoint) throws IOException {
            assertOpen();
            try {
                carrier.delegate.connectAndLogin(endpoint);
            } catch (IOException e) {
                carrier.dirty = true;
                throw e;
            }
        }

        @Override
        public org.apache.commons.net.ftp.FTPFile[] listFiles(String remoteDirectory) throws IOException {
            assertOpen();
            try {
                return carrier.delegate.listFiles(remoteDirectory);
            } catch (IOException e) {
                carrier.dirty = true;
                throw e;
            }
        }

        @Override
        public InputStream openRetrieveStream(String remotePath) throws IOException {
            assertOpen();
            InputStream stream;
            try {
                stream = carrier.delegate.openRetrieveStream(remotePath);
            } catch (IOException e) {
                carrier.dirty = true;
                throw e;
            }
            // 传输已开、确认未至：此后读流/写盘任何异常都会跳过完成确认——
            // pending 在关闭路径兜底真关（不能只包 read()：本地输出流失败
            // 同样绕过完成确认）
            carrier.transferPending = true;
            return stream;
        }

        @Override
        public boolean completePendingCommand() throws IOException {
            assertOpen();
            boolean completed;
            try {
                completed = carrier.delegate.completePendingCommand();
            } catch (IOException e) {
                carrier.dirty = true;
                throw e;
            }
            if (completed) {
                carrier.transferPending = false;
            } else {
                carrier.dirty = true;
            }
            return completed;
        }

        @Override
        public long size(String remotePath) throws IOException {
            assertOpen();
            try {
                return carrier.delegate.size(remotePath);
            } catch (IOException e) {
                carrier.dirty = true;
                throw e;
            }
        }

        @Override
        public void setRestartOffset(long offset) {
            assertOpen();
            carrier.delegate.setRestartOffset(offset);
        }

        @Override
        public boolean isConnected() {
            return carrier.delegate.isConnected();
        }

        @Override
        public boolean probeAlive() {
            return carrier.probeAlive();
        }

        @Override
        public void closeQuietly() {
            if (closed) {
                return; // 二次关闭：静默忽略，绝不重复归还
            }
            closed = true;
            if (!carrier.reusable()) {
                carrier.hardClose();
                return;
            }
            release(carrier);
        }
    }
}
