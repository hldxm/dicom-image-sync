package com.ykys.dicomparser.domain.model;

import lombok.Value;

/**
 * uk 认领台账行（v3.68 uk 认领证据批）：发布撞 image360 idx_uid 认领跳过
 * 与事务 claimed-elsewhere 跳过两类认领的持久化记录。注册 no-op 出口按
 * SOP 验证 Oracle 对手资产在场、可见性验证/周期复核按认领口径核对——
 * 认领行不进本检查期望面（挂他检查名下），改验在场性。
 */
@Value
public class UkClaimRecord {

    Long jobId;

    /** 认领文件的 image360 口径路径（'/' + remote_study_root + '/' + remote_path） */
    String documentPath;

    /** 认领文件的 SOP Instance UID（与对手行同值，发布认领判据） */
    String sopInstanceUid;

    /** 对手锚：发布侧=对手行 source_document_path（截断）；事务侧=对手系列 id */
    String opponentRef;
}
