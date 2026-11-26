package com.ykys.dicomparser.mapper;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 注册链路 Oracle 查询（代码设计 7.4 / 8.5，PR-7 新增）：
 * 三个查询都返回 List 显式表达多条——绝不让 MyBatis 在多条时以偶然结果继续；
 * 一律不过滤 STATUS（旧包 STATUS=1 查重口径不复刻——STATUS!=1 的行也是已注册事实）。
 * 单行 INSERT 不在本接口：复用既有 StudyMapper/SeriesMapper/ImageMapper 的
 * save()（同序列、同列集、同默认值）。2026-09-23 注册提速批 L2 增批量面四条：
 * Series/SOP 批查（IN）+ GENERALIMAGE_SEQ 预取 + INSERT ALL 批量插入——
 * 批量插入列集与 ImageMapper.save() 29 列逐字一致（单一来源约束由契约测试钉住）。
 */
@DS("master")
@Mapper
public interface OracleRegistrationMapper {

    List<Study> selectStudiesByInstanceUid(@Param("studyInstanceUid") String studyInstanceUid);

    /** 批量按 Study UID 反查（写侧转化批双键空间一次往返；IN 分批由仓储实现负责） */
    List<Study> selectStudiesByInstanceUids(@Param("list") List<String> list);

    List<Series> selectSeriesByInstanceUid(
            @Param("seriesInstanceUid") String seriesInstanceUid);

    /** 按 SOP 查既有影像（不做 STATUS 过滤；作用域/归属一致性由事务内核对） */
    List<Image> selectImagesBySopInstanceUid(@Param("sopInstanceUid") String sopInstanceUid);

    /** 按 Series UID 查既有影像（PR-8 可见性验证，12 章；同口径无 STATUS 过滤） */
    List<Image> selectImagesBySeriesInstanceUid(@Param("seriesInstanceUid") String seriesInstanceUid);

    /** 批量按 Series UID 反查（L2，IN 分批由仓储实现负责；同口径无 STATUS 过滤） */
    List<Series> selectSeriesByInstanceUids(@Param("list") List<String> list);

    /** 批量按 SOP 反查（L2，IN 分批由仓储实现负责；同口径无 STATUS 过滤） */
    List<Image> selectImagesBySopInstanceUids(@Param("list") List<String> list);

    /** GENERALIMAGE_SEQ 序列值预取（L2）：connect by level 生成 count 行 */
    List<Integer> selectNextImageIds(@Param("count") int count);

    /**
     * 批量插入 GENERALIMAGE（L2，INSERT ALL 单语句；commonImageId 已预填）；
     * 分批（每批 ≤100）由仓储实现负责；@return 总影响行数
     */
    int insertImages(@Param("list") List<Image> list);
}
