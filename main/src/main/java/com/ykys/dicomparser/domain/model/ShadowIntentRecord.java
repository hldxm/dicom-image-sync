package com.ykys.dicomparser.domain.model;

import lombok.Builder;
import lombok.Value;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 影子写入意图记录（代码设计 5.7 / 18.6，#20 口径 2026-08-26 冻结）。
 * 序列化为单一 shadow-intent.jsonl 中的一行，type 字段区分文件发布计划、
 * image360 意图与 Oracle 意图（Oracle 意图 PR-7 起使用）。
 * 脱敏口径：payload 中命中敏感键（患者姓名/ID 等直接标识字段）的值在序列化时
 * 一律替换为 sha256 前 16 位——新旧两侧同源数据哈希一致仍可判等值，
 * 差异审计能力不受损。普通日志只记录 runId/traceId、数量和哈希。
 */
@Value
@Builder
public class ShadowIntentRecord {

    Type type;

    String runId;

    String traceId;

    Instant recordedAt;

    String domainId;

    Integer examPk;

    String hospitalCode;

    /** 记录体：键值均为可审计字段（UID/相对路径/SHA-256/标志/状态码/计数/时间） */
    Map<String, Object> payload;

    public enum Type {
        FILE_PUBLISH_PLAN,
        IMAGE360_INTENT,
        ORACLE_INTENT
    }

    public Map<String, Object> toOrderedMap() {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("type", type.name());
        map.put("runId", runId);
        map.put("traceId", traceId);
        map.put("recordedAt", recordedAt == null ? null : recordedAt.toString());
        map.put("domainId", domainId);
        map.put("examPk", examPk);
        map.put("hospitalCode", hospitalCode);
        if (payload != null) {
            map.putAll(payload);
        }
        return map;
    }
}
