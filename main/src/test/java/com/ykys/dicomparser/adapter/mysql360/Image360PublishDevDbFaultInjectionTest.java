package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.application.Image360PublishService;
import com.ykys.dicomparser.application.support.Image360RecordAssembler;
import com.ykys.dicomparser.common.DataConflictException;
import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.ClaimLostException;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.FilePublicationPlan;
import com.ykys.dicomparser.domain.model.FilePublicationResult;
import com.ykys.dicomparser.domain.model.FinalFileDecision;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ParsedDicomMetadata;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.model.PublishedFile;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;
import com.ykys.dicomparser.domain.model.StagedFileResult;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.SyncJob;
import com.ykys.dicomparser.domain.policy.LedgerTransitionPolicy;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.hospital.HospitalAdapterRegistry;
import com.ykys.dicomparser.hospital.Xxx11HospitalAdapter;
import com.ykys.dicomparser.hospital.Xxx2HospitalAdapter;
import com.ykys.dicomparser.mapper.Image360ScopedMapper;
import com.ykys.dicomparser.mapper.SyncArtifactMapper;
import com.ykys.dicomparser.mapper.SyncJobMapper;
import com.ykys.dicomparser.mapper.SyncSeriesMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.mapper.MapperFactoryBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 隔离环境故障注入（代码设计 18.5：只在隔离环境验证发布失败不落 PARSED）。
 * 只打 dev 库（203.0.113.68:3307/360_db_bak）+ 合成数据，绝不触生产。
 * 手动启用：
 *   mvn test -Dtest=Image360PublishDevDbFaultInjectionTest -Dsync.devdb.enabled=true \
 *     -Dsync.dev360.url=jdbc:mysql://203.0.113.68:3307/360_db_bak \
 *     -Dsync.dev360.user=root -Dsync.dev360.password=***
 * 验证点：批次发布事务原子性（冲突/台账 CAS 被围栏 → image360 与台账全部回滚）、
 * 受限修复真实 SQL 语义。
 */
@EnabledIfSystemProperty(named = "sync.devdb.enabled", matches = "true")
@SpringBootTest(classes = Image360PublishDevDbFaultInjectionTest.TestConfig.class)
class Image360PublishDevDbFaultInjectionTest {

    /** 测试专用域（非任何真实医院分配段），行集自清理 */
    private static final String TEST_DOMAIN = "1.2.826.0.1.3680043.9";
    private static final String TEST_SERIES = "1.2.826.0.1.3680043.9.777";
    private static final String TEST_ROOT = "st/fault-" + Long.toHexString(
            System.identityHashCode(new Object()));

    @Autowired
    private Image360PublishService service;
    @Autowired
    private Image360ScopedMapper scopedMapper;
    @Autowired
    private DataSource dataSource;

    private final List<Long> jobIds = new ArrayList<Long>();

    private final HospitalProfile testProfile = HospitalProfile.builder()
            .hospitalCode("xxx3").domainId(TEST_DOMAIN)
            .finalRoot("/data/xxx3/ImageData").storageId(141).build();

