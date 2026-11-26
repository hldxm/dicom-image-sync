package com.ykys.dicomparser.contract;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 可领性镜像契约（领取窗饿死根治批）：两条领取 SQL 必须在 SQL 层过滤
 * next_eligible_at 等待行（等待集不占窗）；镜像 UPDATE 必须 GREATEST 单调
 * （静默 defer 不得覆盖更长退避）。
 */
class ClaimEligibilityContractTest {

    private Configuration load() throws Exception {
        Configuration configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        String resource = "mapper/SyncJobMapper.xml";
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in);
            new XMLMapperBuilder(in, configuration, resource, configuration.getSqlFragments()).parse();
        }
        return configuration;
    }

    @Test
    void claimableQueriesFilterEligibilityAtSqlLevel() throws Exception {
        Configuration configuration = load();
        Map<String, Object> params = new HashMap<>();
        params.put("hospitalCode", "xxx1");
        params.put("states", Collections.singletonList("READY"));
        params.put("limit", 96);
        params.put("sourceId", "");
        String ns = "com.ykys.dicomparser.mapper.SyncJobMapper.";
        for (String id : new String[]{"selectClaimable", "selectClaimableForSource"}) {
            BoundSql sql = configuration.getMappedStatement(ns + id).getBoundSql(params);
            assertTrue(sql.getSql().contains("next_eligible_at"),
                    id + " 领取窗必须在 SQL 层过滤可领性");
            assertTrue(sql.getSql().contains("next_eligible_at is null or next_eligible_at"),
                    id + " NULL=立即可领，到期自然放行");
        }
    }

    @Test
    void mirrorUpdateIsMonotonicAndClearIsNull() throws Exception {
        Configuration configuration = load();
        String ns = "com.ykys.dicomparser.mapper.SyncJobMapper.";
        Map<String, Object> params = new HashMap<>();
        params.put("id", 42L);
        params.put("eligibleAt", java.time.LocalDateTime.of(2026, 10, 19, 12, 0));

        BoundSql mark = configuration.getMappedStatement(ns + "markNextEligible").getBoundSql(params);
        // GREATEST 单调：只推晚不提前——静默 defer 覆盖更长退避=提前放行=等待行重新占窗
        assertTrue(mark.getSql().contains("next_eligible_at is null or next_eligible_at <"));
        assertTrue(mark.getSql().startsWith("update sync_job"));

        BoundSql clear = configuration.getMappedStatement(ns + "clearNextEligible").getBoundSql(params);
        assertTrue(clear.getSql().contains("next_eligible_at = null"));
    }
}
