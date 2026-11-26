package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.common.TransferVerificationException;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.model.TransferReceipt;
import org.apache.commons.net.ftp.FTPFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 5.3 断点续传补齐语义（假 FTP 操作，无网络）：
 * 数据湖类虚拟 FTP 对多段上传文件 RETR-from-0 只回第一段（XXX2FTP 申请单
 * 附件实证：每文件确定性短几字节~KB，REST 断点可无缝取回余段）——
 * 首轮不足复核 SIZE 时按 REST 接力补满；零进度、越过复核线（REST 被
 * 无视重发头段）、轮数用尽仍按复核不符抛；首轮恰好补满不触发续传。
 */
class FtpSessionResumeTest {

    private static final FtpEndpoint ENDPOINT = FtpEndpoint.builder()
            .endpointId("e1").host("ftp.test").port(21)
            .username("u").password("p").build();

    @TempDir
    Path localDir;

    /** 数据湖式假服务端：RETR-from-0 只回 firstRoundBytes；REST 起每轮最多 restRoundBytes；
     *  restartSkew 模拟错位续传（实际起点=REST 请求 + skew，正数=跳段后移） */
    private static final class TruncatingFtpOperations implements FtpOperations {

        final byte[] full;
        final long firstRoundBytes;
        final long restRoundBytes;
        final boolean ignoreRest; // 模拟无视 REST 重发头段
        final long restartSkew;
        long restartOffset;
        int retrCalls;
        int offsetSets;
        int sizeCalls;
        long sizeDrift = -1; // >=0 时第二次 SIZE 起（续传轮复核）报漂移值

        TruncatingFtpOperations(byte[] full, long firstRoundBytes, long restRoundBytes) {
            this(full, firstRoundBytes, restRoundBytes, false, 0);
        }

        TruncatingFtpOperations(byte[] full, long firstRoundBytes, long restRoundBytes,
                                boolean ignoreRest) {
            this(full, firstRoundBytes, restRoundBytes, ignoreRest, 0);
        }

        TruncatingFtpOperations(byte[] full, long firstRoundBytes, long restRoundBytes,
                                boolean ignoreRest, long restartSkew) {
            this.full = full;
            this.firstRoundBytes = firstRoundBytes;
            this.restRoundBytes = restRoundBytes;
            this.ignoreRest = ignoreRest;
            this.restartSkew = restartSkew;
        }

        @Override
        public void connectAndLogin(FtpEndpoint endpoint) {
        }

        @Override
        public FTPFile[] listFiles(String remoteDirectory) {
            return new FTPFile[0];
        }

        @Override
        public InputStream openRetrieveStream(String remotePath) {
            retrCalls++;
            // skew 只作用于真 REST 轮（restartOffset>0）：首轮 from=0 必须老实从
            // 头给起，否则「文件天生缺头」的自洽错位服务端每轮窗口都对得上
            long from = ignoreRest ? 0
                    : Math.max(0, Math.min(
                            restartOffset + (restartOffset > 0 ? restartSkew : 0),
                            full.length));
            long limit = from == 0 ? firstRoundBytes : restRoundBytes;
            long end = full.length;
            if (limit < full.length) { // 不小于全长视作给到底（顺带免疫加法溢出）
                end = Math.min(full.length, from + Math.max(0, limit));
            }
            return new ByteArrayInputStream(Arrays.copyOfRange(full, (int) from, (int) end));
        }

        @Override
        public boolean completePendingCommand() {
            return true;
        }

        @Override
        public long size(String remotePath) {
            sizeCalls++;
            return sizeDrift >= 0 && sizeCalls >= 2 ? sizeDrift : full.length;
        }

        @Override
        public void setRestartOffset(long offset) {
            offsetSets++;
            restartOffset = offset;
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public void closeQuietly() {
        }
    }

    @Test
    void resumeRescuesTruncatedRetr() throws IOException {
        byte[] full = pseudoBytes(1000);
        // 实测形态：首轮 862、余 138 一轮补满
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 862, Long.MAX_VALUE);
        FtpSession session = new FtpSession(ops, ENDPOINT);
        Path part = localDir.resolve("a.part");
        TransferReceipt receipt = session.downloadTo("/ap/a.jpg", part);
        session.close();

        assertEquals(1000, receipt.getBytesTransferred(), "补齐后字节数=复核 SIZE");
        assertEquals(sha256Hex(full), receipt.getSha256(), "摘要跨轮累进=整文件 SHA-256");
        assertArrayEquals(full, Files.readAllBytes(part), ".part 拼接后=远端真身");
        assertEquals(2, ops.retrCalls, "首轮 + 续传一轮");
    }

