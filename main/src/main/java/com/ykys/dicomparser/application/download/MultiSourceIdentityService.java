package com.ykys.dicomparser.application.download;

import com.ykys.dicomparser.application.registration.RegisteredFileLocator;
import com.ykys.dicomparser.application.support.FinalPathGuard;
import com.ykys.dicomparser.application.support.Image360RecordAssembler;
import com.ykys.dicomparser.common.IntegrityDigest;
import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.domain.model.*;
import com.ykys.dicomparser.domain.policy.StudyDirectoryPolicy;
import com.ykys.dicomparser.mapper.ImageIdentityMapper;
import com.ykys.dicomparser.port.Image360Repository;
import com.ykys.dicomparser.port.SyncArtifactRepository;
import com.ykys.dicomparser.port.SyncJobRepository;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Resolves physical FTP copies into immutable logical identities. Call under StudyPublicationGuard.
 * Reservations survive crashes, but only the image360 transaction marks a replica as completed.
 * No path/size-only reuse and no broad relaxation of Image360Record.identityEquals.
 */
@Service
public class MultiSourceIdentityService {
    private final ImageIdentityMapper catalog;
    private final Image360Repository images;
    private final SyncJobRepository jobs;
    private final RegisteredFileLocator locator;
    private final FinalPathGuard pathGuard;
    private final Image360RecordAssembler assembler;
    private final com.ykys.dicomparser.application.registration.PublishedImageResolver publishedImages;
    private final SyncArtifactRepository artifactRepository;

    public MultiSourceIdentityService(ImageIdentityMapper catalog, Image360Repository images,
                                       SyncJobRepository jobs, RegisteredFileLocator locator,
                                       FinalPathGuard pathGuard, Image360RecordAssembler assembler,
                                       com.ykys.dicomparser.application.registration.PublishedImageResolver publishedImages) {
        this(catalog, images, jobs, locator, pathGuard, assembler, publishedImages, null);
    }

    @Autowired
    public MultiSourceIdentityService(ImageIdentityMapper catalog, Image360Repository images,
                                       SyncJobRepository jobs, RegisteredFileLocator locator,
                                       FinalPathGuard pathGuard, Image360RecordAssembler assembler,
                                       com.ykys.dicomparser.application.registration.PublishedImageResolver publishedImages,
                                       SyncArtifactRepository artifactRepository) {
        this.catalog = catalog;
        this.images = images;
        this.jobs = jobs;
        this.locator = locator;
        this.pathGuard = pathGuard;
        this.assembler = assembler;
        this.publishedImages = publishedImages;
        this.artifactRepository = artifactRepository;
    }

    /**
     * 身份机器是否仍适用于该院：多源在配，或已建立过 sync_image_identity——
     * 退役最后一个附加来源后，已证血缘与发布保护继续生效（2026-10-08 外审
     * R3，判定与记忆见 {@link com.ykys.dicomparser.application.registration.PublishedImageResolver#appliesTo}）。
     */
    public boolean lineageActive(HospitalProfile profile) {
        return publishedImages.appliesTo(profile);
    }

    /**
     * Reuses verified replicas and completed image360 rows. Catalog/artifact replicas still
     * require an active identity lineage; the image360 file-level bridge also serves ordinary
     * non-rewriting hospitals. Rewriting hospitals stay on the transfer path to avoid
     * normalizing a formal file twice.
     */
    public Map<String, Path> reusableReplicas(SyncJob job, HospitalProfile profile, BatchSnapshot snapshot) {
        Map<String, Path> result = new HashMap<>();
        if (profile == null || profile.isRewriteDicomOutput()) return result;
        String prefix = discoveryPrefix(job, profile);
        if (lineageActive(profile)) {
            Map<String, RemoteFileSnapshot> files = new HashMap<>();
            for (RemoteFileSnapshot file : snapshot.getFiles().values())
                files.put(file.getKey().getRemoteRelativePath(), file);
            for (VerifiedFileReplica replica : catalog.findVerifiedReplicas(job.getId())) {
                String path = prefix + replica.getRemotePath();
                RemoteFileSnapshot source = files.get(path);
                if (source == null || source.isDirectory() || source.getModifiedTime() == null
                        || !Objects.equals(replica.getFileSize(), source.getSize())
                        || !Objects.equals(replica.getSourceMtime(), java.time.LocalDateTime.ofInstant(
                                source.getModifiedTime(), profile.getBusinessZone()))) continue;
                Path formal = Paths.get(replica.getFinalPath()).toAbsolutePath().normalize();
                if (!isAllowedExistingPath(profile, formal))
                    conflict("Replica file is outside the storage root");
                if (!Files.isRegularFile(formal)) continue;
                verifyHash(formal, replica.getSha256());
                result.put(path, formal);
            }
            if (artifactRepository != null) {
                addVerifiedArtifactReplicas(result, job, profile, snapshot, prefix);
            }
        }
        for (Map.Entry<String, Path> entry : verifiedImage360Replicas(job, profile, snapshot).entrySet()) {
            result.putIfAbsent(entry.getKey(), entry.getValue());
        }
        return result;
    }

