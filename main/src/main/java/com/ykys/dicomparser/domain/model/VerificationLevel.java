package com.ykys.dicomparser.domain.model;

/**
 * 可见性验证等级（代码设计 12 章）：registered != accepted——
 * 状态 3 只表示 Oracle 注册完成，是否可调阅由分级只读验证回答。
 * 每医院声明当前最高可执行等级；VIEWER 缺探针时按 FILE 执行并在报告注明。
 * accepted 只存在于验证结果/指标/验收报告，绝不写表或新状态码。
 */
public enum VerificationLevel {

    /** Oracle Study/Series/Image 数量、父子关系、业务 UID */
    DATABASE,

    /** Oracle 与 image360 的 storage/path/name 一致 */
    PATH,

    /** 最终文件存在、大小合理、服务账号可读 */
    FILE,

    /** 360 只读查询或实际调阅探针（一期无医院提供，回落 FILE） */
    VIEWER;

    /** 按等级执行的实际检查序列（含本级以下全部） */
    public boolean includes(VerificationLevel other) {
        return other == null || ordinal() >= other.ordinal();
    }
}
