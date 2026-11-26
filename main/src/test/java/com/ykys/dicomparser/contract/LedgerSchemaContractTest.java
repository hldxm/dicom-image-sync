package com.ykys.dicomparser.contract;

import com.ykys.dicomparser.domain.model.SyncJobState;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Scanner;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 台账四表契约（PR-V1，代码设计 8.2/9.1）：
 * DDL 迁移脚本、Mapper XML、状态枚举三方互证——
 * 任何人改表结构丢列、改 SQL 丢围栏守卫、增删状态值，此测试立即红。
 */
class LedgerSchemaContractTest {

    private static final String DDL_PATH = "ops/sql/ledger-schema-v6.sql";

    @Test
    void ddlCreatesAllLedgerTables() throws IOException {
        String ddl = readDdl();
        for (String table : new String[]{
                "CREATE TABLE sync_job (", "CREATE TABLE sync_artifact (",
                "CREATE TABLE sync_series (", "CREATE TABLE sync_event (",
                "CREATE TABLE sync_scan_cursor (", "CREATE TABLE sync_scan_chunk ("}) {
            assertTrue(ddl.contains(table), "DDL 缺表: " + table);
        }
    }

    @Test
    void ddlCarriesIdentityAndOperationalKeys() throws IOException {
        String ddl = readDdl();
        // 身份键/唯一键：改掉任何一个都会破坏幂等语义
        assertTrue(ddl.contains("UNIQUE KEY uk_hospital_root (hospital_code, source_id, remote_study_root)"));
        assertTrue(ddl.contains("UNIQUE KEY uk_job_path (job_id, remote_path)"));
        assertTrue(ddl.contains("UNIQUE KEY uk_hospital (hospital_code, source_id)"));
        // 运维查询依赖的索引（9.3）
        assertTrue(ddl.contains("KEY idx_state_stable (state, stable_since)"));
        assertTrue(ddl.contains("KEY idx_study_uid (study_instance_uid)"));
        // 租约与静默窗口锚点
        assertTrue(ddl.contains("claim_token"));
        assertTrue(ddl.contains("claim_expires_at"));
        assertTrue(ddl.contains("stable_since"));
        assertTrue(ddl.contains("verify_remark"));
    }

    @Test
    void ddlDeclaresNoForeignKey() throws IOException {
        String ddl = readDdl();
        assertTrue(!ddl.toUpperCase().contains("FOREIGN KEY"),
                "台账不建物理外键（8.2 约定：同库单写者 + 事务边界保证）");
    }

    @Test
    void ddlDeclaresExplicitEngineAndCharsetOnEveryTable() throws IOException {
        String ddl = readDdl();
        String suffix = ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 "
                + "COLLATE=utf8mb4_unicode_ci COMMENT";
        int occurrences = ddl.split(java.util.regex.Pattern.quote(suffix), -1).length - 1;
        assertTrue(occurrences >= 6,
                "六张台账表必须逐一显式 ENGINE/CHARSET/COLLATE，实际只有 " + occurrences + " 张");
    }

    @Test
    void syncJobMapperXmlCoversAllDdlColumns() throws IOException {
        String xml = readResource("mapper/SyncJobMapper.xml");
        for (String column : new String[]{
                "hospital_code", "remote_study_root", "study_instance_uid", "state",
                "stable_since", "claim_token", "claim_expires_at", "message",
                "observe_count", "ftp_failure_count", "empty_observation_count",
                "parse_failure_count", "source_missing_count",
                "source_missing_fingerprint", "verify_remark",
                "first_seen_at", "last_state_changed_at", "registered_at"}) {
            assertTrue(xml.contains(column), "sync_job DDL 列 " + column + " 未出现在 Mapper XML");
        }
    }

