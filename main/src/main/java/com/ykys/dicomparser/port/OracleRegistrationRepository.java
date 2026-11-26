package com.ykys.dicomparser.port;

import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;

import java.util.List;

/**
 * Oracle 注册仓储端口（代码设计 7.4 / 8.1 / 8.5）：只能在
 * OracleRegistrationTransaction 的 Oracle 本地事务中写。
 * 查询返回 List 显式表达多条；SOP 查询不过滤 STATUS。
 * 单行 INSERT 复用既有 save()（同序列同列集同默认值）；批量面（2026-09-23
 * 注册提速批 L2：500 图检查 ≈1533 次内网往返 → ≈12 次）= Series/SOP 批查
 * 两条 IN 语句 + GENERALIMAGE_SEQ 预取 + INSERT ALL 批量插入——列集与
 * ImageMapper.save() 29 列逐字一致（MapperSqlContractTest 列集一致性钉住），
 * 影响行数由调用方核对。
 */
public interface OracleRegistrationRepository {

    List<Study> findStudiesByInstanceUid(String studyInstanceUid);

    /**
     * 批量按 Study UID 反查（2026-09-24 写侧转化批）：变换档下 ensureStudy
     * 一次查「文件真值 ∪ 变换值」两键空间（行集归属裁决仍由事务内核做——
     * 返回 List 显式多条）。空列表=零调 mapper。
     */
    List<Study> findStudiesByInstanceUids(List<String> studyInstanceUids);

    List<Series> findSeriesByInstanceUid(String seriesInstanceUid);

    /** 按 SOP 查既有影像（不做 STATUS 过滤；归属/路径一致性由事务内核对） */
    List<Image> findImagesBySopInstanceUid(String sopInstanceUid);

    /**
     * 按 Series UID 查既有影像（PR-8 可见性验证用，12 章）：同样不做
     * STATUS 过滤、返回 List 显式多条——按序列核对行集是验证的期望比对单位。
     */
    List<Image> findImagesBySeriesInstanceUid(String seriesInstanceUid);

    /**
     * 批量按 Series UID 反查（L2）：单语句 IN 返回全部命中行，按 uid 分组
     * 判据与单查一致（不过滤 STATUS、同 UID 多行由事务核对面不变）；
     * 供锚定前置与 ensureSeries 共用一次往返。空列表=零调 mapper。
     */
    List<Series> findSeriesByInstanceUids(List<String> seriesInstanceUids);

    /**
     * 批量按 SOP 反查（L2）：同上口径单语句 IN；供 ensureImages 一次取全
     * 计划 SOP 的既有行。空列表=零调 mapper。
     */
    List<Image> findImagesBySopInstanceUids(List<String> sopInstanceUids);

    /**
     * GENERALIMAGE_SEQ 序列值预取（L2）：connect by level 单往返取 count 个
     * 序列值（替代逐行 selectKey 的 N 次往返）；@return 行数必须恰为 count，
     * 由调用方核对。
     */
    List<Integer> nextImageIds(int count);

    /**
     * 批量插入 GENERALIMAGE（L2）：commonImageId 须已由 nextImageIds 预填
     * （INSERT ALL 无 selectKey）；INSERT ALL 单语句（Oracle JDBC 不支持
     * 分号多语句、ExecutorType.BATCH 独立 SqlSession 会破坏 Spring 事务边界，
     * 故不用）；@return 总影响行数（应=images.size()，由调用方核对）。
     */
    int insertImages(List<Image> images);

    /** 插入 GENERALSTUDY（GENERALSTUDY_SEQ，selectKey 回填 commonStudyId）；@return 影响行数 */
    int insertStudy(Study study);

    /** 插入 GENERALSERIES（GENERALSERIES_SEQ，selectKey 回填 commonSeriesId）；@return 影响行数 */
    int insertSeries(Series series);

    /** 插入 GENERALIMAGE（GENERALIMAGE_SEQ，selectKey 回填 commonImageId）；@return 影响行数 */
    int insertImage(Image image);
}
