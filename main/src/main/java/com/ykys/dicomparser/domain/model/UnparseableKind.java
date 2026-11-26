package com.ykys.dicomparser.domain.model;

/**
 * 确定性不可解析的细分原因（代码设计 6.2）：文件已成功读取但内容确定性非法，
 * 进入 UNPARSEABLE 终态（自动复活证据 = 目录内出现新文件）；
 * 对应旧 -22/-31 家族。尚不能证明永久的读取/解压/字符集异常不在此列
 * （保持非终态指数退避，见 DeterministicFailurePolicy）。
 */
public enum UnparseableKind {

    SOP_EMPTY("SOP UID 为空"),

    SERIES_UID_INVALID("Series UID 非法"),

    CORRUPT("内容损坏不可读");

    private final String message;

    UnparseableKind(String message) {
        this.message = message;
    }

    public String message() {
        return message;
    }
}
