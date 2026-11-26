package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.domain.model.FtpEndpoint;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPReply;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;

/**
 * commons-net 3.9 实现：连接/登录失败抛带关键字的 IOException，
 * 供 FtpFailurePolicy 分类（Login incorrect / timeout / refused 等）。
 */
@Slf4j
public class CommonsNetFtpOperations implements FtpOperations {

    private final FTPClient client = new FTPClient();

    /** 下载限速注册表（可空：仅测试直接构造时为 null，生产由工厂注入） */
    private final ThrottleRegistry throttleRegistry;

    /** 本会话端点键（host:port，限速桶查找键）；connectAndLogin 前为 null */
    private String endpointKey;

    public CommonsNetFtpOperations(ThrottleRegistry throttleRegistry) {
        this(throttleRegistry, null);
    }

    /**
     * F9：注入进展心跳触碰（scanProgress::touch）——经解析器工厂挂到
     * LIST 逐行读取上，单目录长列举期间看门狗也能看到推进；null＝不挂
     * （测试直连构造，行为与接入前一致）
     */
    public CommonsNetFtpOperations(ThrottleRegistry throttleRegistry, Runnable progressTick) {
        this.throttleRegistry = throttleRegistry;
        if (progressTick != null) {
            client.setParserFactory(new ProgressReportingParserFactory(progressTick));
        }
    }

    @Override
    public void connectAndLogin(FtpEndpoint endpoint) throws IOException {
        client.setControlEncoding(endpoint.getControlEncoding());
        client.setConnectTimeout(endpoint.getConnectTimeoutMs());
        client.setDefaultTimeout(endpoint.getSocketTimeoutMs());
        client.setDataTimeout(Duration.ofMillis(endpoint.getDataTimeoutMs()));
        client.connect(endpoint.getHost(), endpoint.getPort());
        // 10-15 xxx1 扣留实证：setDefaultTimeout 只经 _connectAction_ 上 socket，
        // 生产复用会话上读 LIST 完成响应仍可无限等（readLine 永卡、fc 零递增、
        // 栈纹丝 30s×2）。connect 后显式 setSoTimeout 直改已建控制 socket，
        // 半开连接 60s 必抛 SocketTimeoutException 走块重试（下载零容忍不变量保持）
        client.setSoTimeout(endpoint.getSocketTimeoutMs());
        if (!FTPReply.isPositiveCompletion(client.getReplyCode())) {
            client.disconnect();
            throw new IOException("FTP connect refused (421), host=" + endpoint.getHost()
                    + " reply=" + client.getReplyCode());
        }
        if (!client.login(endpoint.getUsername(), endpoint.getPassword())) {
            client.logout();
            client.disconnect();
            throw new IOException("Login incorrect (530 authentication failed), user="
                    + endpoint.getUsername() + "@" + endpoint.getHost());
        }
        client.setFileType(FTP.BINARY_FILE_TYPE);
        if (endpoint.isPassiveMode()) {
            client.enterLocalPassiveMode();
        }
        this.endpointKey = endpoint.getHost() + ":" + endpoint.getPort();
    }

    @Override
    public FTPFile[] listFiles(String remoteDirectory) throws IOException {
        FTPFile[] files = client.listFiles(remoteDirectory);
        if (files == null) {
            throw new IOException("LIST failed (550 permission denied or timeout): " + remoteDirectory);
        }
        return files;
    }

    @Override
    public InputStream openRetrieveStream(String remotePath) throws IOException {
        InputStream stream = client.retrieveFileStream(remotePath);
        if (stream == null) {
            throw new IOException("RETR failed (550 permission denied): " + remotePath);
        }
        // 限速桶按端点 host:port 查找；未配置限速的端点原样返回（零行为变化）
        if (throttleRegistry == null) {
            return stream;
        }
        return throttleRegistry.wrap(endpointKey, stream);
    }

    @Override
    public boolean completePendingCommand() throws IOException {
        return client.completePendingCommand();
    }

    @Override
    public long size(String remotePath) throws IOException {
        String size = client.getSize(remotePath);
        if (size == null || size.isEmpty()) {
            return -1L;
        }
        try {
            return Long.parseLong(size.trim());
        } catch (NumberFormatException e) {
            return -1L; // 服务器返回非常规 SIZE 值：视为不支持复核
        }
    }

    @Override
    public void setRestartOffset(long offset) {
        client.setRestartOffset(offset);
    }

    @Override
    public boolean isConnected() {
        return client.isConnected();
    }

    /** 会话池借出前验活：NOOP 一趟往返，失败（含异常）即 false */
    @Override
    public boolean probeAlive() {
        try {
            return client.sendNoOp();
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public void closeQuietly() {
        try {
            if (client.isConnected()) {
                client.logout();
            }
        } catch (IOException e) {
            log.debug("FTP logout 失败（忽略）", e);
        } finally {
            try {
                client.disconnect();
            } catch (IOException e) {
                log.debug("FTP disconnect 失败（忽略）", e);
            }
        }
    }
}