    @Test
    void claimAndFencingGuardsAreInSql() throws IOException {
        String xml = readResource("mapper/SyncJobMapper.xml");
        // 一切领取只领空闲/过期租约（不抢活租约）
        assertTrue(xml.contains("claim_expires_at is null or claim_expires_at &lt;= NOW(3)"),
                "tryClaim/acquireLease 必须带租约空闲守卫");
        // CAS 带令牌围栏；REGISTERED 自动记 registered_at
        assertTrue(xml.contains("and claim_token = #{claimToken}"),
                "CAS 必须带令牌守卫（fencing）");
        assertTrue(xml.contains("CASE WHEN #{targetState} = 'REGISTERED'"),
                "目标 REGISTERED 必须同笔记 registered_at");
        // 最老优先
        assertTrue(xml.contains("order by first_seen_at asc, id asc"));
        // 消息 null-safe 防写放大
        assertTrue(xml.contains("not (message &lt;=&gt; #{message})"));
        // 复活清零计数
        assertTrue(xml.contains("ftp_failure_count = 0"));
        assertTrue(xml.contains("empty_observation_count = 0"));
    }

    @Test
    void verificationRecheckAndRemarkGuardsAreInSql() throws IOException {
        // A10-0006 复盘两守卫（12 章复核链）：
        String xml = readResource("mapper/SyncJobMapper.xml");
        // 1) 复核抽样新鲜宽限：注册完成 1 分钟内不抽——行集与状态推进同发布
        //    事务，"REGISTERED 但行集空"只应出自夹具直播状态/人工改库，但注册
        //    完成瞬间的极端时序不值得立即判死。SQL 侧过滤=新鲜作业不占 limit 坑。
        int recheck = xml.indexOf("\"selectRegisteredForRecheck\"");
        String recheckBlock = recheck >= 0
                ? xml.substring(recheck, xml.indexOf("</select>", recheck)) : "";
        assertTrue(recheckBlock.contains("registered_at &lt; NOW(3) - INTERVAL 1 MINUTE"),
                "复核抽样必须带新鲜宽限（registered_at < NOW-1min 不抽）");
        // 2) 备注写入自家前缀守卫：列空或自家前缀才写，非自家备注在场 0 行礼让
        //    ——与 clearVerifyRemarkIfPrefixed 的 LIKE 守卫对称，人工信息两侧都不碰
        int update = xml.indexOf("\"updateVerifyRemarkIfChanged\"");
        String updateBlock = update >= 0
                ? xml.substring(update, xml.indexOf("</update>", update)) : "";
        assertTrue(updateBlock.contains("verify_remark is null "
                        + "or verify_remark like concat(#{prefix}, '%')"),
                "验证备注写入必须带自家前缀守卫（人工备注不被覆盖）");
    }

    @Test
    void scanCursorAdvancesOnlyStrictlyForward() throws IOException {
        String xml = readResource("mapper/ScanCursorMapper.xml");
        assertTrue(xml.contains("#{watermarkPath} &gt; watermark_path"),
                "水位必须字典序严格大于才推进（4.4 乱序回退拒绝）");
        assertTrue(xml.contains("watermark_path is null"),
                "首推（原水位为空）必须放行");
    }

    @Test
    void syncEventTimelineIsAppendOnly() throws IOException {
        String xml = readResource("mapper/SyncEventMapper.xml");
        assertTrue(xml.contains("insert into sync_event"));
        assertTrue(!xml.toLowerCase().contains("<update")
                        && !xml.toLowerCase().contains("<delete"),
                "sync_event 只追加，Mapper XML 禁止 update/delete");
    }

    @Test
    void stateEnumMatchesDdlCommentCardinality() throws IOException {
        // DDL 注释口径 14 态；枚举即状态字典（9.1）
        assertTrue(readDdl().contains("COMMENT '14 态，见 9.1'"));
        assertTrue(SyncJobState.values().length == 14);
    }

