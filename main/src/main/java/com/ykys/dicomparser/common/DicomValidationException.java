package com.ykys.dicomparser.common;

/**
 * DICOM 处理硬失败（代码设计 3.2 domain/exception 清单）：
 * 受限解压超限、Zip Slip、规范化成品写出或复读失败等。
 * 与“解析失败保持 0”不同——本异常表示处理链本身不可继续，
 * 由调用方按确定性失败分类处理（整批保持 0 并告警）。
 */
public class DicomValidationException extends RuntimeException {

    public DicomValidationException(String message) {
        super(message);
    }

    public DicomValidationException(String message, Throwable cause) {
        super(message, cause);
    }
}
