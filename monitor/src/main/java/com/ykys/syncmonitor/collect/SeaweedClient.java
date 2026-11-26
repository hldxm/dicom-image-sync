package com.ykys.syncmonitor.collect;

import com.fasterxml.jackson.databind.JsonNode;
import com.ykys.syncmonitor.collect.model.SeaweedData;
import com.ykys.syncmonitor.config.MonitorProperties;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.util.List;

/**
 * SeaweedFS 集群状态采集。铁律：只调状态查询接口（GET），
 * 绝不调用任何管理/写接口（vacuum / balance / GC 等一律不碰）——监控只报警不动手。
 *
 * <p>只走 master 入口，两步：
 * <ol>
 *   <li>所配 master（任一 raft peer）的 /cluster/status → 当任 Leader 地址
 *       （leader 切换免改配置）</li>
 *   <li>当任 Leader 的 /dir/status → Topology 槽位口径（Max/Free，8 月事故即 Free=0）
 *       + 递归数出 DataNodes 在册台数</li>
 * </ol>
 * 不直连 volume server；/dir/status 响应巨大（上百 DataNodes 带全量 VolumeIds），
 * 只解析 Max/Free 与 DataNodes 计数（卷数不代表空间可用性，不再逐台取卷数），
 * 整包 JSON 绝不落日志。
 */
public class SeaweedClient {

    private final MonitorProperties.Seaweed cfg;
    private final RestTemplate http;

    public SeaweedClient(MonitorProperties.Seaweed cfg) {
        this.cfg = cfg;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(cfg.getTimeoutMs());
        factory.setReadTimeout(cfg.getTimeoutMs());
        this.http = new RestTemplate(factory);
    }

    public SeaweedData collect(List<String> warnings) {
        SeaweedData data = new SeaweedData();
        data.notes = warnings;
        data.slotMax = -1;
        data.slotFree = -1;

        String leaderBase;
        try {
            JsonNode cluster = http.getForObject(cfg.getMasterUrl() + "/cluster/status", JsonNode.class);
            leaderBase = leaderBaseUrl(cluster, stripTrailingSlash(cfg.getMasterUrl()));
            data.leaderOk = leaderBase != null;
            data.leader = leaderBase != null ? hostOf(leaderBase) : null;
        } catch (Exception e) {
            data.leaderOk = false;
            warnings.add("SeaweedFS master 不可达（" + hostOf(cfg.getMasterUrl()) + "）: " + shortMsg(e));
            return data;
        }
        if (leaderBase == null) {
            warnings.add("SeaweedFS 集群无 Leader（master " + hostOf(cfg.getMasterUrl()) + " 可达但未选出主）");
            return data;
        }

        try {
            JsonNode dir = http.getForObject(leaderBase + "/dir/status", JsonNode.class);
            parseDirStatus(dir, data);
        } catch (Exception e) {
            warnings.add("SeaweedFS /dir/status 拉取失败（" + data.leader + "）: " + shortMsg(e));
        }
        return data;
    }

    /** /cluster/status：取当任 Leader 的访问地址；无主返回 null */
    static String leaderBaseUrl(JsonNode cluster, String configuredBase) {
        if (cluster == null) { return null; }
        String leader = cluster.path("Leader").asText("").trim();
        if (!leader.isEmpty()) {
            return leader.startsWith("http") ? stripTrailingSlash(leader)
                    : "http://" + stripTrailingSlash(leader);
        }
        // 未提供 Leader 字段时，若本机自认 IsLeader 则直接用所配地址
        return cluster.path("IsLeader").asBoolean(false) ? configuredBase : null;
    }

    /**
     * /dir/status：只取 Topology.Max/Free（槽位）与 DataNodes 在册计数（递归
     * DataCenters→Racks→DataNodes）。其余字段（含全量 VolumeIds）一律不碰不落日志。
     */
    static void parseDirStatus(JsonNode dir, SeaweedData data) {
        if (dir == null) { return; }
        int nodes = 0;
        JsonNode topo = dir.path("Topology");
        if (!topo.isMissingNode()) {
            long max = topo.path("Max").asLong(-1);
            long free = topo.path("Free").asLong(-1);
            if (max >= 0) {
                data.slotMax = max;
                data.slotFree = free >= 0 ? free : -1;
            }
            nodes = countDataNodes(topo);
        }
        data.dataNodes = nodes;
    }

    /** 拓扑层级上限：真实形态 Topology→DataCenters→Racks→DataNodes 仅两三层；超出即配置
     *  异常（如环引用），截断返回——StackOverflowError 是 Error，catch(Exception) 兜不住
     *  会穿透到请求线程（第四轮审核 P3-3） */
    private static final int MAX_TOPOLOGY_DEPTH = 5;

    /** 递归数 DataNodes：任意层级下带 Url+Volumes 的节点即一台在册存储机（只计数，卷数不代表空间可用性） */
    private static int countDataNodes(JsonNode node) {
        return countDataNodes(node, 0);
    }

    private static int countDataNodes(JsonNode node, int depth) {
        if (depth > MAX_TOPOLOGY_DEPTH) { return 0; }
        int count = 0;
        JsonNode children = node.path("DataNodes");
        if (children.isArray()) {
            for (JsonNode child : children) {
                if (child.has("Url") && child.has("Volumes")) { count++; }
            }
        }
        // DataCenters / Racks 里的 DataNodes 继续递归（结构随版本有差异，两种都认）
        for (String level : new String[]{"DataCenters", "Racks"}) {
            JsonNode next = node.path(level);
            if (next.isArray()) {
                for (JsonNode child : next) { count += countDataNodes(child, depth + 1); }
            }
        }
        return count;
    }

    private static String stripTrailingSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String hostOf(String url) {
        String s = url != null ? url.replaceFirst("^https?://", "") : "";
        int cut = s.indexOf('/');
        return cut > 0 ? s.substring(0, cut) : s;
    }

    private static String shortMsg(Exception e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : (m.length() > 80 ? m.substring(0, 80) + "…" : m);
    }
}
