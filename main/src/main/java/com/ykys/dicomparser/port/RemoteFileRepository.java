package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.TransferReceipt;

import java.io.Closeable;
import java.nio.file.Path;
import java.util.List;

/**
 * 远端文件端口（代码设计 5.3）。一个扫描方法调用独占一个 FtpSession；
 * 下载按检查批开 DownloadSession——批内多文件复用同一条连接（F-06），
 * 不允许多个线程并发使用同一个 FTP 连接。
 */
public interface RemoteFileRepository {

    /** 单次扫描条目缺省上限：下载侧双扫/检查级扫描沿用（v6.1 前为 10 万常量） */
    int DEFAULT_SCAN_ENTRY_LIMIT = 200_000;

    /**
     * 递归扫描 remoteRoot（DWD SERIESPATH 规范化后的绝对目录），
     * 返回按 RemoteFileKey 排序的快照条目（目录项含 directory=true）。
     * 键 = 相对端点根（endpoint.remoteRoot），同一检查多次列根扫描不冲突；
     * remoteRoot 必须位于端点根内。任一目录列举失败整个快照失败（RemoteScanException）；
     * 条目超过 entryLimit 抛 RemoteScanLimitException（调用方走 SPLIT 劈分，v6.1）。
     */
    List<RemoteFileSnapshot> scanTree(FtpEndpoint endpoint, String remoteRoot, int entryLimit);

    /** 两参形态：下载侧与检查级扫描沿用缺省上限 */
    default List<RemoteFileSnapshot> scanTree(FtpEndpoint endpoint, String remoteRoot) {
        return scanTree(endpoint, remoteRoot, DEFAULT_SCAN_ENTRY_LIMIT);
    }

    /**
     * 单层列目录（v6.1 块枚举用）：返回该目录下的直接子项（文件+目录），
     * 按名字排序；./.. 与非法名过滤、符号链接拒绝语义与 scanTree 一致。
     */
    List<RemoteFileSnapshot> listDirectory(FtpEndpoint endpoint, String absoluteDir);

    /**
     * 打开批下载会话（F-06）：一个检查批独占一条 FTP 连接，批内多文件复用，
     * 惰性建连（首批无可下文件则零登录）；连接中途失效由实现方重连一次并
     * 重传当前文件，仍失败抛 TransferVerificationException（语义同单文件下载）。
     * 会话由打开线程独占（5.3 属主约束），close 幂等。
     */
    DownloadSession openDownloadSession(FtpEndpoint endpoint);

    /** 批下载会话：流式计算 SHA-256 与实际字节数，复核远端 SIZE，任何不符抛异常 */
    interface DownloadSession extends Closeable {

        /** 下载单文件到 .part；失败语义与旧单文件下载一致（整批将重试） */
        TransferReceipt download(RemoteFileSnapshot source, Path partFile);

        @Override
        void close();
    }
}