    @Test
    void discoveryGuardsAreInSql() throws IOException {
        // PR-V2 发现层（4.4）：无主 CAS 必须双空租约守卫——发现层没有令牌，
        // 绝不动被领取中的 REGISTERED 行
        String xml = readResource("mapper/SyncJobMapper.xml");
        assertTrue(xml.contains("and claim_token is null"),
                "无主 CAS（REGISTERED→APPENDING）必须带 claim_token IS NULL 守卫");
        assertTrue(xml.contains("and claim_expires_at is null"),
                "无主 CAS 必须带 claim_expires_at IS NULL 守卫");
        // 锚点收敛：只在 NULL 位锚定（已锚定不动，防窗口永不过期饿死注册）
        assertTrue(xml.contains("set stable_since = NOW(3)"),
                "锚定写本轮扫描时间");
        int anchor = xml.indexOf("anchorStableSince");
        assertTrue(anchor >= 0
                        && xml.substring(anchor, xml.indexOf("</update>", anchor))
                                .contains("and stable_since is null"),
                "anchorStableSince 必须带 stable_since IS NULL 守卫");
        // 源端变化清锚点：仅已锚定时更新（幂等防写放大）
        int changed = xml.indexOf("markSourceChanged");
        assertTrue(changed >= 0
                        && xml.substring(changed, xml.indexOf("</update>", changed))
                                .contains("and stable_since is not null"),
                "markSourceChanged 必须带 stable_since IS NOT NULL 守卫");
        // 已知键集按块前缀取（v6.1：整院 keyset 分页已随 loadLedgerPaged 删除——
        // diff 只迭代扫描键集，整院装载是死重；块内过滤走 uk 前缀范围扫）
        assertTrue(xml.contains("remote_study_root like concat(#{prefix}, '%')"),
                "已知键集必须支持块前缀范围扫（selectKnownRoots prefix）");
        // 锚定候选=全部非终态且锚点为空（PR-V4 扩面：PARSED/APPENDING/REGISTERING
        // 源端变化清锚后必须能重新锚定，否则注册静默窗口永不到期饿死检查）
        int candidates = xml.indexOf("selectAnchoringCandidates");
        String block = candidates >= 0
                ? xml.substring(candidates, xml.indexOf("</select>", candidates)) : "";
        assertTrue(block.contains("'DISCOVERED', 'OBSERVING', 'READY', 'TRANSFERRING'")
                        && block.contains("'STAGED', 'PARSED', 'REGISTERING', 'APPENDING'"),
                "锚定候选必须覆盖全部 8 个非终态");
    }

    @Test
    void rootPairingEqualityStaysInSql() throws IOException {
        // 扫描批查配对（2026-09-28 外审 SIX-1 收口）：请求根→行的等值判等必须在
        // SQL 侧完成（与 uk 同口径的列排序规则 ci 语义），配对查询保持逐请求根
        // 一条点查形态等值查询 + UNION ALL 融合、回显 requested_root——退化成
        // 纯 IN 批查（Java 侧按返回实体拼写建键）会让 ci 等价类的变体目录在
        // diff 里精确查找落空、误判新检查
        String xml = readResource("mapper/SyncJobMapper.xml");
        int pairs = xml.indexOf("\"selectRootJobPairsForSource\"");
        String block = pairs >= 0
                ? xml.substring(pairs, xml.indexOf("</select>", pairs)) : "";
        assertTrue(block.contains("source_id = #{sourceId}"));
        assertTrue(block.contains("remote_study_root = #{root}"),
                "配对判等必须是列上等值比较（SQL 侧裁决）");
        assertTrue(block.contains(" union all "),
                "配对查询按请求根 UNION ALL 融合");
        assertTrue(block.contains("#{root} as requested_root"),
                "请求拼写必须原样回显（requested_root）");
        assertTrue(block.contains("id as job_id"),
                "配对输出桥接实体用的 id");
    }

