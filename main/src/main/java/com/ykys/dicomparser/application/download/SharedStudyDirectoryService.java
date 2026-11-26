package com.ykys.dicomparser.application.download;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.mapper.ImageIdentityMapper;
import com.ykys.dicomparser.port.SyncEventRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Objects;
import java.util.List;

/** Link physical directories sharing one Study, without merging their files or Series ledgers. */
@Service
@DS("360")
public class SharedStudyDirectoryService {
    private final ImageIdentityMapper identities;
    private final SyncEventRepository events;

    public SharedStudyDirectoryService(ImageIdentityMapper identities, SyncEventRepository events) {
        this.identities = identities;
        this.events = events;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean tryLink(SyncJob job, HospitalProfile profile, String studyUid,
                           List<ParsedStudyMetadata> metadata) {
        if (!profile.isAllowSharedStudyDirectories() || profile.isMultiSource()
                || metadata == null || metadata.isEmpty()
                || blank(studyUid) || blank(job.getClaimToken())) return false;
        for (ParsedStudyMetadata header : metadata) {
            if (header == null || blank(header.getPatientId())) return false;
        }
        SyncJob owner = identities.findStudyOwner(job.getHospitalCode(), studyUid);
        if (owner == null) throw new IllegalStateException("共享 Study 主目录暂不可见，稍后重试");
        if (owner.getId().equals(job.getId())
                || !Objects.equals(owner.getHospitalCode(), job.getHospitalCode())
                || !Objects.equals(owner.getSourceId(), job.getSourceId())
                || !studyUid.equals(owner.getStudyInstanceUid())
                || owner.stateEnum() == SyncJobState.QUARANTINED
                || owner.stateEnum() == SyncJobState.CANCELLED) return false;
        if (blank(owner.getPatientId())) {
            // Another directory may have bound the UID just before publishing its metadata.
            if (owner.stateEnum() != SyncJobState.REGISTERED)
                throw new IllegalStateException("共享 Study 主目录元数据尚未就绪，稍后重试");
            return false;
        }
        // 所有候选文件/接管 Series 的证据都需匹配，不能选择首个/最后一个头代表整批。
        for (ParsedStudyMetadata header : metadata) {
            if (!owner.getPatientId().trim().equals(header.getPatientId().trim())) return false;
            if (owner.getStudyDate() != null && header.getStudyDate() != null
                    && Math.abs(owner.getStudyDate().getTime() - header.getStudyDate().getTime())
                    > 24L * 60 * 60 * 1000) return false;
        }
        if (identities.linkStudy(job.getId(), job.getClaimToken(), owner.getId(), studyUid) != 1)
            throw new ClaimLostException(StateTransitionResult.CLAIM_LOST, "共享 Study 关联令牌失守");
        events.record(job.getId(), job.getHospitalCode(), SyncEventTypes.STUDY_DIRECTORY_LINKED,
                "canonicalJob=" + owner.getId());
        job.setCanonicalJobId(owner.getId());
        job.setStudyInstanceUid(studyUid);
        return true;
    }

    /**
     * 共享 Study 姊妹目录归因（发布链 verifyNoExtraSuccessRows 与接管链跨目录
     * 成功行门禁同源口径）：与该 Study 建立关联的全部目录（已绑主目录＋已
     * link 的兄弟目录，含当前检查自身）的检查根前缀（端点根口径，与
     * historyPrefix 同构造）。成功行落在任一关联目录之下＝同 Study 自己的
     * 历史行，不算跨目录污染。归因是放行不是合并——各目录文件与 Series
     * 台账照旧不并（类注释契约）；关联关系只在 tryLink 全批证据门禁下建立，
     * 存在即合法。studyUid 空／无任何关联目录时返回空表（行为＝无关联）。
     */
    public List<String> sharedStudyPrefixes(String hospitalCode, String sourceId,
                                            String studyUid, HospitalProfile profile) {
        List<String> prefixes = new ArrayList<String>();
        if (blank(studyUid)) {
            return prefixes;
        }
        // 主源目录 source_id 有 ""/NULL 两形态（模型缺省空串，库内行可 NULL），
        // 归一后比对；异源目录（archive 等非空 source_id）仍剔除不参与归因
        String wantedSource = blank(sourceId) ? null : sourceId;
        String discoveryRoot = profile.getDiscovery() == null
                ? null : profile.getDiscovery().getDiscoveryRoot();
        for (SyncJob dir : identities.findStudyDirectories(hospitalCode, studyUid)) {
            if (!Objects.equals(blank(dir.getSourceId()) ? null : dir.getSourceId(),
                    wantedSource)
                    || blank(dir.getRemoteStudyRoot())) {
                continue;
            }
            prefixes.add("/" + StudyDirectoryPolicy.prependDiscoveryRoot(
                    discoveryRoot, dir.getRemoteStudyRoot()) + "/");
        }
        return prefixes;
    }

    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
}