    /**
     * Finds already published image360 files that can be staged locally without opening FTP.
     * This does not require an active multi-source identity lineage: ordinary hospitals also
     * accumulate durable image360 success rows from earlier runs. Rewriting hospitals stay on
     * the normal path because their current output may require normalization.
     */
    public Map<String, Path> verifiedImage360Replicas(SyncJob job, HospitalProfile profile,
                                                       BatchSnapshot snapshot) {
        Map<String, Path> result = new HashMap<>();
        if (job == null || profile == null || snapshot == null
                || profile.isRewriteDicomOutput() || profile.getDiscovery() == null) {
            return result;
        }
        addVerifiedImage360Replicas(result, profile, snapshot, discoveryPrefix(job, profile));
        return result;
    }

    private static String discoveryPrefix(SyncJob job, HospitalProfile profile) {
        return StudyDirectoryPolicy.prependDiscoveryRoot(
                profile.getDiscovery() == null ? null : profile.getDiscovery().getDiscoveryRoot(),
                job.getRemoteStudyRoot()) + "/";
    }

    /**
     * Reuse a complete legacy image360 success row before opening FTP. Multi-source hospitals
     * intentionally bypass StockAdoptionService, so without this bridge every historical file
     * would be downloaded again before prepare() could adopt its existing image360 row.
     * The source path, endpoint, transport/parse success, local regular file, and remote size
     * must all agree; ambiguous or incomplete evidence stays on the normal FTP path.
     */
    private void addVerifiedImage360Replicas(Map<String, Path> result,
                                             HospitalProfile profile, BatchSnapshot snapshot,
                                             String prefix) {
        Map<String, List<RemoteFileSnapshot>> filesByEndpoint = new LinkedHashMap<>();
        for (RemoteFileSnapshot file : snapshot.getFiles().values()) {
            if (file.isDirectory() || file.getKey() == null
                    || file.getKey().getFtpEndpointId() == null) continue;
            List<RemoteFileSnapshot> files = filesByEndpoint.get(file.getKey().getFtpEndpointId());
            if (files == null) {
                files = new ArrayList<>();
                filesByEndpoint.put(file.getKey().getFtpEndpointId(), files);
            }
            files.add(file);
        }
        String pathPrefix = "/" + prefix;
        for (Map.Entry<String, List<RemoteFileSnapshot>> endpoint : filesByEndpoint.entrySet()) {
            List<Image360Record> rows = images.findTransportedRecordsUnder(pathPrefix, endpoint.getKey());
            if (rows == null || rows.isEmpty()) continue;
            Map<String, List<Image360Record>> rowsBySource = new HashMap<>();
            for (Image360Record row : rows) {
                if (row == null || !row.isSuccessRow() || row.getSopInstanceUid() == null
                        || row.getSourceDocumentPath() == null) continue;
                String source = normalizeSourcePath(row.getSourceDocumentPath());
                List<Image360Record> bucket = rowsBySource.get(source);
                if (bucket == null) {
                    bucket = new ArrayList<>();
                    rowsBySource.put(source, bucket);
                }
                bucket.add(row);
            }
            for (RemoteFileSnapshot source : endpoint.getValue()) {
                String sourcePath = normalizeSourcePath("/" + source.getKey().getRemoteRelativePath());
                List<Image360Record> candidates = rowsBySource.get(sourcePath);
                if (candidates == null || candidates.isEmpty()) continue;
                LinkedHashSet<Path> paths = new LinkedHashSet<>();
                for (Image360Record row : candidates) {
                    if (!Objects.equals(row.getStorageId(), profile.getStorageId())) continue;
                    Path formal;
                    try {
                        formal = locator.locate(profile, row);
                    } catch (RuntimeException ignored) {
                        continue;
                    }
                    if (formal == null) continue;
                    formal = formal.toAbsolutePath().normalize();
                    if (!isAllowedExistingPath(profile, formal)
                            || !Files.isRegularFile(formal) || !Files.isReadable(formal)) continue;
                    try {
                        if (Files.size(formal) != source.getSize()) continue;
                    } catch (IOException ignored) {
                        continue;
                    }
                    paths.add(formal);
                }
                // More than one physical candidate is not a safe reuse decision. Let the normal
                // transfer/identity path resolve it instead of silently choosing a copy.
                if (paths.size() == 1) result.putIfAbsent(
                        source.getKey().getRemoteRelativePath(), paths.iterator().next());
            }
        }
    }