    @AfterEach
    void cleanUp() throws Exception {
        try (Connection c = dataSource.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "delete from image360 where domain_id = ?")) {
                ps.setString(1, TEST_DOMAIN);
                ps.executeUpdate();
            }
            for (Long id : jobIds) {
                try (PreparedStatement ps = c.prepareStatement(
                        "delete from sync_job where id = ?")) {
                    ps.setLong(1, id);
                    ps.executeUpdate();
                }
            }
        }
    }

    // ==================== 用例 ====================

    @Test
    void happyPathPublishesMetadataAndSetsParsed() throws Exception {
        long id = insertJob("STAGED", "tok");
        StagedFileResult a = staged("a.dcm", "a.dcm", "sop-a");

        service.publishStableBatch(job(id), testProfile, snapshot(), plan(a), publication(a));

        assertEquals(1, countImage360("sop-a"));
        assertEquals("PARSED", jobState(id), "发布成功才落 PARSED（6.10）");
        assertEquals(1, flagOf("sop-a", "transport_status"));
        assertEquals(1, flagOf("sop-a", "parse_status"));
    }

    @Test
    void conflictRollsBackWholeBatchAndKeepsStaged() throws Exception {
        long id = insertJob("STAGED", "tok");
        // 前置：Series 内已存在无法归因的额外成功记录（冲突源）
        scopedMapper.insert(successRow("sop-ghost", "ghost.dcm"));

        StagedFileResult a = staged("a.dcm", "a.dcm", "sop-a");
        StagedFileResult b = staged("b.dcm", "b.dcm", "sop-b");

        assertThrows(DataConflictException.class, () -> service.publishStableBatch(
                job(id), testProfile, snapshot(), plan(a, b), publication(a, b)));

        assertEquals(0, countImage360("sop-a"), "先插入的 a 也必须回滚（事务原子性）");
        assertEquals(0, countImage360("sop-b"));
        assertEquals("STAGED", jobState(id), "发布失败不落 PARSED");
        assertEquals(1, countImage360("sop-ghost"), "冲突源行不删除（只告警）");
    }

    @Test
    void claimTakeoverFencesMetadataCommit() throws Exception {
        // 租约到期被接管：库内令牌已换人，本持有者的 CAS 必被围栏
        long id = insertJob("STAGED", "someone-else");
        StagedFileResult a = staged("a.dcm", "a.dcm", "sop-a");

        assertThrows(ClaimLostException.class, () -> service.publishStableBatch(
                job(id), testProfile, snapshot(), plan(a), publication(a)));

        assertEquals(0, countImage360("sop-a"), "台账被围栏：成功元数据不得提交（6.9）");
        assertEquals("STAGED", jobState(id));
    }

    @Test
    void failureRowRepairedWithinSuccessBatch() throws Exception {
        long id = insertJob("STAGED", "tok");
        scopedMapper.insert(Image360Record.builder()
                .domainId(TEST_DOMAIN).seriesInstanceUid(TEST_SERIES).sopInstanceUid("sop-a")
                .storageId(141).documentPath("xxx3/ImageData/st/20260101")
                .documentName("a.dcm").transportStatus(-1).parseStatus(null)
                .fileType("dcm").sourceDocumentPath("/st/20260101/a.dcm")
                .receiveTime(new java.util.Date())
                .ftpCode("FTP").build());

        StagedFileResult a = staged("a.dcm", "a.dcm", "sop-a");
        service.publishStableBatch(job(id), testProfile, snapshot(), plan(a), publication(a));

        assertEquals(1, countImage360("sop-a"), "失败行复用不新增");
        assertEquals(1, flagOf("sop-a", "transport_status"), "受限修复为成功");
        assertEquals(1, flagOf("sop-a", "parse_status"));
        assertEquals("PARSED", jobState(id));
    }

    // ==================== 夹具 ====================

    private StagedFileResult staged(String remoteName, String finalName, String sop) {
        return new StagedFileResult(
                new RemoteFileSnapshot(
                        new RemoteFileKey("ftp-test", "st/20260101/" + remoteName),
                        new TreeSet<String>(Arrays.asList(TEST_SERIES)),
                        "/st/20260101", 1024L, null, null, false),
                FileCategory.STANDARD_DICOM, true, true, null,
                Paths.get("/data/xxx3/ImageData/st/20260101", finalName),
                1024L, "abc",
                new ParsedDicomMetadata("1.2.3", TEST_SERIES, sop,
                        "1.2.840.10008.5.1.4.1.1.7", 7, null, null, null, null, null,
                        null, null, null, null, "OT", 8, 6, 8, 8, null, null),
                null,
                null,
                new ParsedSeriesMetadata(TEST_SERIES, "FTP"));
    }

    private BatchSnapshot snapshot() {
        return new BatchSnapshot(new StudyJobKey("xxx3", "st/20260101", 1L),
                "st/20260101", new TreeMap<RemoteFileKey,
                com.ykys.dicomparser.domain.model.RemoteFileSnapshot>(), Instant.now());
    }

    private SyncJob job(long id) {
        SyncJob job = new SyncJob();
        job.setId(id);
        job.setHospitalCode("xxx3");
        job.setRemoteStudyRoot(TEST_ROOT);
        job.setState("STAGED");
        job.setClaimToken("tok");
        return job;
    }

    private FilePublicationPlan plan(StagedFileResult... staged) {
        List<FinalFileDecision> decisions = new ArrayList<FinalFileDecision>();
        for (StagedFileResult s : staged) {
            decisions.add(new FinalFileDecision(FinalFileDecision.Type.CREATE_NEW,
                    s.getIntendedFinalPath(), s.getStagedSha256(), null));
        }
        return new FilePublicationPlan(new StudyJobKey("xxx3", TEST_ROOT, 1L),
                new ArrayList<StagedFileResult>(Arrays.asList(staged)), decisions);
    }

    private FilePublicationResult publication(StagedFileResult... staged) {
        List<PublishedFile> files = new ArrayList<PublishedFile>();
        for (StagedFileResult s : staged) {
            files.add(new PublishedFile(s.getIntendedFinalPath(), s.getStagedSha256(), true));
        }
        return new FilePublicationResult(files);
    }

    private Image360Record successRow(String sop, String name) {
        return Image360Record.builder()
                .domainId(TEST_DOMAIN).seriesInstanceUid(TEST_SERIES).sopInstanceUid(sop)
                .storageId(141).documentPath("xxx3/ImageData/st/20260101")
                .documentName(name).transportStatus(1).parseStatus(1)
                .fileType("dcm").sourceDocumentPath("/st/20260101/" + name)
                .receiveTime(new java.util.Date())
                .ftpCode("FTP").build();
    }

    private long insertJob(String state, String claimToken) throws Exception {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "insert into sync_job (hospital_code, remote_study_root, state, "
                             + "claim_token, claim_expires_at, first_seen_at, "
                             + "last_state_changed_at) values "
                             + "('xxx3', ?, ?, ?, date_add(now(3), interval 30 minute), "
                             + "now(3), now(3))",
                     Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, TEST_ROOT);
            ps.setString(2, state);
            ps.setString(3, claimToken);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertTrue(keys.next());
                long id = keys.getLong(1);
                jobIds.add(id);
                return id;
            }
        }
    }

    private int countImage360(String sop) throws Exception {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "select count(*) from image360 where domain_id = ? and sop_instance_uid = ?")) {
            ps.setString(1, TEST_DOMAIN);
            ps.setString(2, sop);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private int flagOf(String sop, String column) throws Exception {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "select " + column + " from image360 where domain_id = ? "
                             + "and sop_instance_uid = ?")) {
            ps.setString(1, TEST_DOMAIN);
            ps.setString(2, sop);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private String jobState(long id) throws Exception {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "select state from sync_job where id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    /** 最小上下文：dev 360 数据源 + 台账/360 Mapper + 事务管理器，不启动调度与旧 Task */
    @Configuration
    @EnableTransactionManagement
    static class TestConfig {

        @Bean
        public DataSource dataSource() {
            HikariDataSource ds = new HikariDataSource();
            ds.setJdbcUrl(System.getProperty("sync.dev360.url"));
            ds.setUsername(System.getProperty("sync.dev360.user"));
            ds.setPassword(System.getProperty("sync.dev360.password"));
            ds.setMaximumPoolSize(4);
            ds.setPoolName("v3-fault-injection");
            return ds;
        }

        @Bean
        public SqlSessionFactory sqlSessionFactory(DataSource dataSource) throws Exception {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(dataSource);
            factory.setMapperLocations(new ClassPathResource("mapper/Image360ScopedMapper.xml"),
                    new ClassPathResource("mapper/SyncJobMapper.xml"),
                    new ClassPathResource("mapper/SyncSeriesMapper.xml"),
                    new ClassPathResource("mapper/SyncArtifactMapper.xml"));
            return factory.getObject();
        }

        @Bean
        public MapperFactoryBean<Image360ScopedMapper> image360ScopedMapper(
                SqlSessionFactory factory) {
            MapperFactoryBean<Image360ScopedMapper> fb =
                    new MapperFactoryBean<Image360ScopedMapper>(Image360ScopedMapper.class);
            fb.setSqlSessionFactory(factory);
            return fb;
        }

        @Bean
        public MapperFactoryBean<SyncJobMapper> syncJobMapper(SqlSessionFactory factory) {
            MapperFactoryBean<SyncJobMapper> fb =
                    new MapperFactoryBean<SyncJobMapper>(SyncJobMapper.class);
            fb.setSqlSessionFactory(factory);
            return fb;
        }

        @Bean
        public MapperFactoryBean<SyncArtifactMapper> syncArtifactMapper(SqlSessionFactory factory) {
            MapperFactoryBean<SyncArtifactMapper> fb =
                    new MapperFactoryBean<SyncArtifactMapper>(SyncArtifactMapper.class);
            fb.setSqlSessionFactory(factory);
            return fb;
        }

        @Bean
        public SyncArtifactRepositoryImpl syncArtifactRepository(SyncArtifactMapper mapper) {
            return new SyncArtifactRepositoryImpl(mapper, Clock.systemDefaultZone());
        }

        @Bean
        public PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        public PathSafetyPolicy pathSafetyPolicy() {
            return new PathSafetyPolicy();
        }

        @Bean
        public HospitalAdapterRegistry adapterRegistry(PathSafetyPolicy policy) {
            return new HospitalAdapterRegistry(policy,
                    new Xxx2HospitalAdapter(policy), new Xxx11HospitalAdapter(policy));
        }

        @Bean
        public Image360RecordAssembler recordAssembler(HospitalAdapterRegistry registry) {
            return new Image360RecordAssembler(registry);
        }

        @Bean
        public Image360RepositoryImpl image360Repository(Image360ScopedMapper mapper) {
            return new Image360RepositoryImpl(mapper);
        }

        @Bean
        public SyncJobRepositoryImpl syncJobRepository(SyncJobMapper mapper) {
            return new SyncJobRepositoryImpl(mapper, new LedgerTransitionPolicy(),
                    Clock.systemDefaultZone());
        }

        @Bean
        public MapperFactoryBean<SyncSeriesMapper> syncSeriesMapper(SqlSessionFactory factory) {
            MapperFactoryBean<SyncSeriesMapper> fb =
                    new MapperFactoryBean<SyncSeriesMapper>(SyncSeriesMapper.class);
            fb.setSqlSessionFactory(factory);
            return fb;
        }

        @Bean
        public SyncSeriesRepositoryImpl syncSeriesRepository(SyncSeriesMapper mapper) {
            return new SyncSeriesRepositoryImpl(mapper);
        }

        @Bean
        public Image360PublishService publishService(Image360RepositoryImpl repo,
                                                     SyncJobRepositoryImpl jobRepo,
                                                     SyncSeriesRepositoryImpl seriesRepo,
                                                     Image360RecordAssembler assembler,
                                                     SyncArtifactRepositoryImpl artifactRepo) {
            return new Image360PublishService(repo, jobRepo, seriesRepo, assembler, artifactRepo,
                    org.mockito.Mockito.mock(com.ykys.dicomparser.port.UkClaimLedgerRepository.class));
        }
    }
}
