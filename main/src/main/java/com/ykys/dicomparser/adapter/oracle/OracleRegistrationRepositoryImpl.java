package com.ykys.dicomparser.adapter.oracle;

import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;
import com.ykys.dicomparser.mapper.ImageMapper;
import com.ykys.dicomparser.mapper.OracleRegistrationMapper;
import com.ykys.dicomparser.mapper.SeriesMapper;
import com.ykys.dicomparser.mapper.StudyMapper;
import com.ykys.dicomparser.port.OracleRegistrationRepository;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Oracle 注册仓储实现（代码设计 7.4 / 8.5）：查询走 PR-7 新增的
 * OracleRegistrationMapper（List + 无 STATUS 过滤）；单行 INSERT 复用既有
 * StudyMapper/SeriesMapper/ImageMapper.save()——同序列、同列集、同默认值，
 * 不复制第二份插入 SQL。save() 返回 Boolean（旧接口形状）：
 * null/false 按 0 行处理，由事务统一核对。
 * 2026-09-23 注册提速批 L2 增批量面：IN 批查分批 500（Oracle IN 上限 1000
 * 留一倍余量）、INSERT ALL 分批 100（单语句体积有界）——分批只减单语句规模，
 * 事务内多次往返的原子性由调用方事务统一兜底（任一批异常整体回滚）。
 */
@Component
public class OracleRegistrationRepositoryImpl implements OracleRegistrationRepository {

    /** IN 列表单语句上限（Oracle 硬限 1000，防御取半） */
    private static final int IN_BATCH_SIZE = 500;

    /** INSERT ALL 单语句行数上限（语句体积有界；整体原子性由事务兜底） */
    private static final int INSERT_ALL_BATCH_SIZE = 100;

    private final OracleRegistrationMapper registrationMapper;
    private final StudyMapper studyMapper;
    private final SeriesMapper seriesMapper;
    private final ImageMapper imageMapper;

    public OracleRegistrationRepositoryImpl(OracleRegistrationMapper registrationMapper,
                                            StudyMapper studyMapper,
                                            SeriesMapper seriesMapper,
                                            ImageMapper imageMapper) {
        this.registrationMapper = registrationMapper;
        this.studyMapper = studyMapper;
        this.seriesMapper = seriesMapper;
        this.imageMapper = imageMapper;
    }

    @Override
    public List<Study> findStudiesByInstanceUid(String studyInstanceUid) {
        return registrationMapper.selectStudiesByInstanceUid(studyInstanceUid);
    }

    @Override
    public List<Study> findStudiesByInstanceUids(List<String> studyInstanceUids) {
        if (studyInstanceUids == null || studyInstanceUids.isEmpty()) {
            return Collections.emptyList();
        }
        List<Study> result = new ArrayList<Study>(studyInstanceUids.size());
        for (int i = 0; i < studyInstanceUids.size(); i += IN_BATCH_SIZE) {
            result.addAll(registrationMapper.selectStudiesByInstanceUids(
                    studyInstanceUids.subList(i, Math.min(i + IN_BATCH_SIZE, studyInstanceUids.size()))));
        }
        return result;
    }

    @Override
    public List<Series> findSeriesByInstanceUid(String seriesInstanceUid) {
        return registrationMapper.selectSeriesByInstanceUid(seriesInstanceUid);
    }

    @Override
    public List<Image> findImagesBySopInstanceUid(String sopInstanceUid) {
        return registrationMapper.selectImagesBySopInstanceUid(sopInstanceUid);
    }

    @Override
    public List<Image> findImagesBySeriesInstanceUid(String seriesInstanceUid) {
        return registrationMapper.selectImagesBySeriesInstanceUid(seriesInstanceUid);
    }

    @Override
    public List<Series> findSeriesByInstanceUids(List<String> seriesInstanceUids) {
        if (seriesInstanceUids == null || seriesInstanceUids.isEmpty()) {
            return Collections.emptyList();
        }
        List<Series> result = new ArrayList<Series>(seriesInstanceUids.size());
        for (int i = 0; i < seriesInstanceUids.size(); i += IN_BATCH_SIZE) {
            result.addAll(registrationMapper.selectSeriesByInstanceUids(
                    seriesInstanceUids.subList(i, Math.min(i + IN_BATCH_SIZE, seriesInstanceUids.size()))));
        }
        return result;
    }

    @Override
    public List<Image> findImagesBySopInstanceUids(List<String> sopInstanceUids) {
        if (sopInstanceUids == null || sopInstanceUids.isEmpty()) {
            return Collections.emptyList();
        }
        List<Image> result = new ArrayList<Image>(sopInstanceUids.size());
        for (int i = 0; i < sopInstanceUids.size(); i += IN_BATCH_SIZE) {
            result.addAll(registrationMapper.selectImagesBySopInstanceUids(
                    sopInstanceUids.subList(i, Math.min(i + IN_BATCH_SIZE, sopInstanceUids.size()))));
        }
        return result;
    }

    @Override
    public List<Integer> nextImageIds(int count) {
        if (count <= 0) {
            return Collections.emptyList();
        }
        return registrationMapper.selectNextImageIds(count);
    }

    @Override
    public int insertImages(List<Image> images) {
        if (images == null || images.isEmpty()) {
            return 0;
        }
        int affected = 0;
        for (int i = 0; i < images.size(); i += INSERT_ALL_BATCH_SIZE) {
            affected += registrationMapper.insertImages(
                    images.subList(i, Math.min(i + INSERT_ALL_BATCH_SIZE, images.size())));
        }
        return affected;
    }

    @Override
    public int insertStudy(Study study) {
        Boolean saved = studyMapper.save(study);
        return saved == null || !saved ? 0 : 1;
    }

    @Override
    public int insertSeries(Series series) {
        Boolean saved = seriesMapper.save(series);
        return saved == null || !saved ? 0 : 1;
    }

    @Override
    public int insertImage(Image image) {
        Boolean saved = imageMapper.save(image);
        return saved == null || !saved ? 0 : 1;
    }
}
