<template>
  <div class="page">
    <PageHeader
      eyebrow="WORKSPACE / STORAGE"
      title="存储水位"
      description="关注容量余量与增长速度，在触及写入红线之前采取行动。"
      :updated-at="data?.generatedAt || lastUpdated"
    />
    <div v-if="isMock" class="source-notice">演示模式 · 本页为示例数据，不代表生产存储实际容量。</div>
    <DataState :error="error" :warnings="data?.warnings" :loading="loading" :has-data="!!data" />
    <template v-if="data">
      <div class="storage-overview">
        <div class="filesystem-list">
          <section v-for="fs in data.filesystems" :key="fs.mount" class="card capacity-card">
            <div class="card-heading">
              <div>
                <h3>
                  <el-icon><Coin /></el-icon>
                  挂载端容量
                </h3>
                <p class="mono mount-path">{{ fs.mount }}</p>
              </div>
              <StatusBadge
                :state="storageState(fs.percent, fs.warnline, fs.redline)"
                :label="capacityLabel(fs)"
              />
            </div>
            <div class="capacity-reading">
              <span class="capacity-value" :class="capacityClass(fs)">
                <AnimatedNumber :value="percentText(fs.percent)" />
              </span>
              <span class="capacity-gap">{{ capacityGap(fs) }}</span>
            </div>
            <UsageMeter :value="fs.percent" :warnline="fs.warnline" :redline="fs.redline" />
            <dl class="metric-list capacity-stats">
              <div>
                <dt>存储总量</dt>
                <dd><AnimatedNumber :value="fmtTb(fs.totalGb)" /></dd>
              </div>
              <div>
                <dt>已用存储</dt>
                <dd><AnimatedNumber :value="fmtTb(fs.usedGb)" /></dd>
              </div>
              <div>
                <dt>可用存储</dt>
                <dd><AnimatedNumber :value="fmtTb(fs.freeGb)" /></dd>
              </div>
            </dl>
            <p class="capacity-source">
              {{ fs.source || '挂载端文件系统报告' }} · {{ fs.filesystemType || '文件系统类型未知' }}
            </p>
            <p class="capacity-boundary">
              未接入存储机物理磁盘指标。仅凭 FUSE 挂载端报告值，不能确认底层实际物理余量。
            </p>
          </section>
          <div v-if="!data.filesystems?.length" class="card empty-note">
            <strong>暂未获得文件系统容量</strong>
            请检查挂载点与存储探测状态
          </div>
        </div>
        <div class="storage-side">
          <section class="card projection-card">
            <div class="card-heading">
              <h3>
                <el-icon><TrendCharts /></el-icon>
                容量预测
              </h3>
              <span class="soft-tag">
                {{ isMock ? '演示估算' : forecastReady ? '趋势估算' : '等待样本' }}
              </span>
            </div>
            <div class="forecast-headline">
              <span class="kpi-label">预计距离停摆红线</span>
              <div
                class="kpi-value"
                :class="{
                  'text-warning': redlineDays !== null && redlineDays < 90,
                  'text-critical': redlineDays === 0,
                }"
              >
                <AnimatedNumber
                  :value="
                    redlineDays === null
                      ? '—'
                      : redlineDays === 0
                        ? '已触线'
                        : redlineDays < 1
                          ? '< 1'
                          : Math.floor(redlineDays)
                  "
                />
                <small v-if="redlineDays > 0">天</small>
              </div>
              <p class="forecast-context">{{ forecastMessage }}</p>
            </div>
            <dl class="forecast-facts">
              <div>
                <dt>红线前余量</dt>
                <dd><AnimatedNumber :value="fmtTb(redlineHeadroom)" /></dd>
              </div>
              <div>
                <dt>观测期日均变化</dt>
                <dd>
                  <AnimatedNumber :value="growth == null ? '—' : growth.toFixed(1)" />
                  <small v-if="growth != null">GiB / 天</small>
                </dd>
              </div>
            </dl>
            <div class="forecast-bottom">
              <div class="projection-detail">
                <span>可用存储耗尽估算</span>
                <b><AnimatedNumber :value="daysLeftText" /></b>
              </div>
              <p class="kpi-note">{{ sampleDescription }}</p>
              <p class="kpi-note">{{ data.projection?.note || '尚无可靠趋势，暂不预测' }}</p>
            </div>
          </section>
        </div>
      </div>

      <section v-if="data.cluster" class="card cluster-card section-gap">
        <div class="card-heading">
          <div>
            <h3>SeaweedFS 存储集群</h3>
            <p>仅核对集群控制状态；不通过卷数或槽位推算物理可用空间</p>
          </div>
          <StatusBadge :state="clusterState" :label="clusterLabel" />
        </div>
        <div class="cluster-summary">
          <div>
            <span>DataNodes 在册</span>
            <b>
              <AnimatedNumber :value="data.cluster.dataNodes ?? '—'" />
              <small>台</small>
            </b>
          </div>
          <div>
            <span>Master 状态</span>
            <b :class="data.cluster.leaderOk ? 'text-good' : 'text-critical'">
              {{ data.cluster.leaderOk ? '有主' : '无主' }}
            </b>
          </div>
          <div>
            <span>当任 Leader</span>
            <b class="mono leader-addr">{{ data.cluster.leader || '—' }}</b>
          </div>
        </div>
        <div class="cluster-foot">
          <span>采集口径：master /cluster/status 选主 → 当任 Leader /dir/status（Topology Max/Free）</span>
          <span>控制状态正常不代表磁盘空间充足</span>
        </div>
      </section>

      <section v-if="data.probe" class="card cluster-card section-gap">
        <div class="card-heading">
          <div>
            <h3>存储写入可用性</h3>
            <p>每 {{ data.probe.intervalMinutes || 30 }} 分钟向探测目录写、删一批小文件实测（逐文件落盘）；剩余空间充足但写入失败时，水位与槽位都看不见这层</p>
          </div>
          <StatusBadge :state="probeState" :label="probeLabel" />
        </div>
        <div class="cluster-summary">
          <div>
            <span>最近探测</span>
            <b>{{ probeTimeAgo }}</b>
          </div>
          <div>
            <span>探测耗时</span>
            <b>
              <AnimatedNumber :value="probeDuration" />
              <small>ms</small>
            </b>
          </div>
          <div>
            <span>探针文件</span>
            <b>写 {{ data.probe.filesWritten ?? '—' }} · 删 {{ data.probe.filesDeleted ?? '—' }}</b>
          </div>
        </div>
        <p v-if="probeError" class="probe-error">{{ probeError }}</p>
        <div class="cluster-foot">
          <span>探测目录 .sync-monitor-probe（挂载点下、固定文件名、随写随删——只读监控的唯一写例外）</span>
          <span>任一写 / 删失败即红告警</span>
        </div>
      </section>

      <div class="grid-2 section-gap">
        <section class="card">
          <div class="card-heading">
            <div>
              <h3>各院文件量</h3>
              <p>全部入账文件字节（与累计同步量同口径、按日结算更新），非磁盘实占；复用文件按逻辑量重复计数</p>
            </div>
            <span class="soft-tag">逻辑量 · TiB</span>
          </div>
          <EChart v-if="data.shares?.length" :option="shareOpts" :height="shareHeight" />
          <div v-else class="empty-note">
            <strong>各院文件量尚未提供</strong>
            累计基线建立前不显示为零
          </div>
        </section>
        <section class="card">
          <div class="card-heading">
            <div>
              <h3>各院文件量占比</h3>
              <p>占比基于所列医院逻辑文件量，不参与物理容量计算</p>
            </div>
          </div>
          <el-table :data="sortedShares" style="width: 100%" empty-text="暂无医院占用数据">
            <el-table-column prop="name" label="医院" min-width="100" />
            <el-table-column label="逻辑文件量" width="115" align="right">
              <template #default="{ row }"><AnimatedNumber :value="fmtTb(row.value)" /></template>
            </el-table-column>
            <el-table-column label="院间占比" min-width="150" align="right">
              <template #default="{ row }">
                <div class="share-cell">
                  <div class="share-track"><span :style="{ width: sharePercent(row.value) }"></span></div>
                  <span><AnimatedNumber :value="sharePercent(row.value)" /></span>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </section>
      </div>
    </template>
  </div>
