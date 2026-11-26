package com.ykys.dicomparser.adapter.dicom;

import com.ykys.dicomparser.port.DicomSeriesUidReader;
import org.dcm4che3.data.Tag;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;

/**
 * {@link DicomSeriesUidReader} 适配实现：包一层 DicomDecoder.decodeHeader
 * （与 decode() 同款内容嗅探/ZIP 安全门禁，只是提前停）。任何失败返回
 * null＝证据不足（端口语义），不向调用方抛异常。
 */
@Component
public class DicomHeaderSeriesUidReader implements DicomSeriesUidReader {

    private final DicomDecoder decoder;

    public DicomHeaderSeriesUidReader(DicomDecoder decoder) {
        this.decoder = decoder;
    }

    @Override
    public String readSeriesInstanceUid(Path file) {
        try {
            DicomDecoder.DecodedDicom decoded = decoder.decodeHeader(file);
            String uid = decoded.getDataset() == null
                    ? null : decoded.getDataset().getString(Tag.SeriesInstanceUID);
            return uid == null ? null : uid.trim();
        } catch (RuntimeException | IOException e) {
            return null;
        }
    }
}
