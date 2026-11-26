package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.common.TransferVerificationException;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.TransferReceipt;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.net.ftp.FTPFile;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;

/**
 * 独占 FTP 会话：创建线程即唯一属主线程，任何其他线程调用直接拒绝
 * （代码设计 5.3：不允许多个线程并发调用同一个 FTPClient）。
 * 会话由 FtpBatchSnapshotAdapter 的单个公共方法持有：一次扫描/一次下载一会话。
 */
@Slf4j
public final class FtpSession implements Closeable {

    private static final int BUFFER_SIZE = 64 * 1024;

    /** 断点续传补齐轮数上限：正常一两轮补满；零进度/越线提前报，此限只兜底慢渗服务端 */
    private static final int MAX_RESUME_ROUNDS = 16;

    /** 续传连续性校验窗口上限（外审 R1）：REST 回退重读的末段字节数，
     *  实际窗口再受「已收半数」（REST 0=语义空操作，从零重发无从与本地
     *  末段比对）与「上轮实收半数」（本轮起点不晚于上轮、实发不短于上轮，
     *  窗口必能读满且本轮仍有净进展）双重收紧 */
    private static final int RESUME_OVERLAP_BYTES = 4096;

    /** F4 低辨识度扩窗上限：常规窗口全同字节（零填充/重复内容）时错位续传
     *  在均匀区不可判——扩到 min(已收, 64KB) 找辨识度；整窗仍均匀＝偏移
     *  连续性不可证明，拒绝提交（扩窗只是多重读，不占续传轮数、不计净进展） */
    private static final int RESUME_OVERLAP_MAX_BYTES = 64 * 1024;

    private final FtpOperations operations;
    private final FtpEndpoint endpoint;
    private final Thread ownerThread;

    FtpSession(FtpOperations operations, FtpEndpoint endpoint) {
        this.operations = operations;
        this.endpoint = endpoint;
        this.ownerThread = Thread.currentThread();
    }

    FtpEndpoint endpoint() {
        assertOwner();
        return endpoint;
    }

    FTPFile[] listFiles(String remoteDirectory) throws IOException {
        assertOwner();
        return operations.listFiles(remoteDirectory);
    }

    long size(String remotePath) throws IOException {
        assertOwner();
        return operations.size(remotePath);
    }