    private static String normalizeSourcePath(String path) {
        if (path == null) return null;
        String normalized = path.replace('\\', '/').trim();
        while (normalized.startsWith("/")) normalized = normalized.substring(1);
        return "/" + normalized;
    }

    /**
     * The deployed roots use a deliberate "-new" sibling while old image360 rows still point
     * at the pre-cutover sibling. Those rows are admissible only as verified existing files;
     * arbitrary paths outside both roots remain a hard data conflict.
     */
    private static boolean isAllowedExistingPath(HospitalProfile profile, Path path) {
        if (profile == null || profile.getFinalRoot() == null || path == null) return false;
        Path root = Paths.get(profile.getFinalRoot()).toAbsolutePath().normalize();
        if (path.startsWith(root)) return true;
        Path fileName = root.getFileName();
        if (fileName == null) return false;
        String name = fileName.toString();
        if (!name.endsWith("-new") || name.length() <= 4) return false;
        Path legacy = root.resolveSibling(name.substring(0, name.length() - 4))
                .toAbsolutePath().normalize();
        return path.startsWith(legacy);
    }

    /**
     * A published artifact already contains the same source fingerprint and SHA proof as an
     * identity replica. It can be reused even when the optional identity join is unavailable;
     * incomplete or parked rows are ignored and therefore remain on the normal FTP path.
     */
    private void addVerifiedArtifactReplicas(Map<String, Path> result, SyncJob job,
                                             HospitalProfile profile, BatchSnapshot snapshot,
                                             String prefix) {
        Map<Long, List<SyncArtifact>> grouped = artifactRepository.findByJobIds(
                Collections.singleton(job.getId()));
        List<SyncArtifact> artifacts = grouped == null ? null : grouped.get(job.getId());
        if (artifacts == null) return;
        Map<String, RemoteFileSnapshot> files = new HashMap<>();
        for (RemoteFileSnapshot file : snapshot.getFiles().values()) {
            files.put(file.getKey().getRemoteRelativePath(), file);
        }
        for (SyncArtifact artifact : artifacts) {
            if (artifact.getImageIdentityId() == null
                    || artifact.getSha256() == null || artifact.getSha256().trim().isEmpty()
                    || artifact.getFinalPath() == null || artifact.getFileSize() == null
                    || artifact.getSourceMtime() == null
                    || artifact.getState() == null
                    || !("PUBLISHED".equals(artifact.getState())
                        || "REUSED".equals(artifact.getState()))) continue;
            String path = prefix + artifact.getRemotePath();
            RemoteFileSnapshot source = files.get(path);
            if (source == null || source.isDirectory() || source.getModifiedTime() == null
                    || source.getSize() != artifact.getFileSize()
                    || !artifact.getSourceMtime().equals(java.time.LocalDateTime.ofInstant(
                            source.getModifiedTime(), profile.getBusinessZone()))) continue;
            Path formal = Paths.get(artifact.getFinalPath()).toAbsolutePath().normalize();
            if (!isAllowedExistingPath(profile, formal) || !Files.isRegularFile(formal)) continue;
            verifyHash(formal, artifact.getSha256());
            result.putIfAbsent(path, formal);
        }
    }

