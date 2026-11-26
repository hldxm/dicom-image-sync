package com.ykys.syncmonitor.collect.model;

import java.util.List;

/** 失败明细页数据（分页）。 */
public class FailuresData {

    /** null 表示统计不可用，不能当作零失败。 */
    public Long total;
    public List<FailureItem> items;
    /** 去重后的失败原因列表（筛选项） */
    public List<String> reasons;
    /** 全院失败存量，独立于当前原因筛选；null 表示统计不可用。 */
    public List<FilterCount> hospitalCounts;
    /** 当前医院范围内各原因的存量，独立于当前原因筛选。 */
    public List<FilterCount> reasonCounts;
    /** live 模式下查询降级的提示（页面黄条展示），mock 恒为空 */
    public List<String> warnings;

    public static class FilterCount {
        public String value;
        public String label;
        public long count;

        public FilterCount(String value, String label) {
            this.value = value;
            this.label = label;
        }
    }

    public static class FailureItem {
        public long id;
        public String hospital;
        public String reason;       // 中文失败原因（error_class 映射后）
        public String errorClass;   // 原始内部分类（TRANSFER_FAILED 等）
        public String studyRoot;
        public String remotePath;
        public long sizeBytes;
        public String failedAt;
        public Integer retries; // null = 未采集，不等于未重试
    }
}
