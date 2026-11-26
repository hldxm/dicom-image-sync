package com.ykys.dicomparser.adapter.fs;

import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.common.FinalPathContentConflictException;
import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.domain.model.FinalFileDecision;
import com.ykys.dicomparser.domain.policy.FinalFileConflictPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代码设计 16.1 FinalFileConflictPolicyTest：
 * 目标不存在创建、SHA-256 相同复用、同大小不同内容阻断、绝不覆盖。
 */
class FinalFileConflictPolicyTest {

    private final FinalFileConflictPolicy policy = new FinalFileConflictPolicy();
    private final FinalFileRepositoryImpl repository =
            new FinalFileRepositoryImpl(new FinalFileConflictPolicy());

    // ==================== 纯判定逻辑 ====================

    @Test
    void absentTargetYieldsCreateNew() {
        FinalFileDecision decision = policy.decide(java.nio.file.Paths.get("/f/1.dcm"), "abc123", false, null);
        assertEquals(FinalFileDecision.Type.CREATE_NEW, decision.getType());
        assertTrue(decision.isCreateNew());
    }

    @Test
    void identicalHashYieldsReuse() {
        FinalFileDecision decision = policy.decide(java.nio.file.Paths.get("/f/1.dcm"), "abc123", true, "abc123");
        assertEquals(FinalFileDecision.Type.REUSE_IDENTICAL, decision.getType());
        assertEquals("abc123", decision.getTargetSha256());
    }

    @Test
    void differentHashThrows() {
        assertThrows(DataConflictException.class,
                () -> policy.decide(java.nio.file.Paths.get("/f/1.dcm"), "abc123", true, "fff000"));
    }

    @Test
    void existingButUnprovableHashThrows() {
        // 目标存在却无法计算哈希（不可读等）：不能证明相同 → 冲突
        assertThrows(DataConflictException.class,
                () -> policy.decide(java.nio.file.Paths.get("/f/1.dcm"), "abc123", true, null));
    }

    // ==================== 类型化内容冲突（2026-09-24 换包批 B#3） ====================

    @Test
    void provablyDifferentHashThrowsTypedContentConflict() {
        // 哈希确证不同 → 可吸收子类（计划期无主残骸吸收依赖此类型区分
        // "确证不同"与"不可证"——后者不可吸收）
        assertThrows(FinalPathContentConflictException.class,
                () -> policy.decide(java.nio.file.Paths.get("/f/1.dcm"), "abc123", true, "fff000"));
    }

    @Test
    void unprovableHashStaysGenericDataConflict() {
        // 不可证形态保持父类类型：无法证明内容的残骸绝不进入吸收
        DataConflictException e = assertThrows(DataConflictException.class,
                () -> policy.decide(java.nio.file.Paths.get("/f/1.dcm"), "abc123", true, null));
        assertFalse(e instanceof FinalPathContentConflictException);
    }

    @Test
    void missingStagedHashIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> policy.decide(java.nio.file.Paths.get("/f/1.dcm"), null, false, null));
        assertThrows(IllegalArgumentException.class,
                () -> policy.decide(java.nio.file.Paths.get("/f/1.dcm"), "", false, null));
    }

    // ==================== 0 字节空残骸（9-10 事故残留收容，2026-09-24） ====================

    @Test
    void emptyDigestConstantMatchesActualComputation() {
        // 常量防背错：字面量必须等于实算 0 字节 SHA-256
        assertEquals(IntegrityDigest.SHA256_OF_EMPTY, IntegrityDigest.sha256(new byte[0]));
    }

    @Test
    void emptyStagedHashIsRejectedBeforeTargetJudgement() {
        // 暂存 0 字节=下载侧完整性缺陷，拦截优先于目标形态判定（含空对空复用）
        assertThrows(IllegalArgumentException.class,
                () -> policy.decide(java.nio.file.Paths.get("/f/1.dcm"),
                        IntegrityDigest.SHA256_OF_EMPTY, true, IntegrityDigest.SHA256_OF_EMPTY));
    }

    @Test
    void emptyTargetTreatedAsAbsentPath() {
        FinalFileDecision decision = policy.decide(java.nio.file.Paths.get("/f/1.dcm"),
                "abc123", true, IntegrityDigest.SHA256_OF_EMPTY);
        assertEquals(FinalFileDecision.Type.CREATE_NEW, decision.getType());
        assertNull(decision.getTargetSha256());
    }

    // ==================== 文件系统集成（inspect 重算目标哈希） ====================

    @TempDir
    Path dir;

    @Test
    void inspectAbsentTargetCreatesNew() throws IOException {
        Path ready = write("ready.dcm", "payload");
        FinalFileDecision decision = repository.inspect(ready, sha("payload"), dir.resolve("final.dcm"));
        assertEquals(FinalFileDecision.Type.CREATE_NEW, decision.getType());
    }

    @Test
    void inspectSameContentReuses() throws IOException {
        Path ready = write("ready.dcm", "payload");
        Path target = write("final.dcm", "payload"); // 同内容不同路径
        FinalFileDecision decision = repository.inspect(ready, sha("payload"), target);
        assertEquals(FinalFileDecision.Type.REUSE_IDENTICAL, decision.getType());
        assertEquals("payload", read(target));
    }

    @Test
    void inspectSameSizeDifferentContentBlocksAndNeverOverwrites() throws IOException {
        Path ready = write("ready.dcm", "payload-A"); // 9 字节
        Path target = write("final.dcm", "payload-B"); // 9 字节：大小相同内容不同
        assertThrows(DataConflictException.class,
                () -> repository.inspect(ready, sha("payload-A"), target));
        assertEquals("payload-B", read(target), "目标字节必须完全不变");
    }

    @Test
    void inspectDirectoryTargetIsConflict() throws IOException {
        Path ready = write("ready.dcm", "payload");
        Path targetAsDir = Files.createDirectory(dir.resolve("as-dir.dcm"));
        assertThrows(DataConflictException.class,
                () -> repository.inspect(ready, sha("payload"), targetAsDir));
        assertTrue(Files.isDirectory(targetAsDir));
    }

    @Test
    void inspectEmptyTargetFileYieldsCreateNewAndKeepsResidue() throws IOException {
        Path ready = write("ready.dcm", "payload");
        Path target = write("final.dcm", ""); // 0 字节残骸
        FinalFileDecision decision = repository.inspect(ready, sha("payload"), target);
        assertEquals(FinalFileDecision.Type.CREATE_NEW, decision.getType());
        // 计划期只决策不落盘：残骸由发布器在竞态分支复核后删除重建
        assertEquals(0, Files.size(target));
    }

    // ==================== helpers ====================

    private Path write(String name, String content) throws IOException {
        Path p = dir.resolve(name);
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    private String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    private String sha(String content) {
        return IntegrityDigest.sha256(content.getBytes(StandardCharsets.UTF_8));
    }
}
