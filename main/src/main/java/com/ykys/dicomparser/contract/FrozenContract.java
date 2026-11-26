package com.ykys.dicomparser.contract;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 现网冻结表契约（方案书 v6.0；v4 版七表中的 hsd_exam/DWD 两表随介质表
 * 退役整体删除——v6 行集血缘全部自有：检查级 sync_job、序列级 sync_series、
 * 影像 image360）。
 *
 * <p>数据源归属：master = Oracle（厂商注册库）；360 = MySQL 业务库
 * （image360 与 v6 自有台账四表同库——"image360 发布与台账状态同本地事务"
 * 的前提，代码设计 6.9）。
 *
 * <p>列清单取自当前生产 Mapper XML 的实际读写列（以代码为准）。
 */
public final class FrozenContract {

    /** 360 影像元数据表（解析产物，与台账状态发布同事务）。
     *  溯源 XML 原为旧链路 Image360Mapper.xml，旧任务删除后其零调用已删
     * （2026-09-03），指针改指新链路实际读写的 Image360ScopedMapper.xml。 */
    public static final FrozenTable IMAGE_360 = new FrozenTable(
            "image360", "360", "mapper/Image360ScopedMapper.xml",
            "series_instance_uid", "instance_number", "sop_instance_uid", "patient_orientation",
            "image_type", "instance_creation_date", "instance_creation_time", "acquisition_number",
            "acquisition_date", "acquisition_time", "image_comments", "storage_id",
            "document_path", "document_name", "image_position", "receive_time", "modality",
            "sop_class_uid", "image_height", "image_width", "bits_allocated", "bits_stored",
            "image_orientation", "transport_status", "parse_status", "file_type", "domain_id",
            "source_document_path", "ftp_code");

    /** Oracle 厂商库-检查表 */
    public static final FrozenTable GENERAL_STUDY = new FrozenTable(
            "GENERALSTUDY", "master", "mapper/StudyMapper.xml",
            "COMMONSTUDYID", "HOSPITALID", "PATIENTID", "PATIENTNAME", "PATIENTBIRTHDATE",
            "PATIENTSEX", "STUDYINSTANCEUID", "STUDYDATE", "STUDYTIME", "ACCESSIONNUMBER",
            "REFERRINGPHYSICIANSNAME", "STUDYDESCRIPTION", "STUDYID", "LASTSTATUSCHANGETIME",
            "COMMENTS", "PATIENTAGE");

    /** Oracle 厂商库-序列表 */
    public static final FrozenTable GENERAL_SERIES = new FrozenTable(
            "GENERALSERIES", "master", "mapper/SeriesMapper.xml",
            "COMMONSERIESID", "COMMONSTUDYID", "STUDYINSTANCEUID", "SERIESINSTANCEUID",
            "MODALITY", "SERIESNUMBER", "SERIESDATE", "SERIESTIME", "PERFORMINGPHYSICIANSNAME",
            "SERIESDESCRIPTION", "PATIENTPOSITION", "PROTOCOLNAME", "OPERATORSNAME",
            "BODYPARTEXAMINED", "LATERALITY", "CALLINGAETITLE", "STORAGEID", "THUMBPATH",
            "THUMBFILENAME", "COMMENTS", "SLICESPACING", "INSTITUTIONNAME");

    /** Oracle 厂商库-影像表 */
    public static final FrozenTable GENERAL_IMAGE = new FrozenTable(
            "GENERALIMAGE", "master", "mapper/ImageMapper.xml",
            "COMMONIMAGEID", "COMMONSERIESID", "SERIESINSTANCEUID", "INSTANCENUMBER",
            "SOPINSTANCEUID", "PATIENTORIENTATION", "IMAGETYPE", "INSTANCECREATIONDATE",
            "INSTANCECREATIONTIME", "ACQUISITIONNUMBER", "ACQUISITIONDATETIME", "IMAGECOMMENTS",
            "STORAGEID", "DOCUMENTPATH", "DOCUMENTNAME", "IMAGEPOSITION", "RECEIVETIME",
            "MODALITY", "SOPCLASSUID", "IMAGEHEIGHT", "IMAGEWIDTH", "BITSALLOCATED",
            "BITSSTORED", "COMMENTS", "LASTSTATUSCHANGEDATE", "FILEMD5", "IMAGEORIENTATION",
            "ACQUISITIONDATE", "ACQUISITIONTIME");

    private static final List<FrozenTable> TABLES = Collections.unmodifiableList(Arrays.asList(
            IMAGE_360, GENERAL_STUDY, GENERAL_SERIES, GENERAL_IMAGE));

    /** Oracle 主键序列（注册插入依赖） */
    public static final List<String> ORACLE_SEQUENCES = Collections.unmodifiableList(Arrays.asList(
            "GENERALSTUDY_SEQ", "GENERALSERIES_SEQ", "GENERALIMAGE_SEQ"));

    private FrozenContract() {
    }

    public static List<FrozenTable> tables() {
        return TABLES;
    }

    public static FrozenTable byName(String tableName) {
        for (FrozenTable t : TABLES) {
            if (t.name().equalsIgnoreCase(tableName)) {
                return t;
            }
        }
        throw new ContractViolationException("未冻结的表: " + tableName);
    }

    /** 契约校验：四表齐全、无重名、列集合非空（供契约测试调用） */
    static void assertIntegrity() {
        if (TABLES.size() != 4) {
            throw new ContractViolationException("冻结表应为 4 张，实际 " + TABLES.size());
        }
        Map<String, FrozenTable> seen = new LinkedHashMap<String, FrozenTable>();
        for (FrozenTable t : TABLES) {
            if (t.columns().isEmpty()) {
                throw new ContractViolationException("表 " + t.name() + " 列集合为空");
            }
            if (seen.put(t.name().toUpperCase(), t) != null) {
                throw new ContractViolationException("表名重复: " + t.name());
            }
        }
        if (ORACLE_SEQUENCES.size() != 3) {
            throw new ContractViolationException("Oracle 序列应为 3 个");
        }
    }
}
