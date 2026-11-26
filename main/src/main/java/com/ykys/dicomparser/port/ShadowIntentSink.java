package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.ShadowArtifactManifest;
import com.ykys.dicomparser.domain.model.ShadowIntentRecord;

/**
 * 影子写入意图端口（代码设计 5.7，#20 口径 2026-08-26 冻结）。
 * 默认文件实现只允许写入隔离的 {@code <shadow-root>/<runId>/}，
 * 生成单一 shadow-intent.jsonl 与 manifest.sha256，不做多制品、多格式扩展。
 */
public interface ShadowIntentSink extends AutoCloseable {

    /** 追加一条意图（实现必须串行化并做脱敏）；封印后追加即违约 */
    void append(ShadowIntentRecord intent);

    /** 封印并计算校验和；封印后制品只读 */
    ShadowArtifactManifest sealAndChecksum();

    @Override
    void close();
}
