package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.RegistrationPlan;
import com.ykys.dicomparser.domain.policy.OracleWriteTransform;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.entity.Series;
import com.ykys.dicomparser.entity.Study;
import com.ykys.dicomparser.port.OracleRegistrationRepository;

import java.util.*;

/** 注册与复核共用的 SOP 实际 Image→Series→Study 链核验；返回在场子集，缺行由调用方裁决。 */
public final class ExistingOracleRegistrationProof {
    private final OracleRegistrationRepository repository;

    public ExistingOracleRegistrationProof(OracleRegistrationRepository repository) {
        this.repository = repository;
    }

    Map<String, Series> verify(RegistrationPlan plan, Map<String, List<Image>> imagesBySop) {
        List<String> sops = new ArrayList<>();
        for (Image image : plan.getImages()) sops.add(image.getSopInstanceUid());
        return verify(plan.getStudy(), plan.getTransform(), sops, imagesBySop);
    }

    public Map<String, Series> verify(Study expected, OracleWriteTransform transform,
                                      Collection<String> sops, Map<String, List<Image>> imagesBySop) {
        Map<String, Image> present = new LinkedHashMap<>();
        Set<String> seriesUids = new LinkedHashSet<>();
        for (String sop : sops) {
            if (blank(sop)) fail("计划影像 SOP 缺失");
            List<Image> rows = imagesBySop.getOrDefault(sop, Collections.emptyList());
            if (rows.isEmpty()) continue;
            if (rows.size() != 1) fail("既有 SOP 多行，不能证明同一影像登记");
            Image row = rows.get(0);
            if (row.getCommonImageId() == null || row.getCommonSeriesId() == null
                    || blank(row.getSeriesInstanceUid()) || blank(row.getDocumentPath())
                    || blank(row.getDocumentName()) || row.getStorageId() == null) {
                fail("既有影像登记结构或文件定位信息缺失");
            }
            present.put(sop, row);
            seriesUids.add(row.getSeriesInstanceUid());
        }
        if (present.isEmpty()) return Collections.emptyMap();
        Map<String, List<Series>> seriesByUid = new HashMap<>();
        for (Series row : repository.findSeriesByInstanceUids(new ArrayList<>(seriesUids))) {
            seriesByUid.computeIfAbsent(row.getSeriesInstanceUid(), key -> new ArrayList<>()).add(row);
        }
        Map<String, Series> owners = new LinkedHashMap<>();
        Set<String> studyUids = new LinkedHashSet<>();
        for (Map.Entry<String, Image> entry : present.entrySet()) {
            Image image = entry.getValue();
            Series owner = null;
            for (Series row : seriesByUid.getOrDefault(image.getSeriesInstanceUid(), Collections.emptyList())) {
                if (!Objects.equals(image.getCommonSeriesId(), row.getCommonSeriesId())) continue;
                if (owner != null) fail("既有影像关联的系列实体不唯一");
                owner = row;
            }
            if (owner == null || owner.getCommonStudyId() == null || blank(owner.getStudyInstanceUid())) {
                fail("既有影像关联的系列或检查标识缺失");
            }
            owners.put(entry.getKey(), owner);
            studyUids.add(owner.getStudyInstanceUid());
        }
        Map<String, List<Study>> studiesByUid = new HashMap<>();
        for (Study row : repository.findStudiesByInstanceUids(new ArrayList<>(studyUids))) {
            studiesByUid.computeIfAbsent(row.getStudyInstanceUid(), key -> new ArrayList<>()).add(row);
        }
        for (Series owner : owners.values()) {
            Study actual = null;
            for (Study row : studiesByUid.getOrDefault(owner.getStudyInstanceUid(), Collections.emptyList())) {
                if (!Objects.equals(owner.getCommonStudyId(), row.getCommonStudyId())) continue;
                if (actual != null) fail("既有系列关联的检查实体不唯一");
                actual = row;
            }
            if (actual == null) fail("既有系列关联的检查行缺失");
            if (!Objects.equals(emptyHospital(actual.getHospitalId()), emptyHospital(expected.getHospitalId()))) {
                fail("既有影像登记医院不符");
            }
            if (!blank(expected.getPatientId()) && !blank(actual.getPatientId())
                    && !expected.getPatientId().equals(actual.getPatientId())
                    && (transform == null
                        || !Objects.equals(transform.applyPatientId(expected.getPatientId()), actual.getPatientId()))) {
                fail("既有影像登记患者不符");
            }
        }
        return owners;
    }

    private static Integer emptyHospital(Integer value) { return value == null ? 0 : value; }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static void fail(String message) { throw new ContractViolationException(message); }
}
