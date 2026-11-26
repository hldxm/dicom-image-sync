package com.ykys.dicomparser.domain.policy;

/**
 * Series UID 长度规则（单一权威）：解析门禁（DicomValidationPolicy）与
 * 注册防御（RegistrationPlanFactory）共用，防两端口径漂移——
 * 门禁缺长度校验时非法 UID 一路发布进 image360/sync_series 才被注册段
 * 拦下，卡死在防御等待（测试集 C04 黑盒证据，PR-V6c 前移收口）。
 */
public final class SeriesUidRule {

    /** sync_series.series_instance_uid 合法长度下限（与旧链 -31 口径一致） */
    public static final int MIN_LENGTH = 15;

    private SeriesUidRule() {
    }

    public static boolean isValid(String uid) {
        return uid != null && uid.length() >= MIN_LENGTH;
    }
}