    /**
     * 流式下载到 .part：边传输边计算 SHA-256 与字节数，关闭流后
     * completePendingCommand 必须 true，再复核远端 SIZE（服务器支持时）。
     * 传输字节不足复核 SIZE 时按断点续传补齐：数据湖类虚拟 FTP 对多段
     * 上传文件 RETR-from-0 只回第一段（XXX2FTP 申请单附件实证），REST 从
     * 已收偏移继续可无缝取回余段——逐轮接力直至补满；每轮先按 overlap
     * 窗口重读比对本地末段验连续性（外审 R1：REST 被无视/错位凑满复核线
     * ＝静默拼接破损文件，计数对齐不等于内容连续）；无进度、越过复核线、
     * 窗口比对不符或轮数用尽仍按校验/复核不符抛（调用方保持观察重试）。
     *  窗口比对只是错误检测、不是完整性证明（复审 F4）：零窗走「从零整取
     *  一轮」安全回退（再遇零窗＝不可证明拒绝）；全同字节低辨识度窗口先
     *  扩窗后验；扩后仍均匀或源 SIZE 分轮变化＝偏移不可证明/基线失效，
     *  拒绝提交保持观察——绝不拿均匀区的「匹配」当连续性证据。
     */
    TransferReceipt downloadTo(String remotePath, Path partFile) throws IOException {
        assertOwner();
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 必须提供 SHA-256", e);
        }
        long total = transferRound(remotePath, partFile, false, digest, 0);
        if (!operations.completePendingCommand()) {
            throw new TransferVerificationException(
                    "FTP 传输未完成（completePendingCommand=false）: " + remotePath);
        }
        long remoteSize = operations.size(remotePath);
        if (remoteSize < 0 || total == remoteSize) {
            return new TransferReceipt(total, toHex(digest.digest()));
        }
        if (total > remoteSize) {
            throw new TransferVerificationException("下载字节数与远端 SIZE 复核不符: "
                    + remotePath + " 传输 " + total + " 复核 " + remoteSize);
        }
        long firstRound = total;
        long lastRoundBytes = firstRound;
        boolean restartedFromZero = false;
        for (int round = 1; round <= MAX_RESUME_ROUNDS; round++) {
            long sizeNow = operations.size(remotePath);
            if (sizeNow != remoteSize) {
                // F4：源分轮变化——SIZE 复核基线失效，旧偏移续传只会产错位
                // 拼接件；拒绝（外层文件级重试从零整取新基线）
                throw new TransferVerificationException("远端 SIZE 在续传轮间变化: "
                        + remotePath + " 首见 " + remoteSize + " 现值 " + sizeNow);
            }
            long before = total;
            // 连续性校验窗口（外审 R1）：REST 回退 overlap 字节重读远端窗口与
            // 本地 .part 末段比对——REST 被无视（从零重发）或错位（跳段/后移）
            // 当场按校验不符报，不再单靠字节数凑满复核线放行（计数对齐≠内容
            // 连续，凑满形态=重复段/缺段的静默拼接破损文件）
            long overlap = Math.min(Math.min(RESUME_OVERLAP_BYTES, total / 2),
                    lastRoundBytes / 2);
            if (overlap <= 0) {
                if (restartedFromZero) {
                    // F4 反例二：零窗＝完全无验证，静默跳过＝不可证明也放行
                    // ——明确拒绝（保持观察重试，不提交不可证明的续传）
                    throw new TransferVerificationException("断点续传窗口为零（已收 "
                            + total + " 字节），无法验证偏移连续性: " + remotePath);
                }
                // F4 安全回退：丢弃残段从零整取一轮（残段 ≤ 上轮实收、代价有界）
                // ——重来后上轮实收恢复整段、窗口必非零；再遇零窗＝不可证明
                restartedFromZero = true;
                digest.reset();
                total = transferRound(remotePath, partFile, false, digest, 0);
                if (!operations.completePendingCommand()) {
                    throw new TransferVerificationException(
                            "FTP 传输未完成（completePendingCommand=false）: " + remotePath);
                }
                if (total == remoteSize) {
                    return new TransferReceipt(total, toHex(digest.digest()));
                }
                if (total == 0 || total > remoteSize) {
                    break; // 零进度/越过复核线：按复核不符报
                }
                lastRoundBytes = total;
                continue;
            }
            // F4 反例一：窗口低辨识度（全同字节＝零填充/重复内容）时比对通过
            // 不构成偏移正确的证据——先在本地扩窗找辨识度，整窗仍均匀＝
            // 偏移连续性不可证明，拒绝提交
            overlap = widenOverlapIfUniform(partFile, total, overlap, remotePath);
            operations.setRestartOffset(total - overlap);
            try {
                total += transferRound(remotePath, partFile, true, digest, overlap);
                if (!operations.completePendingCommand()) {
                    throw new TransferVerificationException(
                            "FTP 传输未完成（completePendingCommand=false）: " + remotePath);
                }
            } finally {
                operations.setRestartOffset(0);
            }
            lastRoundBytes = total - before;
            if (total == remoteSize) {
                log.warn("RETR 截断断点续传补齐: {} 首轮 {}/{} 补 {} 字节（{} 轮）",
                        remotePath, firstRound, remoteSize, total - firstRound, round);
                return new TransferReceipt(total, toHex(digest.digest()));
            }
            if (total == before || total > remoteSize) {
                break; // 零进度或越过复核线：按复核不符报
            }
        }
        throw new TransferVerificationException("下载字节数与远端 SIZE 复核不符: "
                + remotePath + " 传输 " + total + " 复核 " + remoteSize);
    }

    /** 单轮 RETR 拷贝到 .part（append=false 覆盖 / true 追加），返回本轮字节数
     *  并累进摘要。resumeOverlap>0 时先读满该窗口比对本地末段（连续性校验，
     *  外审 R1），窗口重读字节不计入本轮字节数与摘要（上轮已计入） */
    private long transferRound(String remotePath, Path partFile, boolean append,
                               MessageDigest digest, long resumeOverlap) throws IOException {
        long bytes = 0;
        try (InputStream in = operations.openRetrieveStream(remotePath)) {
            if (resumeOverlap > 0) {
                verifyResumeOverlap(in, partFile, resumeOverlap, remotePath);
            }
            try (OutputStream out = Files.newOutputStream(partFile,
                    StandardOpenOption.CREATE,
                    append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    bytes += read;
                }
            }
        }
        return bytes;
    }

    /**
     * 断点续传连续性校验（外审 R1）：本轮 REST 起点=total-overlap，先读远端
     * 窗口字节与本地 .part 末段逐字节比对，一致才追加余流。REST 被无视/错位
     * 续传（重发头段、跳段、起点后移）时窗口内容与本地末段不符，当场抛
     * 校验异常走文件级重试——此前只对字节数计数，服务端错位续传恰好凑满
     * 复核 SIZE 的形态被当成功收下，落盘的是重复段/缺段的静默拼接破损文件
     * （字节数对齐≠内容连续）。窗口读不足（含零字节流）只比对实收部分：
     * 实收不足的轮次余流必为零进度，由外层复核兜底；实收部分不符仍即时报。
     */
    private void verifyResumeOverlap(InputStream in, Path partFile, long overlap,
                                     String remotePath) throws IOException {
        byte[] remoteWindow = new byte[(int) overlap];
        int received = 0;
        while (received < remoteWindow.length) {
            int n = in.read(remoteWindow, received, remoteWindow.length - received);
            if (n < 0) {
                break;
            }
            received += n;
        }
        if (received == 0) {
            return; // 空流：无内容可比对，余流必零进度，交外层复核兜底
        }
        byte[] localTail = readLocalTail(partFile, overlap, received);
        if (!MessageDigest.isEqual(java.util.Arrays.copyOf(remoteWindow, received), localTail)) {
            throw new TransferVerificationException("断点续传偏移不连续（REST 窗口与本地末段不符）: "
                    + remotePath + " 窗口 " + overlap + " 字节实收 " + received);
        }
    }

    /** 读本地 .part 自「末 overlap 字节」起的窗口前 received 字节（位置读，
     *  与远端实收同起点比对）；本地短于窗口=残缺，按校验不符报 */
    private static byte[] readLocalTail(Path partFile, long overlap, int received)
            throws IOException {
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                partFile, StandardOpenOption.READ)) {
            long size = channel.size();
            long windowStart = size - overlap;
            if (windowStart < 0) {
                throw new TransferVerificationException("本地续传末段短于校验窗口: "
                        + partFile + " size=" + size + " 窗口=" + overlap);
            }
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(received);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer, windowStart + buffer.position()) < 0) {
                    throw new TransferVerificationException("本地续传末段读取不足: "
                            + partFile + " 需要 " + received + " 实读 " + buffer.position());
                }
            }
            return buffer.array();
        }
    }

    /** F4：连续性窗口低辨识度加固。常规窗口全同字节（零填充/重复内容）时
     *  错位续传在均匀区内不可判——远端窗口比对通过不构成偏移正确的证据
     *  （反例：源 500 字节零前缀，REST 被无视的服务端每轮重发头段，两个
     *  均匀窗口恒匹配，凑满 SIZE 后落盘的是全零破损件）。先在本地把窗口
     *  扩到 min(已收, RESUME_OVERLAP_MAX_BYTES) 找辨识度（扩窗只是多重读、
     *  不计净进展；xxx2 申请单附件等真实内容不会整窗均匀）；扩后仍全同
     *  字节＝偏移连续性不可证明，拒绝续传——无法证明时不提交成功，保持
     *  观察重试。返回应采用的窗口字节数 */
    private long widenOverlapIfUniform(Path partFile, long total, long overlap, String remotePath)
            throws IOException {
        if (!isUniform(readLocalTailSpan(partFile, overlap))) {
            return overlap;
        }
        long widened = Math.min(total, RESUME_OVERLAP_MAX_BYTES);
        if (widened <= overlap || isUniform(readLocalTailSpan(partFile, widened))) {
            throw new TransferVerificationException("断点续传偏移不可证明（连续性窗口全同字节）: "
                    + remotePath + " 窗口 " + Math.max(widened, overlap)
                    + "/已收 " + total + " 字节——错位续传在均匀区不可判，拒绝提交");
        }
        log.warn("续传连续性窗口低辨识度（全同字节），扩窗重验: {} 窗口 {} -> {} 字节",
                remotePath, overlap, widened);
        return widened;
    }

    /** 读本地 .part 末 span 字节（读不满＝残缺，按校验不符报） */
    private static byte[] readLocalTailSpan(Path partFile, long span) throws IOException {
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                partFile, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size < span) {
                throw new TransferVerificationException("本地续传末段短于校验窗口: "
                        + partFile + " size=" + size + " 窗口=" + span);
            }
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate((int) span);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer, size - span + buffer.position()) < 0) {
                    throw new TransferVerificationException("本地续传末段读取不足: "
                            + partFile + " 需要 " + span + " 实读 " + buffer.position());
                }
            }
            return buffer.array();
        }
    }

    /** 全同字节判定（空数组按均匀处理——无从举证，走拒绝方向） */
    private static boolean isUniform(byte[] bytes) {
        for (byte b : bytes) {
            if (b != bytes[0]) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void close() {
        assertOwner();
        operations.closeQuietly();
    }

    private void assertOwner() {
        if (Thread.currentThread() != ownerThread) {
            throw new IllegalStateException(
                    "FtpSession 被非属主线程调用：会话独占，禁止跨线程共享 FTPClient");
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16))
              .append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }
}