</template>

<script setup>
import { computed } from 'vue'
import { Coin, TrendCharts } from '@element-plus/icons-vue'
import { api, usePoll, PAGE_POLL_MS } from '../api'
import { store } from '../store'
import { sharesBarOption } from '../lib/charts'
import { percentText, storageState, daysToRedline } from '../lib/metrics'
import EChart from '../components/EChart.vue'
import PageHeader from '../components/PageHeader.vue'
import AnimatedNumber from '../components/AnimatedNumber.vue'
import DataState from '../components/DataState.vue'
import StatusBadge from '../components/StatusBadge.vue'
import UsageMeter from '../components/UsageMeter.vue'

const { data, error, loading, lastUpdated } = usePoll(
  () => api('/api/storage'),
  PAGE_POLL_MS,
)
const isMock = computed(() => (data.value?.mode || store.meta?.mode) === 'mock')
const mainFs = computed(() => data.value?.filesystems?.[0])
const forecastReady = computed(() => data.value?.projection?.status === 'ready')
const growth = computed(() => data.value?.projection?.growthGbPerDay7d ?? null)
const redlineDays = computed(() => daysToRedline(mainFs.value, forecastReady.value ? growth.value : null))
const redlineHeadroom = computed(() => {
  const fs = mainFs.value
  return fs && Number.isFinite(fs.usedGb) && fs.totalGb > 0
    ? Math.max(0, (fs.totalGb * fs.redline) / 100 - fs.usedGb)
    : null
})
const forecastMessage = computed(() =>
  redlineDays.value === 0
    ? '当前报告值已触及写入红线，请核查容量。'
    : forecastReady.value
      ? '按当前增长趋势，估算触及写入门禁的时间。'
      : data.value?.projection?.note || '等待同一挂载点的有效趋势样本。',
)
const sampleDescription = computed(() => {
  const p = data.value?.projection
  if (!p?.sampleCount) return '最近 7 天内暂无有效趋势样本'
  const span =
    p.observedHours >= 24 ? (p.observedHours / 24).toFixed(1) + ' 天' : p.observedHours.toFixed(1) + ' 小时'
  return `观测 ${span} · ${p.sampleCount} 个样本` + (p.sampledTo ? ` · 最新 ${p.sampledTo}` : '')
})
const daysLeftText = computed(() => {
  const days = data.value?.projection?.daysLeft
  if (!forecastReady.value || !Number.isFinite(days)) return '暂不预测'
  return days <= 0 ? '余量已耗尽' : days < 1 ? '< 1 天' : Math.floor(days) + ' 天'
})
const capacityLabel = (fs) =>
  ({ green: '容量正常', yellow: '接近停摆红线', red: '达到停摆红线', grey: '容量未知' })[
    storageState(fs.percent, fs.warnline, fs.redline)
  ]