    public List<StagedFileResult> prepare(SyncJob job, HospitalProfile profile,
                                         List<StagedFileResult> files) {
        String study = job.getStudyInstanceUid();
        String patient = null;
        for (StagedFileResult file : files) {
            if (file.getDicom() != null) {
                String incoming = file.getDicom().getStudyInstanceUid();
                if (study != null && !study.equals(incoming)) conflict("Study UID differs");
                study = incoming;
            }
            if (file.getStudyTags() != null) {
                String incoming = file.getStudyTags().getPatientId();
                checkPatient(patient, incoming);
                if (incoming != null && !incoming.isEmpty()) patient = incoming;
            }
        }
        // Unattributed attachments cannot establish a cross-source identity.
        if (study == null || study.isEmpty()) return files;
        Long ownerId = bindOwner(job, study, patient);
        List<StagedFileResult> result = new ArrayList<>();
        Map<String, List<ImageIdentity>> seriesCache = new HashMap<>();
        Set<String> checkedSeries = new HashSet<>();
        for (StagedFileResult file : files) {
            if (file.getFailure() != null) throw new IllegalArgumentException("Only publishable files may be resolved");
            String series = file.getDicom() != null ? file.getDicom().getSeriesInstanceUid()
                    : file.getAttributedSeries().getSeriesInstanceUid();
            String sop = file.getDicom() == null ? null : file.getDicom().getSopInstanceUid();
            if (file.getDicom() != null && (sop == null || sop.isEmpty())) conflict("Missing SOP UID");
            String key = imageKey(study, series, sop, relativePath(job, profile, file));
            List<ImageIdentity> seriesRows = seriesCache.computeIfAbsent(series,
                    uid -> new ArrayList<>(catalog.findSeries(job.getHospitalCode(), uid)));
            if (checkedSeries.add(series)) for (ImageIdentity row : seriesRows) {
                if (!study.equals(row.getStudyUid())) conflict("Series belongs to another Study");
                checkPatient(patient, row.getPatientId());
            }
            ImageIdentity identity = catalog.find(job.getHospitalCode(), key);
            if (identity == null) {
                identity = reserve(job, profile, file, study, series, sop, patient, ownerId, key, seriesRows);
                seriesRows.add(identity);
            }
            validate(identity, study, series, sop, patient, file);
            Path finalPath = Paths.get(identity.getFinalPath()).toAbsolutePath().normalize();
            if (!isAllowedExistingPath(profile, finalPath))
                conflict("Canonical file is outside the configured storage root");
            // A published identity is reusable only while its formal file is intact.
            if (identity.isPublished() && Files.exists(finalPath)) verifyHash(finalPath, identity.getSha256());
            result.add(resolvedFile(file, identity, finalPath));
        }
        return result;
    }

    /** Recheck manual holds at the registration boundary after the download claim was released. */
    public boolean isStudyHeld(SyncJob job) {
        SyncJob owner = catalog.findStudyOwner(job.getHospitalCode(), job.getStudyInstanceUid());
        if (owner == null) throw new IllegalStateException("Canonical Study owner is missing");
        return owner.stateEnum() == SyncJobState.CANCELLED || owner.stateEnum() == SyncJobState.QUARANTINED;
    }

    private Long bindOwner(SyncJob job, String study, String patient) {
        if (job.getStudyInstanceUid() != null && !study.equals(job.getStudyInstanceUid()))
            conflict("Directory changed Study ownership");
        SyncJob owner = catalog.findStudyOwner(job.getHospitalCode(), study);
        if (owner == null) {
            StudyUidBindResult bound = jobs.bindStudyUid(job.getId(), study);
            if (bound != StudyUidBindResult.BOUND && bound != StudyUidBindResult.ALREADY_PRESENT)
                conflict("Cannot establish canonical Study owner");
            job.setStudyInstanceUid(study);
            return job.getId();
        }
        if (owner.stateEnum() == SyncJobState.CANCELLED || owner.stateEnum() == SyncJobState.QUARANTINED)
            conflict("Canonical Study is held for manual review");
        checkPatient(owner.getPatientId(), patient);
        if (!owner.getId().equals(job.getId())) {
            // The canonical row retains the unique Study UID; source rows carry the linked UID.
            if (catalog.linkStudy(job.getId(), job.getClaimToken(), owner.getId(), study) != 1) {
                SyncJob current = jobs.findById(job.getId()).orElse(null);
                if (current == null || !Objects.equals(current.getClaimToken(), job.getClaimToken())
                        || !Objects.equals(current.getCanonicalJobId(), owner.getId())
                        || !study.equals(current.getStudyInstanceUid()))
                    throw new ClaimLostException(StateTransitionResult.CLAIM_LOST, "Source Study link lost claim");
            }
            job.setCanonicalJobId(owner.getId());
        }
        job.setStudyInstanceUid(study);
        return owner.getId();
    }

