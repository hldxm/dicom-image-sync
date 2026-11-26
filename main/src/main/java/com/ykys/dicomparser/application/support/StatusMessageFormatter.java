package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.domain.model.ProcessingFailure;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 状态消息格式器（代码设计 9.2 / 13.1）：固定中文、简短、无换行、
 * 无患者信息与完整路径——路径等细节靠 traceId 关联结构化日志。
 * dcm_parse_msg 只承载"发生了什么类别 + 去哪查"，不承载诊断细节。
 */
@Component
public class StatusMessageFormatter {

    /** 消息硬上限：超长截断（列宽历史宽松，但交付口径保持简短） */
    static final int MAX_LENGTH = 120;

    /**
     * 可见性验证备注固定前缀（代码设计 12 章）：验证失败写入 dcm_parse_msg、
     * 复核通过自动清除的唯一标识。SQL 侧清除语句（ExamMapper.clearVerificationNote）
     * 的 LIKE 与此串硬约定一致，改前缀必须两处同改。
     */
    public static final String VERIFICATION_NOTE_PREFIX = "可见性验证未通过";

    public String downloadFailure(List<StagedFileResult> staged, String traceId) {
        int transfer = 0;
        int parse = 0;
        int deterministic = 0;
        int attribution = 0;
        int blankSop = 0;
        for (StagedFileResult file : staged) {
            if (file.getFailure() == null) {
                continue;
            }
            ProcessingFailure.Kind kind = file.getFailure().getKind();
            if (kind == null) {
                // 防御：kind 缺失按无效文件计，绝不让消息格式化抛 NPE
                deterministic++;
                continue;
            }
            switch (kind) {
                case TRANSFER_FAILED:
                    transfer++;
                    break;
                case PARSE_FAILED:
                    parse++;
                    break;
                case BLANK_SOP_UID:
                    blankSop++;
                    break;
                case ATTRIBUTION_CONFLICT:
                    attribution++;
                    break;
                case DETERMINISTIC_INVALID:
                default:
                    deterministic++;
                    break;
            }
        }
        StringBuilder sb = new StringBuilder("下载失败：");
        boolean any = false;
        any |= appendCount(sb, "传输", transfer);
        any |= appendCount(sb, "解析", parse);
        any |= appendCount(sb, "无效", deterministic);
        any |= appendCount(sb, "归属冲突", attribution);
        any |= appendCount(sb, "UID为空", blankSop);
        if (!any) {
            sb.append("存在失败文件");
        }
        sb.append("，详情见日志 ");
        sb.append(traceId);
        return truncate(sb.toString());
    }

    public String unexpectedDownloadFailure(String traceId) {
        return truncate("处理异常，请联系运维 " + traceId);
    }

    /**
     * 混合批部分发布（2026-09-10 审核批 1 缺陷 1）：单 Study 批内解析类
     * 坏文件不再拖垮整目录——干净子集照常发布，失败子集记失败边界行 +
     * 工件 FAILED。消息只报两侧行数，细节靠 traceId 关联日志。
     */
    public String partialPublish(int failedCount, int publishedCount, String traceId) {
        return partialPublish(failedCount, publishedCount, 0, traceId);
    }

    /**
     * 混合批部分发布＋归属冲突停放（2026-10-14 下载零容忍批）：归属冲突
     * 失败行不再投影丢字节，改停放待归属——heldCount>0 时消息带停放计数；
     * heldCount=0 与原两参文案逐字一致（历史行判别锚不动）。
     */
    public String partialPublish(int failedCount, int publishedCount, int heldCount,
                                 String traceId) {
        String base = "部分发布：失败" + failedCount + "个已记失败行，正常发布"
                + publishedCount + "个";
        if (heldCount > 0) {
            base += "，归属冲突停放" + heldCount + "个待归属";
        }
        return truncate(base + "，详情见日志 " + traceId);
    }

    /** 注册链路兜底异常（7.1 catch 分支）：保持 2，只留排查线索 */
    public String registrationFailure(String traceId) {
        return truncate("注册异常，请联系运维 " + traceId);
    }

    /**
     * 可见性验证失败备注（代码设计 12 章）：状态保持 3，仅在 dcm_parse_msg
     * 落"发生了什么类别 + 去哪查"——首条事实 + 总项数 + reportId（关联
     * 告警/日志），立即触发路径另附 traceId（复核路径无 traceId 则省略）。
     * 查询异常类事实（"验证查询异常…"）与文件缺失类事实天然区分措辞。
     */
    public String verificationNote(String firstFailure, int failureCount,
                                   String reportId, String traceId) {
        StringBuilder sb = new StringBuilder(VERIFICATION_NOTE_PREFIX).append('：')
                .append(firstFailure)
                .append("（共").append(failureCount).append("项，reportId=")
                .append(reportId);
        if (traceId != null && !traceId.isEmpty()) {
            sb.append("，traceId=").append(traceId);
        }
        sb.append("）");
        return truncate(sb.toString());
    }

    private boolean appendCount(StringBuilder sb, String label, int count) {
        if (count <= 0) {
            return false;
        }
        if (sb.charAt(sb.length() - 1) != '：') {
            sb.append('，');
        }
        sb.append(label).append(count);
        return true;
    }

    private String truncate(String message) {
        String cleaned = message.replace('\n', ' ').replace('\r', ' ').trim();
        if (cleaned.length() <= MAX_LENGTH) {
            return cleaned;
        }
        return cleaned.substring(0, MAX_LENGTH - 3) + "...";
    }
}