const capacityClass = (fs) =>
  ({ yellow: 'text-warning', red: 'text-critical' })[storageState(fs.percent, fs.warnline, fs.redline)]
const capacityGap = (fs) =>
  !Number.isFinite(fs.percent) || fs.percent < 0
    ? '探测数据不可用'
    : fs.percent >= fs.redline
      ? '已达到 ' + fs.redline + '% 写入门禁'
      : '距 ' + fs.redline + '% 停摆红线 ' + (fs.redline - fs.percent).toFixed(1) + ' 个百分点'
// 集群状态（master 槽位口径）：无主/槽位耗尽红，余量不足一成黄——告警线与后端 seaweedAlerts 一致
const clusterState = computed(() => {
  const c = data.value?.cluster
  if (!c) return 'grey'
  if (!c.leaderOk) return 'red'
  if (!(c.slotMax > 0) || c.slotFree < 0 || c.slotFree == null || c.slotFree > c.slotMax) return 'grey'
  if (c.slotFree === 0) return 'red'
  if (c.slotMax > 0 && (c.slotFree * 100) / c.slotMax < 10) return 'yellow'
  return 'green'
})
const clusterLabel = computed(() => {
  const c = data.value?.cluster
  if (!c) return ''
  if (!c.leaderOk) return '无 Leader'
  if (clusterState.value === 'grey') return '状态采集不完整'
  if (c.slotFree === 0) return '写入配额耗尽'
  if (clusterState.value === 'yellow') return '写入配额偏低'
  return 'Leader 有主'
})
// 写入探针（与后端 writeProbeAlerts 同源同口径）：失败红 / 超 3 个周期无新结果黄 /
// 首轮超阈值无结果黄（首轮卡死）/ 未启用或阈值内等待首轮灰（不判红）；成功绿
const probeStaleMs = (p) => 3 * (p.intervalMinutes || 30) * 60_000 + 2 * 60_000
const probeState = computed(() => {
  const p = data.value?.probe
  if (!p || !p.enabled) return 'grey'
  if (!p.ran) {
    return p.attemptStartedAtMs && Date.now() - p.attemptStartedAtMs > probeStaleMs(p)
      ? 'yellow'
      : 'grey'
  }
  if (!p.ok) return 'red'
  if (p.finishedAtMs && Date.now() - p.finishedAtMs > probeStaleMs(p)) return 'yellow'
  return 'green'
})
const probeLabel = computed(() => {
  const p = data.value?.probe
  if (!p || !p.enabled) return '未启用'
  if (!p.ran) {
    return probeState.value === 'yellow' ? '首轮卡死' : '等待首轮'
  }
  if (!p.ok) return '写入失败'
  if (probeState.value === 'yellow') return '长期未探测'
  return '写入正常'
})
const probeTimeAgo = computed(() => {
  const p = data.value?.probe
  if (!p?.ran) return '—'
  const minutes = Math.max(0, Math.round((Date.now() - p.finishedAtMs) / 60000))
  return minutes < 1 ? '刚刚' : minutes + ' 分钟前'
})
const probeDuration = computed(() => {
  const p = data.value?.probe
  return p?.ran && Number.isFinite(p.durationMs) ? p.durationMs : '—'
})
const probeError = computed(() => {
  const p = data.value?.probe
  return p?.ran && !p.ok ? p.error || '写/删未全部完成' : ''
})
const sortedShares = computed(() => [...(data.value?.shares || [])].sort((a, b) => b.value - a.value))
const shareHeight = computed(() => Math.max(230, (data.value?.shares?.length || 1) * 40 + 40))
const shareOpts = computed(() => sharesBarOption(data.value?.shares))
const shareTotal = computed(() => sortedShares.value.reduce((sum, row) => sum + row.value, 0))
const sharePercent = (value) =>
  shareTotal.value > 0 ? ((100 * value) / shareTotal.value).toFixed(1) + '%' : '—'
