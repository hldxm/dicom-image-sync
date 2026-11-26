package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.domain.model.FtpEndpoint;
import org.apache.commons.net.ftp.FTPFile;

import java.io.IOException;
import java.io.InputStream;

/**
 * FTP 底层操作 SPI：隔离 commons-net FTPClient，便于用假实现单测
 * 递归扫描/下载/复核语义（真实连通性属组件测试与部署预检）。
 */
public interface FtpOperations {

    /** 连接 + 登录 + 二进制 + 被动模式 + 超时；失败抛 IOException（保留关键字供分类） */
    void connectAndLogin(FtpEndpoint endpoint) throws IOException;

    /** 列目录；服务端错误时抛 IOException，不得返回 null 伪装成空目录 */
    FTPFile[] listFiles(String remoteDirectory) throws IOException;

    /** 打开下载流；调用方负责关闭流并随后调用 completePendingCommand */
    InputStream openRetrieveStream(String remotePath) throws IOException;

    /** 完成上一条传输命令；false 视为传输未完成 */
    boolean completePendingCommand() throws IOException;

    /** SIZE 复核；服务器不支持时返回 -1 */
    long size(String remotePath) throws IOException;

    /** 设置下次 RETR 的断点偏移（REST）；0 恢复从头传输 */
    void setRestartOffset(long offset);

    boolean isConnected();

    /**
     * 活性探测（会话池借出前用）：发一条轻量命令（NOOP）验连接半开状态。
     * 缺省恒真（假实现/无池场景零干扰）；失败应返回 false 而非抛异常。
     */
    default boolean probeAlive() {
        return true;
    }

    /** 登出并断开，任何异常吞掉（用于 finally） */
    void closeQuietly();
}