    private ImageIdentity reserve(SyncJob job, HospitalProfile profile, StagedFileResult file,
            String study, String series, String sop, String patient, Long owner, String key,
            List<ImageIdentity> seriesRows) {
        ImageIdentity identity = new ImageIdentity();
        identity.setHospitalCode(job.getHospitalCode());
        identity.setImageKey(key);
        identity.setStudyUid(study);
        identity.setSeriesUid(series);
        identity.setSopUid(sop);
        identity.setPatientId(patient);
        identity.setCanonicalJobId(owner);
        identity.setSha256(file.getStagedSha256());
        identity.setFileSize(file.getStagedSize());
        identity.setFinalPath(file.getIntendedFinalPath().toAbsolutePath().normalize().toString());
        String recordSeries = file.getAttributedSeries().getSeriesInstanceUid();
        Set<String> registeredSeries = new HashSet<>();
        for (ImageIdentity known : seriesRows) {
            if (known.getSopUid() != null) registeredSeries.add(known.getRecordSeriesUid());
        }
        if (registeredSeries.size() > 1) conflict("Raw Series has ambiguous registered ownership");
        if (!registeredSeries.isEmpty()) recordSeries = registeredSeries.iterator().next();
        if (file.getCategory() == FileCategory.IMAGE_ATTACHMENT) {
            com.ykys.dicomparser.domain.policy.OracleWriteTransform transform =
                    com.ykys.dicomparser.domain.policy.OracleWriteTransform.from(profile);
            recordSeries = transform == null ? series : transform.applySeriesUid(series);
        }
        identity.setRecordSeriesUid(recordSeries);
        identity.setSourceDocumentPath("/" + file.getSource().getKey().getRemoteRelativePath());
        identity.setFtpCode(profile.getDiscovery().getFtpCode());
        identity.setStorageId(profile.getStorageId());
        boolean adopted = false;
        if (sop != null) {
            List<Image360Record> existing = images.findByDomainAndSop(profile.getDomainId(), sop);
            List<Image360Record> successes = new ArrayList<>();
            for (Image360Record row : existing) if (row.isSuccessRow()) successes.add(row);
            if (successes.size() > 1) conflict("Multiple existing records claim the SOP UID");
            if (!successes.isEmpty()) {
                Image360Record row = successes.get(0);
                Path formal = locator.locate(profile, row);
                verifyHeader(formal, study, series, sop, patient);
                verifyHash(formal, file.getStagedSha256());
                if (!registeredSeries.isEmpty() && !registeredSeries.contains(row.getSeriesInstanceUid()))
                    conflict("Raw Series has inconsistent registered ownership");
                identity.setFinalPath(formal.toAbsolutePath().normalize().toString());
                identity.setRecordSeriesUid(row.getSeriesInstanceUid());
                identity.setSourceDocumentPath(row.getSourceDocumentPath());
                identity.setFtpCode(row.getFtpCode());
                identity.setStorageId(row.getStorageId());
                adopted = true;
            }
        }
        Path original = Paths.get(identity.getFinalPath());
        if (!isAllowedExistingPath(profile, original))
            conflict("Canonical file is outside the configured storage root");
        String name = original.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String extension = dot >= 0 && name.length() - dot <= 16 ? name.substring(dot) : "";
        // Only collisions change the established layout. A full logical key makes retries stable
        // and keeps filenames bounded even when the source filename is near the filesystem limit.
        Path alternative = original.resolveSibling(key + extension);
        for (Path candidate : adopted ? Collections.singletonList(original) : Arrays.asList(original, alternative)) {
            try (FinalPathGuard.Lease ignored = pathGuard.acquireAll(Collections.singletonList(candidate),
                    java.time.Duration.ofSeconds(10))) {
                if (!catalog.findFinalPath(candidate.toString()).isEmpty()) {
                    if (adopted) conflict("Existing formal path belongs to another logical file");
                    continue;
                }
                if (!adopted) {
                    Image360Record expected = assembler.toSuccessRecord(resolvedFile(file, identity, candidate), profile);
                    List<Image360Record> claims = images.findByDomainPathAndName(profile.getDomainId(),
                            expected.getDocumentPath(), expected.getDocumentName());
                    if (claims.size() > 1) continue;
                    boolean attachment = file.getCategory() == FileCategory.IMAGE_ATTACHMENT;
                    if (!claims.isEmpty()) {
                        Image360Record row = claims.get(0);
                        boolean compatible = attachment
                                ? row.absorbableAttachmentRow(expected) || row.keepableAttachmentRow(expected)
                                : row.identityEquals(expected) || row.repairableFromFailureRow(expected)
                                    || row.absorbableLegacyFailureRow(expected);
                        if (!compatible) continue;
                    }
                    // Keep the existing retry/repair path when its bytes are already identical.
                    // A different logical file or different bytes need a separate destination.
                    if (Files.exists(candidate) && !sameContent(candidate, file.getStagedSha256())) continue;
                    if (attachment && !claims.isEmpty() && claims.get(0).isSuccessRow())
                        identity.setRecordSeriesUid(claims.get(0).getSeriesInstanceUid());
                }
                identity.setFinalPath(candidate.toString());
                try {
                    catalog.reserve(identity);
                    return identity;
                } catch (DataIntegrityViolationException race) {
                    ImageIdentity winner = catalog.find(job.getHospitalCode(), key);
                    if (winner == null) throw race;
                    return winner;
                }
            }
        }
        throw new DataConflictException("No unclaimed formal path for logical file");
    }

