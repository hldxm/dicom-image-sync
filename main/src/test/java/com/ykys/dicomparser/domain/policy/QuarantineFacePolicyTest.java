package com.ykys.dicomparser.domain.policy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QUARANTINED 隔离面指纹判别（2026-10-13 外审 F1）：六个注册侧产点消息
 * 全命中=登记面（新文件追加通道放行）；下载面各族消息/空值=保守扣押。
 * 指纹表与产点消息常量一一对应——产点改文案必须同步两侧。
 */
class QuarantineFacePolicyTest {

    @Test
    void registrationExamServiceMessagesAreRegistrationFace() {
        // RegistrationExamService 三处产点（携带动态后缀的真实形态）
        assertTrue(QuarantineFacePolicy.isRegistrationFace(
                "Oracle 契约冲突，转人工裁决: GENERALIMAGE 已存在但不属于预期 Series"));
        assertTrue(QuarantineFacePolicy.isRegistrationFace(
                "uk 认领台账缺失（工件已 UK_CLAIMED 而认领行不在场），人工核对"));
        assertTrue(QuarantineFacePolicy.isRegistrationFace(
                "uk 认领 Oracle 证据不足（对手影像未注册 2/5），人工核对"));
    }

    @Test
    void planFactoryTerminalMessagesAreRegistrationFace() {
        // RegistrationPlanFactory 防御终局三处产点
        assertTrue(QuarantineFacePolicy.isRegistrationFace(
                "台账未绑定Study UID而行集已发布（防御终局），待人工核查"));
        assertTrue(QuarantineFacePolicy.isRegistrationFace(
                "series_instance_uid 长度非法（防御终局），已发布行集待人工核查: ...12345678"));
        assertTrue(QuarantineFacePolicy.isRegistrationFace(
                "认领工件存在但登记计划为空，必须核对认领台账"));
    }

    @Test
    void downloadFaceMessagesStayHeld() {
        // 下载面各族（文件本体未入库，追加只会撞同一冲突）
        assertFalse(QuarantineFacePolicy.isRegistrationFace(
                "目录归属冲突：批内含 3 个 Study，转人工裁决"));
        assertFalse(QuarantineFacePolicy.isRegistrationFace(
                "目录归属冲突：同院另一目录已绑定该 Study"));
        assertFalse(QuarantineFacePolicy.isRegistrationFace(
                "追加文件目录归属冲突：文件内Study UID与已绑定不一致"));
        assertFalse(QuarantineFacePolicy.isRegistrationFace(
                "目录归属冲突：Series 在其他检查目录存在成功行，转人工裁决"));
        assertFalse(QuarantineFacePolicy.isRegistrationFace(
                "确定性解析非法：SOP_EMPTY"));
        assertFalse(QuarantineFacePolicy.isRegistrationFace(
                "追加批确定性解析非法：CORRUPT"));
        assertFalse(QuarantineFacePolicy.isRegistrationFace(
                "确定性失败连续5次，转人工裁决"));
        assertFalse(QuarantineFacePolicy.isRegistrationFace(
                "数据冲突连续3次，转人工裁决: 额外成功记录"));
        assertFalse(QuarantineFacePolicy.isRegistrationFace(
                "追加批数据冲突，转人工裁决: 唯一索引冲突"));
    }

    @Test
    void waitingVariantAndBlankAreNotRegistrationFace() {
        // 前缀判别精度：PlanFactory waiting 消息与 terminal 消息同头不同身，
        // 不得误吞（waiting 不落终态，这里只是判别精度钉子）
        assertFalse(QuarantineFacePolicy.isRegistrationFace(
                "台账未绑定Study UID待核查"));
        // 空值族（历史行/人工改写后无指纹）保守扣押
        assertFalse(QuarantineFacePolicy.isRegistrationFace(null));
        assertFalse(QuarantineFacePolicy.isRegistrationFace(""));
        assertFalse(QuarantineFacePolicy.isRegistrationFace("人工处置中"));
    }
}
