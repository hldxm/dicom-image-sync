package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.port.DicomSeriesUidReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

/**
 * 变换孪生 Series 合并的证据核验器（2026-09-30 外审修复批，C29-1；同日
 * 0015 复核 B7-1 扩双桶）：变换关系（L=transform(T)）只是「同一物理系列」
 * 的候选关系，不足以自证——接管解析的“首个成功样本”不构成全桶证据（外审
 * 边界1）。证据＝<b>两桶全部行</b>的最终文件头逐行解析 SeriesInstanceUID
 * 均等于真值 T：磁盘文件携带的是设备编号（老链变换只发生在 DB 写侧，文件
 * 头仍是设备真值），文件头就是行集键的独立真值源。
 *
 * <p>真值桶同入核验面（B7-1）：「T 桶行=本链发布解析产物」只是数据形态的
 * 经验前提、不是代码保证——sync_series/image360 行无来源标记，接管按行
 * UID 权威重建（文件头失配只计数不拒绝），旧链归属键可落真值形且其文件头
 * 可为第三系列 U。行集键不能反推键下文件内容，L 桶证据通过也不豁免 T 桶；
 * T 桶任一行头值≠T＝证据不足不合并，保持两键并存交事务侧响亮碰撞
 * （captureSeriesLiterals）。
 *
 * <p>证据天然限定医院/job/文件集合，且随每次计划构建重验——追加文件自动
 * 纳入核验面（追加异值＝下次构建即不并），存量 QUAR 作业复活重走计划即
 * 自带证据，零回填（外审边界3：不新增别名记录、不用变换关系二次“推导”）。
 * 任何一行缺失（防御）/解析失败/头值不符＝证据不完整不合并。文件缺失形态
 * 由工厂前置介质门禁先拦（waiting），本核验对缺失只做防御计数。
 */
@Slf4j
@Component
public class SeriesTwinEvidenceVerifier {

    private final RegisteredFileLocator fileLocator;
    private final DicomSeriesUidReader seriesUidReader;

    public SeriesTwinEvidenceVerifier(RegisteredFileLocator fileLocator,
                                      DicomSeriesUidReader seriesUidReader) {
        this.fileLocator = fileLocator;
        this.seriesUidReader = seriesUidReader;
    }

    /**
     * @return true＝字面桶与真值桶全体文件头解析均等于真值（同系列别名
     *         证据成立）；任一桶任一行缺失（防御）/解析失败/头值不符即
     *         false（证据不完整不合并）
     */
    public boolean twinBucketsMatchTruth(HospitalProfile profile, long jobId,
                                         String literal, String truth,
                                         List<Image360Record> literalRows,
                                         List<Image360Record> truthRows) {
        return bucketMatchesTruth(profile, jobId, "字面桶", literal, truth, literalRows)
                && bucketMatchesTruth(profile, jobId, "真值桶", truth, truth, truthRows);
    }

    /** 单桶核验：桶内全体文件头==真值 T；任一行异常即告警并判证据不足 */
    private boolean bucketMatchesTruth(HospitalProfile profile, long jobId,
                                       String bucketLabel, String bucketUid, String truth,
                                       List<Image360Record> rows) {
        int missing = 0;
        int unparseable = 0;
        int mismatched = 0;
        String firstOffender = null;
        for (Image360Record row : rows) {
            Path file;
            try {
                file = fileLocator.locate(profile, row);
            } catch (RuntimeException e) {
                file = null; // 防御：锚段不定态等契约异常＝证据不可得
            }
            if (file == null || !fileLocator.isReadableFile(file)) {
                missing++;
                continue;
            }
            String parsed = seriesUidReader.readSeriesInstanceUid(file);
            if (parsed == null) {
                unparseable++;
                continue;
            }
            if (!parsed.equals(truth)) {
                mismatched++;
                if (firstOffender == null) {
                    firstOffender = "sop=" + shortUid(row.getSopInstanceUid())
                            + " 头值=" + shortUid(parsed);
                }
            }
        }
        if (missing + unparseable + mismatched > 0) {
            log.warn("变换孪生合并证据核验未过（{}证据不完整，不合并，保持两键交事务碰撞判定）: "
                            + "job={} truth={} 桶键={} rows={} missing={} unparseable={} "
                            + "mismatched={}{}",
                    bucketLabel, jobId, shortUid(truth), shortUid(bucketUid), rows.size(),
                    missing, unparseable, mismatched,
                    firstOffender == null ? "" : " 首见=" + firstOffender);
            return false;
        }
        return true;
    }

    /** 日志脱敏：UID 只留末 8 字符（#20 口径，与工厂同款） */
    private static String shortUid(String uid) {
        if (uid == null) {
            return "(null)";
        }
        return uid.length() <= 8 ? "***" : "..." + uid.substring(uid.length() - 8);
    }
}
