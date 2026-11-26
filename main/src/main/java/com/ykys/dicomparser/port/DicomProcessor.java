package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.DicomProcessingOutput;
import com.ykys.dicomparser.domain.model.HospitalProfile;

import java.nio.file.Path;
import java.util.SortedSet;

/**
 * DICOM 处理端口（代码设计 5.4）。
 * 职责：识别内容、受限解压、读取 DICOM、形成元数据、必要时写规范化成品并复读验证。
 * 不写 image360、不改检查状态、不做 UID 归属判定（调用方职责）。
 * 接口不接收单一“预期 Series”——解析前无法知道归属，只接收该下载路径在
 * 快照中聚合的全部候选 Series UID（本实现当前不使用候选集，签名按 5.4 冻结保留）。
 */
public interface DicomProcessor {

    /**
     * @param downloadedFile      本次任务下载的源文件（暂存 .ready 原始字节）
     * @param normalizedReadyFile 规范化成品目标（任务私有暂存区内，调用方保证目录存在）
     * @param candidateSeriesInstanceUids 该远端路径聚合出的全部候选 Series UID
     * @param profile             医院 Profile（字符集/重写开关等）
     */
    DicomProcessingOutput parseAndNormalize(Path downloadedFile,
                                            Path normalizedReadyFile,
                                            SortedSet<String> candidateSeriesInstanceUids,
                                            HospitalProfile profile);
}
