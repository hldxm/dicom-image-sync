-- 影子差异比对：旧链路 image360 行导出（待确认 #20 冻结口径）
-- 库：image360 所在 MySQL 库（现网 360 库 / 开发 203.0.113.68:3307）
-- 产物：JSONL，字段名与影子制品 IMAGE360_INTENT payload 对齐（见 scripts/shadow/README.md）
-- 用法：mysql --batch --raw ... < legacy-export.sql > legacy-export.jsonl
--       （--batch --raw 输出制表符分隔行，下方 SELECT 已把整行拼成单列 JSON 文本；
--         首行列头请手工去除或加 -N 参数）
--
-- 口径说明：
-- * 只导差异比对需要的字段（身份键 + 等值字段），患者直接标识不在 image360 行内，
--   不参与导出；如需扩展比对患者维度，哈希口径 = sha256 前 16 位（#20）。
-- * 时间窗口 :start_time/:end_time 由运维按切换窗口代入（receive_time 区间）。

SELECT CONCAT(
    '{"domainId":"',        IFNULL(domain_id, ''),            '",',
    '"seriesInstanceUid":"',IFNULL(series_instance_uid, ''),  '",',
    '"sopInstanceUid":"',   IFNULL(sop_instance_uid, ''),     '",',
    '"documentPath":"',     IFNULL(document_path, ''),        '",',
    '"documentName":"',     IFNULL(document_name, ''),        '",',
    '"transportStatus":',   IFNULL(transport_status, 'null'), ',',
    '"parseStatus":',       IFNULL(parse_status, 'null'),     ',',
    '"fileType":"',         IFNULL(file_type, ''),            '",',
    '"storageId":',         IFNULL(storage_id, 'null'),       ',',
    '"ftpCode":"',          IFNULL(ftp_code, ''),             '",',
    '"sourceDocumentPath":"', IFNULL(source_document_path, ''), '"}'
) AS jsonl
FROM image360
WHERE receive_time >= :start_time
  AND receive_time <  :end_time
ORDER BY domain_id, series_instance_uid, sop_instance_uid, document_path, document_name;
