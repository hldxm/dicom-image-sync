package com.ykys.dicomparser.port;

import java.nio.file.Path;

/**
 * 轻量 DICOM 头段读取端口（2026-09-30 变换孪生证据批，外审 C29 边界1/3）：
 * 只读到 (7FE0,0010) PixelData 前停——(0020,000E) SeriesInstanceUID 恒在其
 * 前，头段信息齐备而不进像素数据，供注册计划工厂的孪生证据核验用（完整
 * 解析/规范化走 DicomProcessor，两者语义不同勿混用）。
 *
 * <p>证据不足语义在端口收口：任何读取/解析/头值缺失失败一律返回 null，
 * 由调用方按「证据不完整＝不合并」处理；实现不得以异常外抛替代。
 */
public interface DicomSeriesUidReader {

    /** @return 头段携带的 SeriesInstanceUID（已 trim）；不可读/非法/缺失返回 null */
    String readSeriesInstanceUid(Path file);
}
