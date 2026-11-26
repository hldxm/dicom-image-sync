package com.ykys.dicomparser.domain.policy;

import com.ykys.dicomparser.application.support.SourceObservationRegistry;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.testsupport.TestSnapshots;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 16.1 SourceQuiescencePolicyTest：
 * 可信 mtime 未满窗口不放行、满窗口放行；无可信 mtime 跨调度相同快照且间隔达标才放行；
 * 摘要变化重置观察起点；查询异常不计数；重启归零；未放行时不得下载（决策契约）。
 */
class SourceQuiescencePolicyTest {

    private static final String KEY = "d1/7";
    private static final com.ykys.dicomparser.domain.model.StudyJobKey JOB_KEY =
            new com.ykys.dicomparser.domain.model.StudyJobKey("d1", "st/a", 7L);
    private static final Instant NOW = Instant.parse("2026-08-25T10:00:00Z");

    private final SourceObservationRegistry registry = new SourceObservationRegistry();
    private final SourceQuiescencePolicy policy = new SourceQuiescencePolicy(registry);
    private final HospitalProfile profile = HospitalProfile.builder()
            .sourceQuiescenceWindow(Duration.ofMinutes(10))
            .build();

    // ==================== 可信 mtime 判据 ====================

    @Test
    void trustedMtimeInsideWindowHolds() {
        BatchSnapshot snapshot = snapshot(
                file("a.dcm", 100, NOW.minus(Duration.ofMinutes(4))));
        assertFalse(policy.evaluate(KEY, snapshot, profile, true, NOW).isReleased(),
                "最新写入仅 4 分钟前，未满 10 分钟窗口");
    }

    @Test
    void trustedMtimeAtWindowBoundaryReleases() {
        BatchSnapshot snapshot = snapshot(
                file("a.dcm", 100, NOW.minus(Duration.ofMinutes(10))));
        assertTrue(policy.evaluate(KEY, snapshot, profile, true, NOW).isReleased(),
                "恰好满窗口放行（不晚于 now-window）");
    }

    @Test
    void trustedMtimeBeyondWindowReleases() {
        BatchSnapshot snapshot = snapshot(
                file("a.dcm", 100, NOW.minus(Duration.ofHours(1))),
                file("b.dcm", 200, NOW.minus(Duration.ofMinutes(30))));
        assertTrue(policy.evaluate(KEY, snapshot, profile, true, NOW).isReleased());
    }

    @Test
    void trustedMtimeNewestFileGoverns() {
        BatchSnapshot snapshot = snapshot(
                file("a.dcm", 100, NOW.minus(Duration.ofHours(1))),
                file("late.dcm", 200, NOW.minus(Duration.ofMinutes(2))));
        assertFalse(policy.evaluate(KEY, snapshot, profile, true, NOW).isReleased(),
                "任一文件新于窗口即不放行");
    }

    @Test
    void emptySnapshotVacuouslyReleases() {
        assertTrue(policy.evaluate(KEY, snapshot(), profile, true, NOW).isReleased(),
                "空快照交给空源策略处理，静默空真成立");
    }