const fmtTb = (value) =>
  !Number.isFinite(value) || value < 0
    ? '—'
    : value >= 1024
      ? (value / 1024).toFixed(2) + ' TiB'
      : value.toFixed(1) + ' GiB'
</script>

<style scoped>
.source-notice {
  margin-bottom: 18px;
  padding: 12px 16px;
  border-radius: 9px;
  color: var(--warning);
  background: var(--warning-soft);
  font-size: 12px;
}
.storage-overview {
  display: grid;
  grid-template-columns: minmax(0, 1.8fr) minmax(250px, 1fr);
  gap: 20px;
}
.filesystem-list {
  display: flex;
  flex-direction: column;
  gap: 20px;
}
.capacity-card {
  flex: 1;
  padding: 25px 28px;
}
.capacity-card h3 {
  display: flex;
  align-items: center;
  gap: 9px;
}
.capacity-card h3 .el-icon {
  color: var(--accent);
  font-size: 19px;
}
.mount-path {
  font-size: 11px;
  overflow-wrap: anywhere;
}
.capacity-reading {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 16px;
  margin: 30px 0 27px;
}
.capacity-value {
  font-size: 56px;
  font-weight: 500;
  letter-spacing: -2px;
  font-variant-numeric: tabular-nums;
}
.capacity-gap {
  font-size: 11px;
  color: var(--text-secondary);
}
.capacity-stats {
  border-top: 1px solid var(--hairline);
  margin: 34px 0 0;
  padding-top: 24px;
}
.capacity-stats dd {
  font-size: 23px;
}
.capacity-source,
.capacity-boundary {
  margin: 15px 0 0;
  font-size: 10px;
  line-height: 1.7;
  color: var(--text-muted);
}
.capacity-boundary {
  margin-top: 5px;
}
.storage-side {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.projection-card .card-heading {
  margin-bottom: 24px;
}
.projection-card h3 {
  display: flex;
  align-items: center;
  gap: 8px;
}
.projection-card h3 .el-icon {
  color: var(--accent);
  font-size: 17px;
}
.projection-card .kpi-value {
  margin: 10px 0 8px;
  font-size: 43px;
}
.projection-card {
  flex: 1;
  display: flex;
  flex-direction: column;
  padding: 25px;
}
.forecast-context {
  font-size: 11px;
  line-height: 1.7;
  color: var(--text-secondary);
  margin: 0 0 20px;
}
.forecast-facts {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
  margin: 0;
  padding: 18px 0;
  border-block: 1px solid var(--hairline);
}
.forecast-facts dt {
  font-size: 11px;
  color: var(--text-muted);
}
.forecast-facts dd {
  margin: 10px 0 0;
  font-size: 20px;
  font-variant-numeric: tabular-nums;
}
.forecast-facts small {
  display: block;
  margin-top: 5px;
  font-size: 10px;
  color: var(--text-muted);
}
.forecast-bottom {
  margin-top: auto;
  padding-top: 18px;
}
.projection-detail {
  display: flex;
  gap: 12px;
  justify-content: space-between;
  font-size: 11px;
  color: var(--text-secondary);
}
.projection-detail b {
  font-weight: 500;
}
.projection-card .kpi-note {
  margin-bottom: 0;
  font-size: 10px;
  line-height: 1.8;
}
.cluster-summary {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  padding: 18px 0 23px;
  border-bottom: 1px solid var(--hairline);
  margin-bottom: 23px;
  gap: 14px;
}
.cluster-summary > div {
  display: flex;
  flex-direction: column;
  gap: 9px;
}
.cluster-summary > div > span {
  font-size: 11px;
  color: var(--text-muted);
}
.cluster-summary b {
  font-size: 20px;
  font-weight: 400;
  font-variant-numeric: tabular-nums;
}
.cluster-summary small {
  font-size: 11px;
  color: var(--text-muted);
}
.leader-addr {
  font-size: 14px;
  font-weight: 400;
  overflow-wrap: anywhere;
}
.cluster-foot {
  display: flex;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  font-size: 10px;
  color: var(--text-muted);
  margin-top: 16px;
}
.probe-error {
  margin: 14px 0 0;
  font-size: 11px;
  line-height: 1.7;
  overflow-wrap: anywhere;
  color: var(--critical);
}
.share-cell {
  display: flex;
  align-items: center;
  gap: 12px;
}
.share-track {
  height: 5px;
  flex: 1;
  background: var(--hairline);
  border-radius: 4px;
}
.share-track span {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: var(--accent);
  opacity: 0.65;
}
.share-cell > span {
  width: 44px;
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}
@media (max-width: 1150px) {
  .capacity-reading {
    align-items: flex-start;
    flex-direction: column;
    gap: 8px;
    margin: 20px 0;
  }
  .capacity-value {
    font-size: 48px;
  }
  .capacity-stats dd {
    font-size: 18px;
  }
  .cluster-summary b {
    font-size: 17px;
  }
}
@media (max-width: 760px) {
  .storage-overview {
    grid-template-columns: 1fr;
  }
  .storage-side {
    display: grid;
    grid-template-columns: 1fr;
  }
  .capacity-reading {
    flex-direction: row;
    align-items: baseline;
    flex-wrap: wrap;
  }
  .capacity-card {
    padding: 22px;
  }
  .cluster-summary {
    grid-template-columns: repeat(3, minmax(0, 1fr));
    row-gap: 20px;
  }
  .capacity-stats {
    gap: 10px;
  }
  .capacity-card .card-heading {
    flex-wrap: wrap;
  }
}
</style>
