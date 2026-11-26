package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.mapper.ImageIdentityMapper;
import com.ykys.dicomparser.port.Image360Repository;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/** Resolves raw Series lineage through the identities proved during multi-source publication.
 * Registration and availability checks use the same mapping. A legacy record may have a different
 * Series key, source FTP/path or a numeric file_type; none of those replaces the parsed raw UID.
 */
@Component
public class PublishedImageResolver {
    private final ImageIdentityMapper catalog;
    private final Image360Repository images;
    private final RegisteredFileLocator locator;
    /** 已建立身份的院集合（存在性探针每院至多一次） */
    private final Map<String, Boolean> established = new HashMap<>();

    public PublishedImageResolver(ImageIdentityMapper catalog, Image360Repository images,
                                  RegisteredFileLocator locator) {
        this.catalog = catalog;
        this.images = images;
        this.locator = locator;
    }

    /**
     * 已建立的逻辑身份是否继续参与该院的身份解析：当前配置了附加来源，或
     * sync_image_identity 已有该院行。退役最后一个附加来源不撤销已证血缘
     * （2026-10-08 外审 R3）——身份行只在多源启用期新增、从不删除，且新增期
     * 恒被 isMultiSource 覆盖，故按院记忆不会过期；重配来源必伴随重启。
     */
    public boolean appliesTo(HospitalProfile profile) {
        if (profile.isMultiSource()) return true;
        synchronized (established) {
            Boolean known = established.get(profile.getHospitalCode());
            if (known == null) {
                known = catalog.existsForHospital(profile.getHospitalCode()) > 0;
                established.put(profile.getHospitalCode(), known);
            }
            return known;
        }
    }

    /** null means this Series predates the identity catalog: use the existing registration rules. */
    public List<Image360Record> resolve(SyncJob job, HospitalProfile profile, String rawSeries) {
        List<ImageIdentity> identities = catalog.findSeries(job.getHospitalCode(), rawSeries);
        if (identities.isEmpty()) return null;
        List<Image360Record> result = new ArrayList<>();
        Map<String, Map<String, List<Image360Record>>> buckets = new HashMap<>();
        for (ImageIdentity identity : identities) {
            if (!identity.isPublished() || identity.getSopUid() == null
                    || !Objects.equals(identity.getStudyUid(), job.getStudyInstanceUid())) continue;
            Map<String, List<Image360Record>> bySop = buckets.computeIfAbsent(identity.getRecordSeriesUid(), uid -> {
                Map<String, List<Image360Record>> index = new HashMap<>();
                for (Image360Record row : images.findByDomainAndSeries(profile.getDomainId(), uid))
                    index.computeIfAbsent(row.getSopInstanceUid(), ignored -> new ArrayList<>()).add(row);
                return index;
            });
            List<Image360Record> matches = bySop.getOrDefault(identity.getSopUid(), Collections.emptyList());
            if (matches.size() != 1 || !matches.get(0).isSuccessRow())
                throw new ContractViolationException("Published DICOM identity has no unique successful record");
            Image360Record row = matches.get(0);
            Path formal = locator.locate(profile, row);
            Path pinned = Paths.get(identity.getFinalPath()).toAbsolutePath().normalize();
            if (!Objects.equals(identity.getRecordSeriesUid(), row.getSeriesInstanceUid())
                    || !Objects.equals(identity.getSourceDocumentPath(), row.getSourceDocumentPath())
                    || !Objects.equals(identity.getFtpCode(), row.getFtpCode())
                    || !Objects.equals(identity.getStorageId(), row.getStorageId())
                    || formal == null || !pinned.equals(formal.toAbsolutePath().normalize())
                    || !pinned.startsWith(Paths.get(profile.getFinalRoot()).toAbsolutePath().normalize()))
                throw new ContractViolationException("Published DICOM record no longer matches its proven identity");
            result.add(row);
        }
        return result;
    }
}