    @Test
    void artifactUpsertIsIdempotentNoOp() throws IOException {
        // 发现层只写 PENDING 事实：uk 撞键不改写 mtime/size（同路径变化不算新证据）。
        // 唯一例外=FAILED 复位（2026-09-10 部分发布）：同路径作为新证据重新入账时
        // 坏文件回 PENDING 重走下载；处置中/已完成行仍绝不被发现层改写。
        // markFailed 是下载段处置流转（mapper 头注 V3 扩面预告的 FAILED 入口），
        // 只允许 PENDING→FAILED；delete 仍绝对禁止（账号无删除权限，孤儿行无害）。
        String xml = readResource("mapper/SyncArtifactMapper.xml");
        int upsert = xml.indexOf("\"upsertPendingFacts\"");
        String upsertBlock = upsert >= 0
                ? xml.substring(upsert, xml.indexOf("</insert>", upsert)) : "";
        assertTrue(upsertBlock.contains("state = if(state = 'FAILED', 'PENDING', state)"),
                "upsert 撞键只允许 FAILED 复位，其他状态一律不动");
        assertTrue(!upsertBlock.contains("source_mtime = values")
                        && !upsertBlock.contains("file_size = values"),
                "同路径 mtime/size 变化不算新证据，不得改写");
        assertTrue(upsertBlock.contains("'PENDING'"),
                "发现层只允许落 PENDING 行");
        int markFailed = xml.indexOf("\"markFailed\"");
        String markFailedBlock = markFailed >= 0
                ? xml.substring(markFailed, xml.indexOf("</update>", markFailed)) : "";
        assertTrue(markFailedBlock.contains("state = 'PENDING'"),
                "工件终局只允许 PENDING→FAILED（已处置/已复位行不被改写）");
        assertTrue(!xml.toLowerCase().contains("<delete"),
                "artifact 面禁止 delete");
    }

    @Test
    void scanChunkGuardsAreInSql() throws IOException {
        // v6.1 分块扫描块状态（sync_scan_chunk）：块级跳过只认 last_success_at，
        // 成功清零失败计数（对称退避）、劈分退役同样清零（v3.31：终态父块不再扫）、
        // 幂等建块 no-op、只 UPDATE 不 DELETE
        String xml = readResource("mapper/ScanChunkMapper.xml");
        assertTrue(xml.contains("on duplicate key update hospital_code = values(hospital_code)"),
                "ensureChunk 必须幂等（ON DUPLICATE no-op）");
        int success = xml.indexOf("\"markScanSuccessForSource\"");
        String successBlock = success >= 0
                ? xml.substring(success, xml.indexOf("</update>", success)) : "";
        assertTrue(successBlock.contains("last_success_at = NOW(3)")
                        && successBlock.contains("fail_count = 0"),
                "块成功必须写成功水位并清零失败计数");
        int failure = xml.indexOf("\"markScanFailureForSource\"");
        String failureBlock = failure >= 0
                ? xml.substring(failure, xml.indexOf("</update>", failure)) : "";
        assertTrue(failureBlock.contains("fail_count = fail_count + 1"),
                "块失败必须原子自增失败计数");
        assertTrue(failureBlock.contains("status != 'SPLIT'"),
                "失败计数不得写回已退役 SPLIT 行（退役块不再扫描、计数永无清零路径，"
                        + "写回即失败面巡检永久误报——2026-09-23 外审 P2 纵深防御）");
        int split = xml.indexOf("\"markSplitForSource\"");
        String splitBlock = split >= 0
                ? xml.substring(split, xml.indexOf("</update>", split)) : "";
        assertTrue(splitBlock.contains("fail_count = 0"),
                "劈分退役必须清零失败计数（SPLIT 为终态，成功清零路径永不再命中父块，"
                        + "残留瞬时失败计数会永久污染失败面巡检）");
        assertTrue(!xml.toLowerCase().contains("<delete"),
                "块表 Mapper 禁止 delete（账号无删除权限，孤儿行无害）");
    }

    @Test
    void counterWritesAreFencedAndColumnSafe() throws IOException {
        // PR-V3 判死计数（6.2）：递增/清零必须带令牌守卫（被接管的旧持有者写不进来）；
        // 列名只允许 choose 硬编码分支，禁 ${} 拼接
        String xml = readResource("mapper/SyncJobMapper.xml");
        int increment = xml.indexOf("\"incrementJobCounter\"");
        assertTrue(increment > 0, "缺少 incrementJobCounter 语句");
        String incrementBlock = xml.substring(increment, xml.indexOf("</update>", increment));
        assertTrue(incrementBlock.contains("and claim_token = #{claimToken}"),
                "计数递增必须带令牌守卫");
        assertTrue(incrementBlock.contains("+ 1"), "递增语句必须原子自增");
        assertTrue(!incrementBlock.contains("${"), "计数列名禁止 ${} 拼接");

        int clear = xml.indexOf("\"clearJobCounter\"");
        assertTrue(clear > 0, "缺少 clearJobCounter 语句");
        String clearBlock = xml.substring(clear, xml.indexOf("</update>", clear));
        assertTrue(clearBlock.contains("and claim_token = #{claimToken}"),
                "计数清零必须带令牌守卫");
        assertTrue(clearBlock.contains("= 0"), "清零语句必须置 0");
        assertTrue(!clearBlock.contains("${"), "清零列名禁止 ${} 拼接");
    }

