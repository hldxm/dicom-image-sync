package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.application.support.SyncMetrics;
import com.ykys.dicomparser.config.SyncFtpSessionPoolProperties;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import org.apache.commons.net.ftp.FTPFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话池借还语义（假连接工厂，无网络）：干净连接跨 acquire 复用、
 * IO 异常/传输未确认置脏真关不回池、闲置借出前 NOOP 验活、
 * 桶键凭据隔离、桶满/停用/禁用的回退行为、新建失败真关上抛。
 */
class FtpSessionPoolTest {

    private static final FtpEndpoint ENDPOINT = FtpEndpoint.builder()
            .endpointId("e1").host("ftp.test").port(21)
            .username("u").password("p").build();

    private SyncFtpSessionPoolProperties properties;
    private List<FakeFtpOperations> created;
    private FtpSessionPool pool;

    @BeforeEach
    void setUp() {
        properties = new SyncFtpSessionPoolProperties();
        created = new ArrayList<>();
        pool = new FtpSessionPool(properties, () -> {
            FakeFtpOperations fake = new FakeFtpOperations();
            created.add(fake);
            return fake;
        }, new SyncMetrics());
    }

    private FtpSessionPool.PooledFtpOperations acquire() throws IOException {
        FtpOperations ops = pool.acquire(ENDPOINT);
        assertTrue(ops instanceof FtpSessionPool.PooledFtpOperations, "启用池时一律包装借出");
        return (FtpSessionPool.PooledFtpOperations) ops;
    }

    @Test
    void cleanCloseIsReusedAcrossAcquires() throws IOException {
        acquire().closeQuietly();
        FtpSessionPool.PooledFtpOperations second = acquire();
        second.listFiles("/x");
        second.closeQuietly();

        assertEquals(1, created.size(), "干净归还后复用同一物理连接");
        assertEquals(1, created.get(0).logins, "第二次借出零登录");
        assertEquals(0, created.get(0).hardCloses, "干净连接未被真关");
    }

    @Test
    void ioFailureMarksDirtyAndNextAcquireOpensFresh() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        created.get(0).failList = true;
        assertThrows(IOException.class, () -> first.listFiles("/boom"));
        first.closeQuietly(); // 脏：真关不回池

        FtpSessionPool.PooledFtpOperations second = acquire();