    @Test
    void trustedButMissingMtimeFallsBackToDigestPath() {
        // 声称可信却无 mtime：不能放行，转摘要判据（首次观察必然不放行）
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, null));
        assertFalse(policy.evaluate(KEY, snapshot, profile, true, NOW).isReleased());
    }

    @Test
    void discoveryStableSinceReleasesAnAlreadyStableSnapshot() {
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, null));
        LocalDateTime anchored = LocalDateTime.ofInstant(
                NOW.minus(Duration.ofMinutes(11)), profile.getBusinessZone());
        assertTrue(policy.evaluate(KEY, snapshot, profile, false, NOW, anchored).isReleased());
    }

    @Test
    void recentDiscoveryStableSinceStillWaitsForTheWindow() {
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, null));
        LocalDateTime anchored = LocalDateTime.ofInstant(
                NOW.minus(Duration.ofMinutes(4)), profile.getBusinessZone());
        assertFalse(policy.evaluate(KEY, snapshot, profile, false, NOW, anchored).isReleased());
    }

    // ==================== 跨调度双快照判据 ====================

    @Test
    void untrustedFirstObservationHolds() {
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, NOW.minusSeconds(5)));
        assertFalse(policy.evaluate(KEY, snapshot, profile, false, NOW).isReleased(),
                "首次观察不放行");
    }

    @Test
    void untrustedSameDigestAfterWindowReleases() {
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, null));
        policy.evaluate(KEY, snapshot, profile, false, NOW);
        assertTrue(policy.evaluate(KEY, snapshot, profile, false, NOW.plus(Duration.ofMinutes(10)))
                        .isReleased(),
                "相同快照观察满窗口放行");
    }

    @Test
    void untrustedSameDigestBeforeWindowHolds() {
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, null));
        policy.evaluate(KEY, snapshot, profile, false, NOW);
        assertFalse(policy.evaluate(KEY, snapshot, profile, false, NOW.plus(Duration.ofMinutes(9)))
                        .isReleased(),
                "间隔不足不放行");
    }

    @Test
    void digestChangeResetsObservationStart() {
        BatchSnapshot first = snapshot(file("a.dcm", 100, null));
        policy.evaluate(KEY, first, profile, false, NOW);

        // 源端变化（新文件）：观察起点重置
        BatchSnapshot changed = snapshot(file("a.dcm", 100, null), file("b.dcm", 10, null));
        policy.evaluate(KEY, changed, profile, false, NOW.plus(Duration.ofMinutes(20)));

        assertFalse(policy.evaluate(KEY, changed, profile, false, NOW.plus(Duration.ofMinutes(25)))
                        .isReleased(),
                "变化后仅 5 分钟，重新观察");
        assertTrue(policy.evaluate(KEY, changed, profile, false, NOW.plus(Duration.ofMinutes(30)))
                        .isReleased(),
                "再次满窗口后放行");
    }

    @Test
    void sizeChangeAltersDigestLikeNewFile() {
        BatchSnapshot a = snapshot(file("a.dcm", 100, null));
        BatchSnapshot b = snapshot(file("a.dcm", 101, null));
        policy.evaluate(KEY, a, profile, false, NOW);
        assertFalse(policy.evaluate(KEY, b, profile, false, NOW.plus(Duration.ofMinutes(15)))
                        .isReleased(),
                "大小变化即摘要变化，重新观察");
    }

    @Test
    void restartResetsObservation() {
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, null));
        policy.evaluate(KEY, snapshot, profile, false, NOW);
        // JVM 重启 = 新 registry + 新 policy（进程内状态归零）
        SourceQuiescencePolicy restarted =
                new SourceQuiescencePolicy(new SourceObservationRegistry());
        assertFalse(restarted.evaluate(KEY, snapshot, profile, false, NOW.plus(Duration.ofHours(1)))
                        .isReleased(),
                "重启后首次观察不放行，宁可晚下载");
    }

    // ==================== 异常路径 ====================

    @Test
    void scanFailureDoesNotDisturbObservation() {
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, null));
        policy.evaluate(KEY, snapshot, profile, false, NOW);
        // 查询异常不计数：上游根本不调用 evaluate，只调 onScanFailure
        assertDoesNotThrow(() -> policy.onScanFailure());
        assertTrue(policy.evaluate(KEY, snapshot, profile, false, NOW.plus(Duration.ofMinutes(10)))
                        .isReleased(),
                "扫描异常不重置也不推进观察");
    }

    @Test
    void terminalClearsObservation() {
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, null));
        policy.evaluate(KEY, snapshot, profile, false, NOW);
        policy.onTerminal(KEY);
        assertFalse(policy.evaluate(KEY, snapshot, profile, false, NOW.plus(Duration.ofHours(2)))
                        .isReleased(),
                "终态清除后重新观察");
    }

    // ==================== 到期提示（2026-09-28 到期参与调度） ====================

    @Test
    void holdCarriesNaturalEligibleAtForMtimeJudgement() {
        // mtime 判据：eligibleAt = 最新写入 + 窗口（自然到期时刻）
        Instant latest = NOW.minus(Duration.ofMinutes(4));
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, latest));
        SourceQuiescencePolicy.QuiescenceDecision decision =
                policy.evaluate(KEY, snapshot, profile, true, NOW);
        assertFalse(decision.isReleased());
        assertEquals(latest.plus(Duration.ofMinutes(10)), decision.getEligibleAt(),
                "到期提示=最新写入+窗口");
    }

    @Test
    void holdCarriesNaturalEligibleAtForDigestJudgement() {
        // 摘要判据：eligibleAt = 首见 + 窗口，不随评估时刻漂移
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, null));
        policy.evaluate(KEY, snapshot, profile, false, NOW); // 首见锚定 NOW
        SourceQuiescencePolicy.QuiescenceDecision decision =
                policy.evaluate(KEY, snapshot, profile, false, NOW.plus(Duration.ofMinutes(3)));
        assertFalse(decision.isReleased());
        assertEquals(NOW.plus(Duration.ofMinutes(10)), decision.getEligibleAt(),
                "到期提示=首见+窗口");
    }

    @Test
    void futureMtimeCapsEligibleAt() {
        // FTP 服务器时钟偏差把 mtime 顶到未来：自然到期=未来+窗口会随时钟旅行，
        // 封顶到 now+窗口+宽限——到期后按门禁重评，封顶不产生任何放行
        BatchSnapshot snapshot = snapshot(file("a.dcm", 100, NOW.plus(Duration.ofHours(2))));
        SourceQuiescencePolicy.QuiescenceDecision decision =
                policy.evaluate(KEY, snapshot, profile, true, NOW);
        assertFalse(decision.isReleased());
        assertEquals(NOW.plus(Duration.ofMinutes(10)).plusSeconds(30),
                decision.getEligibleAt(), "未来 mtime 的到期提示封顶 now+窗口+30s");
    }

    @Test
    void releasedAndAnomalousHoldsCarryNoEligibleAt() {
        // 放行/异常持有（快照缺失）不携带到期时刻：null=由调度节奏决定，
        // 编排层不登记、保持原轮询
        BatchSnapshot quiet = snapshot(file("a.dcm", 100, NOW.minus(Duration.ofHours(1))));
        assertNull(policy.evaluate(KEY, quiet, profile, true, NOW).getEligibleAt(),
                "放行决策无到期提示");
        assertNull(policy.evaluate(KEY, null, profile, true, NOW).getEligibleAt(),
                "快照缺失的持有无到期提示，走原轮询");
    }

    // ==================== helpers ====================

    private static BatchSnapshot snapshot(RemoteFileSnapshot... files) {
        TestSnapshots.Builder builder = TestSnapshots.builder(JOB_KEY, NOW);
        for (RemoteFileSnapshot file : files) {
            builder.add(file);
        }
        return builder.build();
    }

    private static RemoteFileSnapshot file(String path, long size, Instant mtime) {
        return TestSnapshots.file("e1", path, size, mtime, null);
    }
}