    private static StagedFileResult resolvedFile(StagedFileResult file, ImageIdentity identity, Path path) {
        return new StagedFileResult(identity, file.getSource(), file.getCategory(),
                file.isTransferSucceeded(), file.isParseSucceeded(), file.getReadyPath(), path,
                file.getStagedSize(), file.getStagedSha256(), file.getDicom(), file.getStudyTags(), null,
                file.getAttributedSeries());
    }

    private static boolean sameContent(Path path, String expectedHash) {
        try {
            return Files.isRegularFile(path) && expectedHash.equals(IntegrityDigest.sha256(path));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot inspect candidate formal file", e);
        }
    }

    private static void validate(ImageIdentity identity, String study, String series, String sop,
                                  String patient, StagedFileResult file) {
        if (!Objects.equals(study, identity.getStudyUid()) || !Objects.equals(series, identity.getSeriesUid())
                || !Objects.equals(sop, identity.getSopUid())) conflict("Logical file ownership differs");
        checkPatient(identity.getPatientId(), patient);
        if (!Objects.equals(file.getStagedSha256(), identity.getSha256())
                || !Objects.equals(file.getStagedSize(), identity.getFileSize()))
            conflict("Same logical file has different content");
    }

    /** Called inside Image360PublishService's transaction, before the fenced job CAS. */
    public void completeReplicas(SyncJob job, HospitalProfile profile, List<StagedFileResult> files) {
        for (StagedFileResult file : files) {
            ImageIdentity identity = file.getImageIdentity();
            if (identity == null) continue;
            catalog.markPublished(identity.getId());
            String physical = "/" + file.getSource().getKey().getRemoteRelativePath();
            boolean reused = !physical.equals(identity.getSourceDocumentPath())
                    || !profile.getDiscovery().getFtpCode().equals(identity.getFtpCode());
            String relative = relativePath(job, profile, file);
            boolean bytesRecorded = !reused
                    || catalog.recordReuseBytes(job.getId(), relative, job.getHospitalCode()) > 0;
            catalog.markReplica(job.getId(), relative, identity, reused,
                    file.getSource().getSize(), file.getSource().getModifiedTime() == null ? null
                            : java.time.LocalDateTime.ofInstant(file.getSource().getModifiedTime(), profile.getBusinessZone()));
            // Rare insert path: no prior discovery artifact. Same transaction, so readers never
            // see REUSED without its accounting fact. Existing facts remain immutable.
            if (!bytesRecorded) catalog.recordReuseBytes(job.getId(), relative, job.getHospitalCode());
        }
    }

