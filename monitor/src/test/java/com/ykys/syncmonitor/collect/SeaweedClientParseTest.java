package com.ykys.syncmonitor.collect;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ykys.syncmonitor.collect.model.SeaweedData;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 钉住 SeaweedFS 两步解析的口径（真实响应形状取样自生产 master API）：
 * /cluster/status 选主、/dir/status 只取 Topology 槽位与 DataNodes 在册数——
 * 其余字段（全量 VolumeIds、逐台卷数等）绝不能进入解析结果。
 */
class SeaweedClientParseTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void leaderBaseUrlPrefersLeaderTextAndAddsScheme() throws Exception {
        // Leader 形如 "192.0.2.35:9333"（无 scheme），须补 http://
        assertEquals("http://192.0.2.35:9333",
                SeaweedClient.leaderBaseUrl(JSON.readTree("{\"Leader\":\"192.0.2.35:9333\"}"),
                        "http://192.0.2.34:9333"));
        // 已带 scheme的保持原样；尾斜杠去掉
        assertEquals("http://192.0.2.35:9333",
                SeaweedClient.leaderBaseUrl(JSON.readTree("{\"Leader\":\"http://192.0.2.35:9333/\"}"),
                        "http://192.0.2.34:9333"));
        // 无 Leader 字段：所配 peer 自任主（IsLeader）时用它
        assertEquals("http://192.0.2.34:9333",
                SeaweedClient.leaderBaseUrl(JSON.readTree("{\"IsLeader\":true}"),
                        "http://192.0.2.34:9333"));
        assertNull(SeaweedClient.leaderBaseUrl(JSON.readTree("{\"IsLeader\":false}"),
                "http://192.0.2.34:9333"));
        assertNull(SeaweedClient.leaderBaseUrl(null, "http://192.0.2.34:9333"));
    }

    @Test
    void parseDirStatusReadsSlotsAndDataNodesRecursively() throws Exception {
        // /dir/status 取样：Topology 嵌 DataCenters→Racks→DataNodes，Url 带 http 前缀
        String dir = "{\"Leader\":\"192.0.2.35:9333\",\"Topology\":{\"Max\":9696,\"Free\":3696,"
                + "\"DataCenters\":[{\"DataCenters\":[],\"Racks\":[{\"DataNodes\":["
                + "{\"Url\":\"http://192.0.2.38:8080\",\"Volumes\":52,\"Max\":98,\"Free\":46,"
                + "\"VolumeIds\":[1,2,3]},"
                + "{\"Url\":\"http://192.0.2.39:8080\",\"Volumes\":64,\"Max\":98,\"Free\":34}"
                + "],\"Racks\":[]}],\"DataCenters\":[]}]}}";
        SeaweedData data = new SeaweedData();
        SeaweedClient.parseDirStatus(JSON.readTree(dir), data);

        assertEquals(9696, data.slotMax);
        assertEquals(3696, data.slotFree);
        assertEquals(Integer.valueOf(2), data.dataNodes);
    }

    @Test
    void parseDirStatusStopsOnCyclicTopology() {
        // 配置异常的环引用拓扑（节点经 DataCenters 指回自身）：递归必须截断——
        // 无深度守卫会 StackOverflowError，而它是 Error，catch(Exception) 兜不住（第四轮审核 P3-3）
        com.fasterxml.jackson.databind.node.ObjectNode cyclic = JSON.createObjectNode();
        cyclic.set("DataCenters", JSON.createArrayNode().add(cyclic));
        com.fasterxml.jackson.databind.node.ObjectNode dir = JSON.createObjectNode();
        dir.set("Topology", cyclic);
        SeaweedData data = new SeaweedData();
        data.slotMax = -1;
        data.slotFree = -1;
        SeaweedClient.parseDirStatus(dir, data);
        assertEquals(Integer.valueOf(0), data.dataNodes);
    }

    @Test
    void parseDirStatusToleratesFlatAndMissingTopology() throws Exception {
        // 扁平形态：Topology 直挂 DataNodes（结构随版本有差异，两种都认）
        String flat = "{\"Topology\":{\"Max\":8,\"Free\":0,\"DataNodes\":["
                + "{\"Url\":\"172.16.0.21:8080\",\"Volumes\":9}]}}";
        SeaweedData data = new SeaweedData();
        SeaweedClient.parseDirStatus(JSON.readTree(flat), data);
        assertEquals(8, data.slotMax);
        assertEquals(0, data.slotFree, "Free=0 是 8 月事故形态，必须原样透传不能当缺省丢弃");
        assertEquals(Integer.valueOf(1), data.dataNodes);

        // 无 Topology / 空响应：不编造数值（保持 collect() 立下的 -1 未知哨兵），dataNodes=0，不抛
        SeaweedData empty = new SeaweedData();
        empty.slotMax = -1;
        empty.slotFree = -1;
        SeaweedClient.parseDirStatus(JSON.readTree("{}"), empty);
        assertEquals(-1, empty.slotMax);
        assertEquals(-1, empty.slotFree);
        assertEquals(Integer.valueOf(0), empty.dataNodes);
        SeaweedClient.parseDirStatus(null, empty);
        assertNull(empty.leader);
    }
}