    @Test
    void resumeAcrossMultipleRounds() throws IOException {
        byte[] full = pseudoBytes(500);
        // 每轮只肯吐 150：续传轮窗口校验吃掉 50、净进展 100，
        // 500 = 100 + 4×100，共 5 次 RETR（校验前为 4 次）
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 100, 150);
        FtpSession session = new FtpSession(ops, ENDPOINT);
        Path part = localDir.resolve("b.part");
        TransferReceipt receipt = session.downloadTo("/ap/b.jpg", part);
        session.close();

        assertEquals(500, receipt.getBytesTransferred());
        assertEquals(sha256Hex(full), receipt.getSha256());
        assertArrayEquals(full, Files.readAllBytes(part));
        assertEquals(5, ops.retrCalls, "多轮接力直至补满");
    }

    @Test
    void noProgressStillFailsVerification() {
        byte[] full = pseudoBytes(1000);
        // 续传轮零字节：REST 起点之外无内容可给
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 862, 0);
        FtpSession session = new FtpSession(ops, ENDPOINT);
        TransferVerificationException e = assertThrows(TransferVerificationException.class,
                () -> session.downloadTo("/ap/c.jpg", localDir.resolve("c.part")));
        session.close();
        assertTrue(e.getMessage().contains("SIZE 复核不符"), "仍按复核不符报: " + e.getMessage());
    }

    @Test
    void serverIgnoringRestStillFailsVerification() {
        byte[] full = pseudoBytes(1000);
        // 无视 REST 从头重发：连续性窗口与本地末段不符，当场即报
        // （校验前要等到次轮再收 862 → 1724 越过复核线才报）
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 862, Long.MAX_VALUE, true);
        FtpSession session = new FtpSession(ops, ENDPOINT);
        TransferVerificationException e = assertThrows(TransferVerificationException.class,
                () -> session.downloadTo("/ap/d.jpg", localDir.resolve("d.part")));
        session.close();
        assertTrue(e.getMessage().contains("偏移不连续"), "窗口比对即时报: " + e.getMessage());
    }

    @Test
    void exactFirstRoundNeverResumes() throws IOException {
        byte[] full = pseudoBytes(300);
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 300, Long.MAX_VALUE);
        FtpSession session = new FtpSession(ops, ENDPOINT);
        Path part = localDir.resolve("e.part");
        TransferReceipt receipt = session.downloadTo("/ap/e.jpg", part);
        session.close();

        assertEquals(300, receipt.getBytesTransferred());
        assertEquals(sha256Hex(full), receipt.getSha256());
        assertEquals(1, ops.retrCalls, "恰好补满不触发续传");
        assertEquals(0, ops.offsetSets, "未动 REST 偏移");
    }

    @Test
    void repeatedPrefixExactlyMatchingSizeMustNotBeAccepted() {
        byte[] full = pseudoBytes(1000);
        // 外审 R1 凑满形态：首轮截断 500，无视 REST 重发头段 500 → 计数
        // 1000=复核 SIZE 恰好凑满，校验前被当成功收下（内容=头段重复拼接）
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 500, 500, true);
        FtpSession session = new FtpSession(ops, ENDPOINT);
        TransferVerificationException e = assertThrows(TransferVerificationException.class,
                () -> session.downloadTo("/ap/f.bin", localDir.resolve("f.part")),
                "重发头段凑满复核线不得当作完整文件收下");
        session.close();
        assertTrue(e.getMessage().contains("偏移不连续"), "窗口比对即时报: " + e.getMessage());
    }

    @Test
    void skewedResumeExactlyMatchingSizeMustNotBeAccepted() {
        byte[] full = pseudoBytes(10000);
        // 外审 R1 错位形态：服务端从 REST+500 起续传（跳段 500），
        // 5000+5000 恰好凑满复核 SIZE——计数对齐但 [5000,5500) 段缺失，
        // 校验前被当成功收下（静默拼接破损文件）
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 5000, 5000, false, 500);
        FtpSession session = new FtpSession(ops, ENDPOINT);
        TransferVerificationException e = assertThrows(TransferVerificationException.class,
                () -> session.downloadTo("/ap/g.bin", localDir.resolve("g.part")),
                "错位续传凑满复核线不得当作完整文件收下");
        session.close();
        assertTrue(e.getMessage().contains("偏移不连续"), "窗口比对即时报: " + e.getMessage());
    }

    @Test
    void uniformPrefixRestIgnoringServerIsRejectedAsUnprovable() {
        // 复审 F4 反例一（重复内容）：源=500 零前缀+625 真内容（1125B），
        // 无视 REST 的服务端每轮重发头段 500 零——两个均匀窗口恒匹配，
        // 逐轮凑满 SIZE 后落盘的是全零破损件。连续性窗口全同字节＝错位
        // 续传在均匀区不可判：扩窗后整窗仍均匀＝偏移不可证明，首轮续传
        // 即拒绝提交（不给服务端凑满的机会）
        byte[] full = new byte[1125];
        System.arraycopy(pseudoBytes(625), 0, full, 500, 625);
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 500, 500, true);
        FtpSession session = new FtpSession(ops, ENDPOINT);
        TransferVerificationException e = assertThrows(TransferVerificationException.class,
                () -> session.downloadTo("/ap/h.bin", localDir.resolve("h.part")),
                "全同字节窗口的「匹配」不构成连续性证据，不得放行");
        session.close();
        assertTrue(e.getMessage().contains("全同字节"), "按不可证明拒绝: " + e.getMessage());
        assertEquals(1, ops.retrCalls, "首轮即拒绝，不进任何追加轮");
        assertEquals(0, ops.offsetSets, "未动 REST 偏移");
    }

    @Test
    void zeroOverlapWindowRejectsAfterOneFromZeroRestart() {
        // 复审 F4 反例二（零窗）：源 [a,b] 首轮只回 1 字节——total/2 与
        // lastRound/2 均 0，窗口为零＝完全无验证：旧码静默跳过窗口校验
        // 直拼（错位重拼 [a,a] 也被收下）。修：先「从零整取一轮」安全
        // 回退（代价有界）；重来后仍零窗＝不可证明，明确拒绝
        byte[] full = pseudoBytes(2);
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 1, Long.MAX_VALUE);
        FtpSession session = new FtpSession(ops, ENDPOINT);
        TransferVerificationException e = assertThrows(TransferVerificationException.class,
                () -> session.downloadTo("/ap/i.bin", localDir.resolve("i.part")),
                "零窗静默跳过＝无验证的拼接，不得放行");
        session.close();
        assertTrue(e.getMessage().contains("窗口为零"), "二次零窗按不可证明拒绝: " + e.getMessage());
        assertEquals(2, ops.retrCalls, "一次从零回退后即拒绝，回退至多一次");
    }

    @Test
    void uniformTailWidensWindowAndResumesCorrectly() throws IOException {
        // F4 低辨识度扩窗（正路）：本地末段 4KB 全零（内容里嵌的零填充段）
        // 但 64KB 尾窗含高熵前缀——扩窗拿到辨识度后照常窗口重验＋续传
        // 补满；扩窗只是本地多重读，不占续传轮数、不计净进展
        byte[] full = pseudoBytes(150_000);
        java.util.Arrays.fill(full, 92_000, 100_000, (byte) 0); // 首轮末段 8KB 零填充
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 100_000, Long.MAX_VALUE);
        FtpSession session = new FtpSession(ops, ENDPOINT);
        Path part = localDir.resolve("j.part");
        TransferReceipt receipt = session.downloadTo("/ap/j.bin", part);
        session.close();

        assertEquals(150_000, receipt.getBytesTransferred());
        assertEquals(sha256Hex(full), receipt.getSha256(), "窗口重读不入摘要，跨轮累进=整文件");
        assertArrayEquals(full, Files.readAllBytes(part));
        assertEquals(2, ops.retrCalls, "首轮 + 扩窗续传一轮");
    }

    @Test
    void sizeDriftBetweenResumeRoundsIsRejected() {
        // F4 源分轮变化：首轮后远端 SIZE 变了（分轮上传仍在写/轮转）——
        // 拿旧偏移续传只会产错位拼接件，复核基线失效当场拒绝（外层文件
        // 级重试从零整取新基线）
        byte[] full = pseudoBytes(1000);
        TruncatingFtpOperations ops =
                new TruncatingFtpOperations(full, 500, Long.MAX_VALUE);
        ops.sizeDrift = 999;
        FtpSession session = new FtpSession(ops, ENDPOINT);
        TransferVerificationException e = assertThrows(TransferVerificationException.class,
                () -> session.downloadTo("/ap/k.bin", localDir.resolve("k.part")));
        session.close();
        assertTrue(e.getMessage().contains("SIZE 在续传轮间变化"), "基线失效即报: " + e.getMessage());
    }

    private static byte[] pseudoBytes(int n) {
        byte[] data = new byte[n];
        for (int i = 0; i < n; i++) {
            data[i] = (byte) (i * 31 + 7);
        }
        return data;
    }

    private static String sha256Hex(byte[] data) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16))
                  .append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 必须提供 SHA-256", e);
        }
    }
}
