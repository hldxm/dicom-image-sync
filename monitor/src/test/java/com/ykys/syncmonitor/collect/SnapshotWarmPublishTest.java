package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.FailuresData;
import com.ykys.syncmonitor.collect.model.HospitalDetailData;
import com.ykys.syncmonitor.collect.model.OverviewData;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 快照化核心语义（复审 20260917 R2）：warmSnapshot + publishSnapshot 之后，
 * 页面请求（总览/各院详情/失败明细默认视图）全部命中现成快照——零额外数据库
 * 交互；切换医院（曾造成 ~1s 冷查询卡顿的路径）同样零交互。待发布槽在发布
 * 前对请求不可见（预热结果绝不提前泄漏）。
 */
class SnapshotWarmPublishTest {

    /** buckets 为空 → total=0 早退（默认视图零列表查询）；buckets 非空 → 列表查询真实执行 */
    private LiveCollector warmedCollector(JdbcTemplate db, List<FailureFacets.Bucket> buckets) {
        when(db.query(anyString(), ArgumentMatchers.<RowMapper<FailureFacets.Bucket>>any()))
                .thenReturn(buckets);
        LiveCollector collector = new LiveCollector(mock(DataSource.class), null, FailureFacetsTest.properties());
        ReflectionTestUtils.setField(collector, "db360", db);
        return collector;
    }

    private int interactions(JdbcTemplate db) {
        return mockingDetails(db).getInvocations().size();
    }

    @Test
    void pageReadsAfterSnapshotPublishTriggerNoDatabaseQueries() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        LiveCollector collector = warmedCollector(db, Collections.<FailureFacets.Bucket>emptyList());
        collector.warmSnapshot();
        collector.publishSnapshot();
        int afterPublish = interactions(db);
        OverviewData overview = collector.overview();
        HospitalDetailData xxx1 = collector.hospitalDetail("xxx1");
        HospitalDetailData xxx5 = collector.hospitalDetail("xxx5");
        HospitalDetailData xxx11 = collector.hospitalDetail("xxx11");
        FailuresData failures = collector.failures(null, null, 1, 20);
        FailuresData xxx1Failures = collector.failures("xxx1", null, 1, 20);
        FailuresData xxx11Failures = collector.failures("xxx11", null, 1, 20);
        assertEquals(afterPublish, interactions(db), "快照发布后任何页面读取都不得触发数据库查询");
        assertEquals("xxx1", xxx1.code);
        assertEquals("xxx11", xxx11.code);
        assertNotNull(overview);
        assertEquals(Long.valueOf(0), failures.total);
        assertEquals(Long.valueOf(0), xxx1Failures.total);
        assertEquals(Long.valueOf(0), xxx11Failures.total);
    }

    @Test
    void stagedSnapshotIsInvisibleUntilPublish() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        LiveCollector collector = warmedCollector(db, FailureFacetsTest.buckets());
        collector.warmSnapshot();
        int afterWarm = interactions(db);
        // 只预热未发布：默认视图必须走按需采集（预热结果不提前泄漏）——
        // facets 聚合已被预热轮缓存，这里可观测的新交互就是明细列表查询本身
        FailuresData live = collector.failures(null, null, 1, 20);
        assertTrue(interactions(db) > afterWarm, "发布前请求不得读到待发布槽数据");
        assertTrue(live.total > 0);
        collector.publishSnapshot();
        int afterPublish = interactions(db);
        // 发布后连续读取全部命中缓存（按需结果被待发布槽整体替换，不再打库）
        collector.failures(null, null, 1, 20);
        collector.failures(null, null, 1, 20);
        assertEquals(afterPublish, interactions(db));
    }
}
