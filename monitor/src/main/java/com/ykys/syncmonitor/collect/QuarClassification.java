package com.ykys.syncmonitor.collect;

/**
 * QUARANTINED 双面拆分（20261013 外审）：隔离不是同质状态——下载/解析面隔离
 * （多检查目录、确定性失败连击、追加批冲突、Study 绑定冲突、跨目录成功行收养）
 * 文件本体未入库，是真实失败；登记/归属裁决面隔离（Oracle 契约冲突、uk 认领、
 * 旧表登记异常、image360 唯一索引冲突）对方作业已发布＝影像已在库，三表弃用
 * 口径下计成功。按 sync_job.message 指纹白名单区分：指纹与主服务隔离写点对应
 * （LedgerDownloadService/StockAdoptionService 下载面 vs RegistrationExamService
 * 登记面）；未命中指纹的（登记面 build 短信可变）一律归登记面计成功——宁可漏报
 * 失败，不把在库证据件误报成失败。
 *
 * 「数据冲突连续」按冲突细节二分（20261014 xxx3 实证修订；20261016 xxx1 增补）：
 * 该指纹出自 LedgerDownloadService 的 DataConflictException 单一 catch，罩着
 * 多类冲突——细节带「image360 唯一索引冲突」＝同 SOP 已在库（旧链他路径发布
 * 或同键并发先写，xxx3 20260815_4~20260823_4 存量族 254 条全此形态）；细节带
 * 「outside the configured storage root」＝MultiSourceIdentityService 收养分支
 * （该 SOP 在 image360 已有成功行、其正式路径在现行 final-root 之外＝旧链时代
 * 落盘，xxx1 2026-09-08 存量池 318 条全此形态、封闭池复活循环）——两者影像
 * 均已在库，归登记面计成功；其余细节（final 已存在不同内容等下载面冲突）
 * 文件本体未入库，仍计下载面失败。
 *
 * 术语（20261018 注册概念退出监控呈现）：登记面/下载面是主服务侧写点归属词，
 * 监控呈现口径下即「已在库（计成功）／文件未入库（计隔离）」——拆分本身是
 * 下载完整性判断，与注册是否继续无关。
 */
final class QuarClassification {

    /** 下载/解析面隔离指纹（LIKE 中缀模式，与 jar 隔离写点同文）；「数据冲突连续」
     *  不在此列——它按细节二分，见 {@link #dataConflictPredicate} */
    static final String[] DOWNLOAD_SIDE_PATTERNS = {
            "quarantined: multi-study directory (",
            "quarantined: (appending) deterministic-invalid (",
            "确定性失败连续",                       // …次，转人工裁决
            "追加批数据冲突，转人工裁决",
            "quarantined: (appending) study-uid bind conflict",
            "quarantined: cross-directory series success rows",
    };

    /** 「数据冲突连续」的在库证据细节（20261016 xxx1 增补第二条）：命中任一＝
     *  登记面（计成功），未命中＝下载面 */
    static final String DATA_CONFLICT_PREFIX = "数据冲突连续";
    static final String[] IN_LIBRARY_CONFLICT_DETAILS = {
            "image360 唯一索引冲突",               // 同 SOP 已在库（xxx3 idx_uid 族）
            "outside the configured storage root", // 360 成功行收养、正式路径在现行根外（xxx1 storage-root 族）
    };

    /** 下载面计数 SQL 谓词；alias 为 sync_job 别名（无别名传 null/空） */
    static String downloadSidePredicate(String alias) {
        String column = alias == null || alias.isEmpty() ? "message" : alias + ".message";
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < DOWNLOAD_SIDE_PATTERNS.length; i++) {
            if (i > 0) { sb.append(" OR "); }
            sb.append(column).append(" LIKE '%").append(DOWNLOAD_SIDE_PATTERNS[i]).append("%'");
        }
        // 「数据冲突连续」细节二分：带任一在库证据细节的归登记面（NOT LIKE 排除）
        sb.append(" OR (").append(column).append(" LIKE '%").append(DATA_CONFLICT_PREFIX).append("%'");
        for (String detail : IN_LIBRARY_CONFLICT_DETAILS) {
            sb.append(" AND ").append(column).append(" NOT LIKE '%").append(detail).append("%'");
        }
        return sb.append("))").toString();
    }

    private QuarClassification() { }
}