        assertEquals(2, created.size(), "脏连接不回池，重新建连");
        assertEquals(1, created.get(0).hardCloses, "脏连接被真关");
        assertEquals(1, created.get(1).logins);
    }

    @Test
    void completePendingCommandFalseMarksDirty() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        created.get(0).completeResult = false;
        first.completePendingCommand();
        first.closeQuietly();

        assertEquals(1, created.get(0).hardCloses, "传输未确认的连接不回池");
        acquire();
        assertEquals(2, created.size(), "下任借到全新连接");
    }

    @Test
    void idleConnectionProbedBeforeBorrowAndProbeFailureDiscards() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        first.closeQuietly();
        // 篡改归还时刻=模拟已闲置超过探活阈值（30s 缺省）
        first.carrier.idleSinceMillis -= 60_000L;
        created.get(0).probeResult = false;

        FtpSessionPool.PooledFtpOperations second = acquire();

        assertEquals(1, created.get(0).probes, "长闲置借出前 NOOP 验活");
        assertEquals(1, created.get(0).hardCloses, "验活失败丢弃");
        assertEquals(2, created.size(), "换新连接");
        assertEquals(1, created.get(1).logins);
    }

    @Test
    void idleConnectionProbePassReusesWithoutNewLogin() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        first.closeQuietly();
        first.carrier.idleSinceMillis -= 60_000L; // 超阈值但验活通过

        FtpSessionPool.PooledFtpOperations second = acquire();

        assertEquals(1, created.size(), "验活通过即复用");
        assertEquals(1, created.get(0).probes);
        assertEquals(1, created.get(0).logins, "零重复登录");
    }

    @Test
    void staleBeyondMaxIdleEvictedWithoutProbe() throws IOException {
        properties.setMaxIdleSeconds(60);
        FtpSessionPool.PooledFtpOperations first = acquire();
        first.closeQuietly();
        first.carrier.idleSinceMillis -= 120_000L; // 超最长保留

        FtpSessionPool.PooledFtpOperations second = acquire();

        assertEquals(0, created.get(0).probes, "超期直接回收，不再费探活往返");
        assertEquals(2, created.size());
    }

    @Test
    void shortIdleBorrowSkipsProbe() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        first.closeQuietly();
        FtpSessionPool.PooledFtpOperations second = acquire();
        assertEquals(0, created.get(0).probes, "连续快节奏借出零探活开销");
        assertEquals(1, created.size());
    }

    @Test
    void disabledPoolOpensFreshEveryTime() throws IOException {
        properties.setEnabled(false);
        FtpOperations first = pool.acquire(ENDPOINT);
        first.closeQuietly();
        FtpOperations second = pool.acquire(ENDPOINT);
        second.closeQuietly();

        assertEquals(2, created.size(), "禁用=现状行为：每次新建");
        assertEquals(1, created.get(0).hardCloses);
        assertEquals(1, created.get(1).hardCloses, "禁用时 close 即真关");
    }

    @Test
    void bucketsIsolatedByCredentials() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        first.closeQuietly();

        FtpEndpoint otherUser = FtpEndpoint.builder()
                .endpointId("e2").host("ftp.test").port(21)
                .username("other").password("p").build();
        FtpOperations second = pool.acquire(otherUser);

        assertEquals(2, created.size(), "同服务器不同账号各自建连，绝不互借");
        second.closeQuietly();
        assertEquals(0, created.get(0).hardCloses + created.get(1).hardCloses,
                "两桶各自干净归还（零真关）");
    }

    @Test
    void bucketOverflowClosesOnReturn() throws IOException {
        properties.setMaxPerEndpoint(1);
        FtpSessionPool.PooledFtpOperations first = acquire();
        FtpSessionPool.PooledFtpOperations second = acquire(); // 借出两条
        first.closeQuietly();  // 入桶（1/1）
        second.closeQuietly(); // 桶满真关

        assertEquals(1, created.get(1).hardCloses, "桶满归还真关不阻塞");
        FtpSessionPool.PooledFtpOperations third = acquire();
        assertEquals(2, created.size(), "第三次借出命中桶内第一条（零新建）");
    }

    @Test
    void factoryBorrowsFromPoolAndKeepsFailureMessageKeywords() throws IOException {
        CommonsNetFtpSessionFactory factory = new CommonsNetFtpSessionFactory(pool);
        try (FtpSession session = factory.open(ENDPOINT)) {
            session.listFiles("/a");
        }
        try (FtpSession session = factory.open(ENDPOINT)) {
            session.listFiles("/b");
        }
        assertEquals(1, created.size(), "工厂路径借还走池：零重复登录");

        FakeFtpOperations[] holder = new FakeFtpOperations[1];
        FtpSessionPool failing = new FtpSessionPool(properties, () -> {
            holder[0] = new FakeFtpOperations();
            holder[0].failLogin = true;
            return holder[0];
        }, new SyncMetrics());
        com.ykys.dicomparser.common.InitialFtpException ex = assertThrows(
                com.ykys.dicomparser.common.InitialFtpException.class,
                () -> new CommonsNetFtpSessionFactory(failing).open(ENDPOINT));
        assertTrue(ex.getMessage().contains("ftp.test:21"), "端点坐标进消息");
        assertTrue(ex.getMessage().contains("Login incorrect"),
                "失败关键字保留供 FtpFailurePolicy 分类");
    }

    @Test
    void destroyClosesIdleAndLaterReturnsCloseToo() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();  // created[0]
        FtpSessionPool.PooledFtpOperations active = acquire(); // created[1] 借出中
        first.closeQuietly(); // created[0] 干净归还入桶（空闲）

        pool.destroy();

        assertEquals(1, created.get(0).hardCloses, "空闲连接销毁期真关");
        active.closeQuietly();
        assertEquals(1, created.get(1).hardCloses, "停用后归还即真关");
    }

    @Test
    void connectFailureClosesRawAndPropagates() {
        FakeFtpOperations[] holder = new FakeFtpOperations[1];
        FtpSessionPool failing = new FtpSessionPool(properties, () -> {
            holder[0] = new FakeFtpOperations();
            holder[0].failLogin = true;
            return holder[0];
        }, new SyncMetrics());
        assertThrows(IOException.class, () -> failing.acquire(ENDPOINT));
        assertEquals(1, holder[0].hardCloses, "登录失败的半建连接真关后再上抛");
    }

    // ===== 20260927 外审 P1 回归：在途传输（RETR 已开、完成确认未至）关闭必须真关 =====

    @Test
    void retrInterruptedBeforeConfirmNeverReturnsToPool() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        created.get(0).retrReadFails = true;
        FtpSession session = new FtpSession(first, ENDPOINT);
        Path part = Files.createTempFile("pool-p1-", ".part");
        assertThrows(IOException.class, () -> session.downloadTo("/a/1.dcm", part));
        session.close(); // 池化下 close=归还；读流中途失败已跳过完成确认，必须真关
        Files.deleteIfExists(part);

        assertEquals(1, created.get(0).hardCloses, "在途传输异常关闭=真关不回池");
        acquire();
        assertEquals(2, created.size(), "重试借到全新连接，而非 LIFO 借回毒连接");
    }

    @Test
    void localFileOpenFailureAfterRetrDiscardsConnection() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        FtpSession session = new FtpSession(first, ENDPOINT);
        Path badPart = Paths.get("no-such-dir-p1", "1.part");

        assertThrows(IOException.class, () -> session.downloadTo("/a/1.dcm", badPart));
        session.close();

        assertEquals(1, created.get(0).hardCloses,
                "RETR 打开后本地文件打开失败同样绕过完成确认：真关");
        acquire();
        assertEquals(2, created.size());
    }

    @Test
    void confirmedTransferClearsPendingAndPoolStaysReusable() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        FtpSession session = new FtpSession(first, ENDPOINT);
        Path part = Files.createTempFile("pool-ok-", ".part");
        session.downloadTo("/a/1.dcm", part); // 空流读到 EOF + 确认成功
        session.close();
        Files.deleteIfExists(part);

        assertEquals(0, created.get(0).hardCloses, "确认成功=干净归还");
        acquire();
        assertEquals(1, created.size(), "正常路径复用不受在途标记影响");
    }

    // ===== 20260927 外审 §5 回归：句柄关闭幂等（双 close / 旧句柄迟到关闭） =====

    @Test
    void doubleCloseReturnsCarrierOnlyOnce() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        first.closeQuietly();
        first.closeQuietly(); // 二次关闭：静默忽略

        acquire(); // 命中归还的载体
        acquire(); // 桶空新建

        assertEquals(2, created.size(), "二次关闭不得把载体重复入桶（否则第二次借出仍是旧连接）");
        assertEquals(0, created.get(0).hardCloses);
    }

    @Test
    void staleHandleCloseDuringNextLeaseDoesNotPollute() throws IOException {
        FtpSessionPool.PooledFtpOperations stale = acquire();
        stale.closeQuietly(); // 载体入桶
        FtpSessionPool.PooledFtpOperations next = acquire();
        assertEquals(1, created.size(), "借到同一载体");

        stale.closeQuietly(); // 旧句柄迟到关闭：不得污染 next 的租约
        next.listFiles("/x"); // next 不受影响
        next.closeQuietly();

        acquire();
        acquire();
        assertEquals(2, created.size(), "载体只被 next 归还一次（旧句柄不再归还）");
    }

    @Test
    void operationsAfterCloseAreRejected() throws IOException {
        FtpSessionPool.PooledFtpOperations first = acquire();
        first.closeQuietly();
        assertThrows(IllegalStateException.class, () -> first.listFiles("/x"));
    }

    /** 假物理连接：计数登录/真关/探活，可编程失败形态 */
    private static final class FakeFtpOperations implements FtpOperations {
        int logins;
        int hardCloses;
        int probes;
        boolean probeResult = true;
        boolean failList;
        boolean failLogin;
        boolean completeResult = true;
        /** RETR 打开成功但读流阶段抛 IO（外审 P1 的核心形态：失败发生在 open 返回之后） */
        boolean retrReadFails;

        @Override
        public void connectAndLogin(FtpEndpoint endpoint) throws IOException {
            if (failLogin) {
                throw new IOException("Login incorrect (530 authentication failed)");
            }
            logins++;
        }

        @Override
        public FTPFile[] listFiles(String remoteDirectory) throws IOException {
            if (failList) {
                throw new IOException("LIST failed (550 permission denied): " + remoteDirectory);
            }
            return new FTPFile[0];
        }

        @Override
        public InputStream openRetrieveStream(String remotePath) {
            if (retrReadFails) {
                return new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("connection reset during RETR");
                    }
                };
            }
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public boolean completePendingCommand() {
            return completeResult;
        }

        @Override
        public long size(String remotePath) {
            return -1L;
        }

        @Override
        public void setRestartOffset(long offset) {
            // 假实现：无断点续传语义（size 恒 -1，复核路径不触发）
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public boolean probeAlive() {
            probes++;
            return probeResult;
        }

        @Override
        public void closeQuietly() {
            hardCloses++;
        }
    }
}