    @Test
    void sourceVanishGuardsAreInSql() throws IOException {
        String xml = readResource("mapper/SyncArtifactMapper.xml");
        int dangling = xml.indexOf("\"findPendingDangling\"");
        assertTrue(dangling > 0, "缺少 findPendingDangling 语句");
        String danglingBlock = xml.substring(dangling, xml.indexOf("</select>", dangling));
        assertTrue(danglingBlock.contains("a.state = 'PENDING'")
                        && danglingBlock.contains("not exists")
                        && danglingBlock.contains("collate utf8mb4_general_ci"),
                "悬行候选必须与 countPending 同口径（PENDING+not exists image360+COLLATE）");
        int reset = xml.indexOf("\"resetSourceVanished\"");
        assertTrue(reset > 0, "缺少 resetSourceVanished 语句");
        String resetBlock = xml.substring(reset, xml.indexOf("</update>", reset));
        assertTrue(resetBlock.contains("state = 'FAILED'")
                        && resetBlock.contains("error_class = 'SOURCE_VANISHED'"),
                "复位守卫=FAILED 且 error_class SOURCE_VANISHED（解析类 FAILED 不复活）");
        int markFailed = xml.indexOf("\"markFailed\"");
        String markFailedBlock = markFailed >= 0
                ? xml.substring(markFailed, xml.indexOf("</update>", markFailed)) : "";
        assertTrue(markFailedBlock.contains("state = 'PENDING'"),
                "除名与部分发布同通道：只允许 PENDING→FAILED（已复位行不被重复改写）");
        // 防抖计数列在 job 侧 choose 硬编码分支内（counterWritesAreFencedAndColumnSafe
        // 已钉令牌守卫与禁 ${}，此处只钉分支存在）
        String jobXml = readResource("mapper/SyncJobMapper.xml");
        assertTrue(jobXml.contains("source_missing_count = source_missing_count + 1")
                        && jobXml.contains("source_missing_count = 0"),
                "源删防抖计数必须走 choose 硬编码递增/清零分支");
        // 审 F2：计数与指纹同笔整写（观察语句带令牌围栏双列赋值），复活/清零
        // 同清指纹——残留指纹会让清零后的新缺失集合被误判"轮换"
        int observe = jobXml.indexOf("\"recordSourceMissingObservation\"");
        assertTrue(observe > 0, "缺少 recordSourceMissingObservation 语句");
        String observeBlock = jobXml.substring(observe,
                jobXml.indexOf("</update>", observe));
        assertTrue(observeBlock.contains("and claim_token = #{claimToken}")
                        && observeBlock.contains("source_missing_count = #{observations}")
                        && observeBlock.contains(
                                "source_missing_fingerprint = #{fingerprint}"),
                "观察整写必须带令牌围栏且计数指纹同笔");
        assertTrue(jobXml.contains("source_missing_fingerprint = null"),
                "复活/清零必须同清指纹（choose 清零分支与 reviveTerminal）");
    }

    private static String readDdl() throws IOException {
        // mvn test 的工作目录=工程根；ops/ 不入 classpath，直接按文件读
        Path path = Paths.get(DDL_PATH);
        assertTrue(Files.exists(path),
                "缺少台账 DDL 脚本: " + path.toAbsolutePath());
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static String readResource(String path) {
        InputStream in = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream(path);
        assertNotNull(in, "缺少 Mapper 资源: " + path);
        try (Scanner scanner = new Scanner(in, StandardCharsets.UTF_8.name())) {
            return scanner.useDelimiter("\\A").next();
        }
    }
}