    /** Extra rows in a shared Series need actual file evidence, never just a matching path prefix. */
    public boolean belongsToStudy(SyncJob job, HospitalProfile profile, Image360Record row) {
        if (!row.isSuccessRow() || job.getStudyInstanceUid() == null) return false;
        Path path = locator.locate(profile, row);
        if (path == null) return false;
        for (ImageIdentity identity : catalog.findStudyFile(job.getHospitalCode(), job.getStudyInstanceUid(),
                path.toAbsolutePath().normalize().toString())) {
            if (Objects.equals(identity.getSopUid(), row.getSopInstanceUid())
                    && Objects.equals(identity.getRecordSeriesUid(), row.getSeriesInstanceUid())
                    && Objects.equals(identity.getSourceDocumentPath(), row.getSourceDocumentPath())
                    && Objects.equals(identity.getFtpCode(), row.getFtpCode())
                    && Objects.equals(identity.getStorageId(), row.getStorageId())) {
                verifyHash(path, identity.getSha256());
                return true;
            }
        }
        if (row.getSopInstanceUid() == null) return false;
        try {
            Attributes header = readHeader(path);
            String rawSeries = header.getString(Tag.SeriesInstanceUID);
            com.ykys.dicomparser.domain.policy.OracleWriteTransform transform =
                    com.ykys.dicomparser.domain.policy.OracleWriteTransform.from(profile);
            boolean seriesMatches = Objects.equals(row.getSeriesInstanceUid(), rawSeries)
                    || (transform != null && Objects.equals(row.getSeriesInstanceUid(), transform.applySeriesUid(rawSeries)));
            return seriesMatches && job.getStudyInstanceUid().equals(header.getString(Tag.StudyInstanceUID))
                    && row.getSopInstanceUid().equals(header.getString(Tag.SOPInstanceUID))
                    && compatiblePatient(job.getPatientId(), header.getString(Tag.PatientID));
        } catch (IOException e) {
            return false;
        }
    }

    public static String imageKey(String study, String series, String sop, String relativePath) {
        String identity = sop != null ? "D:" + sop : "A:" + study + "\n" + series + "\n" + relativePath;
        return IntegrityDigest.sha256(identity.getBytes(StandardCharsets.UTF_8));
    }

    private static String relativePath(SyncJob job, HospitalProfile profile, StagedFileResult file) {
        String prefix = StudyDirectoryPolicy.prependDiscoveryRoot(profile.getDiscovery().getDiscoveryRoot(),
                job.getRemoteStudyRoot()) + "/";
        String path = file.getSource().getKey().getRemoteRelativePath();
        if (!path.startsWith(prefix)) conflict("Replica is outside its source directory");
        return path.substring(prefix.length());
    }

    private static void verifyHash(Path path, String expected) {
        try {
            if (path == null || !Files.isRegularFile(path) || !expected.equals(IntegrityDigest.sha256(path)))
                conflict("Formal file is missing or its content differs");
        } catch (IOException e) {
            throw new DataConflictException("Cannot verify formal file content");
        }
    }

    private static Attributes readHeader(Path path) throws IOException {
        if (path == null) throw new IOException("No formal file");
        try (DicomInputStream input = new DicomInputStream(path.toFile())) {
            return input.readDataset(-1, Tag.PixelData);
        }
    }

    private static void verifyHeader(Path path, String study, String series, String sop, String patient) {
        try {
            Attributes header = readHeader(path);
            if (!study.equals(header.getString(Tag.StudyInstanceUID))
                    || !series.equals(header.getString(Tag.SeriesInstanceUID))
                    || !sop.equals(header.getString(Tag.SOPInstanceUID))) conflict("Existing DICOM ownership differs");
            checkPatient(patient, header.getString(Tag.PatientID));
        } catch (IOException e) {
            throw new DataConflictException("Cannot read existing DICOM ownership");
        }
    }

    private static boolean compatiblePatient(String a, String b) {
        return a == null || a.isEmpty() || b == null || b.isEmpty() || a.equals(b);
    }

    private static void checkPatient(String a, String b) {
        if (!compatiblePatient(a, b)) conflict("Patient ownership differs");
    }

    private static void conflict(String reason) { throw new DataConflictException("Multi-source conflict: " + reason); }
}
