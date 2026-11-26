package com.ykys.dicomparser.contract;

import com.ykys.dicomparser.domain.model.ImageIdentity;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import java.io.InputStream;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MultiSourceMapperContractTest {
    private Configuration load(String name) throws Exception {
        Configuration configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        String resource = "mapper/" + name + ".xml";
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in);
            new XMLMapperBuilder(in, configuration, resource, configuration.getSqlFragments()).parse();
        }
        return configuration;
    }

    @Test void discoverySqlAlwaysIncludesSourceAndMapsLinkedStudyIdentity() throws Exception {
        Map<String, Object> params = new HashMap<>();
        params.put("hospitalCode", "xxx1"); params.put("sourceId", "archive");
        params.put("roots", Arrays.asList("same/root", "another/root"));
        params.put("states", Collections.singletonList("FTP_BLOCKED"));
        params.put("prefix", "same/"); params.put("limit", 10);
        Configuration jobs = load("SyncJobMapper");
        for (String id : Arrays.asList("selectByHospitalRootForSource", "selectByHospitalRootsForSource",
                "selectRootJobPairsForSource", "selectKnownRootsForSource", "selectAnchoringCandidatesForSource",
                "selectClaimableForSource")) {
            BoundSql sql = jobs.getMappedStatement("com.ykys.dicomparser.mapper.SyncJobMapper." + id).getBoundSql(params);
            assertTrue(sql.getSql().contains("source_id = ?"), id);
            assertTrue(sql.getParameterMappings().stream().anyMatch(p -> p.getProperty().equals("sourceId")), id);
        }
        String byId = jobs.getMappedStatement("com.ykys.dicomparser.mapper.SyncJobMapper.selectById").getBoundSql(params).getSql();
        assertTrue(byId.contains("COALESCE(study_instance_uid, linked_study_uid) AS study_instance_uid"));
        for (String mapper : Arrays.asList("ScanCursorMapper", "ScanChunkMapper")) {
            Configuration configuration = load(mapper);
            for (String id : Arrays.asList("selectByHospitalForSource", "markScanSuccessForSource")) {
                assertTrue(configuration.getMappedStatement("com.ykys.dicomparser.mapper." + mapper + "." + id)
                        .getBoundSql(params).getSql().contains("source_id = ?"));
            }
        }
    }

    @Test void legacyMapperEntryPointsReallyRouteToEmptySourceThroughMyBatisProxy() throws Exception {
        Configuration configuration = load("ScanCursorMapper");
        org.apache.ibatis.session.SqlSession session = org.mockito.Mockito.mock(org.apache.ibatis.session.SqlSession.class);
        org.mockito.Mockito.when(session.getConfiguration()).thenReturn(configuration);
        com.ykys.dicomparser.mapper.ScanCursorMapper mapper = configuration.getMapper(
                com.ykys.dicomparser.mapper.ScanCursorMapper.class, session);
        mapper.selectByHospital("xxx1");
        org.mockito.ArgumentCaptor<Object> parameters = org.mockito.ArgumentCaptor.forClass(Object.class);
        org.mockito.Mockito.verify(session).selectOne(org.mockito.ArgumentMatchers.eq(
                "com.ykys.dicomparser.mapper.ScanCursorMapper.selectByHospitalForSource"), parameters.capture());
        Map<?, ?> values = (Map<?, ?>) parameters.getValue();
        assertEquals("xxx1", values.get("hospitalCode"));
        assertEquals("", values.get("sourceId"));
    }

    @Test void replicaCompletionIsDurableAndStudyLinkIsFenced() throws Exception {
        Configuration configuration = load("ImageIdentityMapper");
        String ns = "com.ykys.dicomparser.mapper.ImageIdentityMapper.";
        Map<String, Object> params = new HashMap<>();
        params.put("identity", new ImageIdentity()); params.put("reused", true);
        String reused = configuration.getMappedStatement(ns + "markReplica").getBoundSql(params).getSql();
        assertTrue(reused.contains("'REUSED'")); assertTrue(reused.contains("on duplicate key update"));
        params.put("reused", false);
        assertTrue(configuration.getMappedStatement(ns + "markReplica").getBoundSql(params).getSql().contains("'PUBLISHED'"));
        String link = configuration.getMappedStatement(ns + "linkStudy").getBoundSql(params).getSql();
        assertTrue(link.contains("claim_token = ?")); assertTrue(link.contains("study_instance_uid is null"));
        String verified = configuration.getMappedStatement(ns + "findVerifiedReplicas").getBoundSql(params).getSql();
        assertTrue(verified.contains("i.published = 1")); assertTrue(verified.contains("a.job_id = ?"));
        String reuseBytes = configuration.getMappedStatement(ns + "recordReuseBytes").getBoundSql(params).getSql();
        assertTrue(reuseBytes.contains("sync_artifact_reuse"));
        assertTrue(reuseBytes.contains("where job_id = ? and remote_path = ?"));
        assertTrue(reuseBytes.contains("on duplicate key update artifact_id = values(artifact_id)"),
                "重试不得覆盖首次入账字节");
    }
}
