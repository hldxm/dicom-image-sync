<template>
  <div class="page">
    <PageHeader
      eyebrow="WORKSPACE / OVERVIEW"
      title="运行总览"
      description="从数据发现到影像归档，掌握每一家医院的同步状态。"
      :updated-at="data?.generatedAt"
    />
    <DataState :error="error" :warnings="data?.warnings" :loading="loading" :has-data="!!data" />
    <template v-if="data && kpi">
      <section class="health-banner" :class="'health-' + overallState">
        <div class="health-icon">
          <el-icon>
            <Warning v-if="overallState !== 'green'" />
            <CircleCheck v-else />
          </el-icon>
        </div>
        <div class="health-copy">
          <h2>{{ overallTitle }}</h2>
          <p>{{ overallDescription }}</p>
        </div>
        <div class="health-summary">
          <span>
            <b><AnimatedNumber :value="hospitals.length" /></b>
            接入医院
          </span>
          <span>
            <b><AnimatedNumber :value="activeCount" /></b>
            同步正常
          </span>
          <span>
            <b><AnimatedNumber :value="alerts.length" /></b>
            当前告警
          </span>
        </div>
      </section>

      <div class="kpi-row overview-kpis">
        <article class="card kpi-tile">
          <div class="metric-top">
            <span class="kpi-label">累计成功</span>
            <span class="metric-icon green">
              <el-icon><CircleCheck /></el-icon>
            </span>
          </div>
          <div class="kpi-value">
            <AnimatedNumber :value="fmtNum(kpi.success)" />
            <small>项</small>
          </div>
          <div class="kpi-note">文件已下载完成即计入（含收尾与已在库隔离）</div>
        </article>
        <article class="card kpi-tile">
          <div class="metric-top">
            <span class="kpi-label">执行中检查</span>
            <span class="metric-icon blue">
              <el-icon><Loading /></el-icon>
            </span>
          </div>
          <div class="kpi-value">
            <AnimatedNumber :value="fmtNum(kpi.executing)" />
            <small>项</small>
          </div>
          <div class="kpi-note">
            <i class="dot" style="color: var(--accent)"></i>
            尚未下载完成的检查（发现/判稳/传输/收尾中）
          </div>
        </article>
        <article class="card kpi-tile">
          <div class="metric-top">
            <span class="kpi-label">失败文件</span>
            <span class="metric-icon red">
              <el-icon><Warning /></el-icon>
            </span>
          </div>
          <div class="kpi-value" :class="{ 'text-critical': kpi.failedFiles > 0 }">
            <AnimatedNumber :value="fmtNum(kpi.failedFiles)" />
            <small>份</small>
          </div>
          <router-link to="/failures" class="kpi-note text-link">
            查看失败明细
            <el-icon><ArrowRight /></el-icon>
          </router-link>
        </article>
        <article class="card kpi-tile">
          <div class="metric-top">
            <span class="kpi-label">今日同步文件</span>
            <span class="metric-icon blue">
              <el-icon><DocumentChecked /></el-icon>
            </span>
          </div>
          <div class="kpi-value">
            <AnimatedNumber :value="dailyAvailable ? fmtNum(kpi.filesToday) : '—'" />
            <small v-if="dailyAvailable">份</small>
          </div>
          <div class="kpi-note">
            {{
              dailyAvailable
                ? '同步数据量 ' + (kpi.bytesTodayGb || 0).toFixed(1) + ' GB'
                : '当日数据尚未建立（部署首个整点重算后可用）'
            }}
          </div>
        </article>
        <article class="card kpi-tile storage-kpi">
          <div class="metric-top">
            <span class="kpi-label">存储水位</span>
            <router-link to="/storage" aria-label="查看存储水位" class="metric-icon amber">
              <el-icon><Coin /></el-icon>
            </router-link>
          </div>
          <div class="kpi-value" :class="storageClass">
            <AnimatedNumber :value="percentText(kpi.storagePercent)" />
          </div>
          <UsageMeter
            :value="kpi.storagePercent"
            :warnline="kpi.warnline"
            :redline="kpi.redline"
            :thresholds="false"
          />
          <div class="kpi-note">{{ storageNote }}</div>
        </article>
      </div>

      <div class="overview-middle">
        <section class="card trend-card">
          <div class="card-heading">
            <div>
              <h3>全院积压趋势</h3>
              <p>近 7 天 · 逐小时待处理检查合计</p>
            </div>
            <span class="chart-legend">
              <i class="dot"></i>
              待处理检查
            </span>
          </div>
          <EChart v-if="hasBacklog" :option="backlogOpts" :height="206" />
          <div v-else class="empty-note">
            <strong>等待趋势采样</strong>
            各院采样齐备后显示合计曲线
          </div>
        </section>
        <section class="card alerts-card">
          <div class="card-heading">
            <div>
              <h3>
                需要关注
                <span class="alert-count"><AnimatedNumber :value="alerts.length" /></span>
              </h3>
              <p>失败明细中的失败项及主程序运行状态</p>
            </div>
            <el-icon class="muted-icon"><Bell /></el-icon>
          </div>
          <div v-if="alerts.length" class="alert-list">
            <article v-for="(alert, index) in sortedAlerts" :key="index" class="alert-row">
              <i class="dot" :class="alert.level === 'red' ? 'text-critical' : 'text-warning'"></i>
              <div>
                <p>{{ alert.text }}</p>
                <span>
                  {{ alert.level === 'red' ? '紧急 · 立即关注' : '预警' }}
                  <template v-if="alert.since">· {{ alert.since }}</template>
                </span>
              </div>
            </article>
          </div>
          <div v-else class="empty-note">
            <strong>{{ overallState === 'green' ? '当前没有告警' : '暂无告警记录' }}</strong>
            {{ overallState === 'green' ? '各院运行状态正常' : '请结合医院状态与数据采集提示判断' }}
          </div>
          <details v-if="metricAlerts.length" class="metric-notes">
            <summary>其他指标参考（{{ metricAlerts.length }} 项）</summary>
            <p v-for="(item, index) in metricAlerts" :key="index">{{ item.text }}</p>
          </details>
        </section>
      </div>

      <div class="section-heading">
        <h2>
          医院运行状态
          <span>
            <AnimatedNumber :value="hospitals.length" />
            家接入
          </span>
        </h2>
        <div class="section-controls">
          <el-input
            v-model="search"
            placeholder="搜索医院"
            :prefix-icon="Search"
            clearable
            aria-label="搜索医院"
            class="hospital-search"
          />
          <div class="segmented" aria-label="医院状态筛选">
            <button
              :class="{ active: !attentionOnly }"
              :aria-pressed="!attentionOnly"
              @click="attentionOnly = false"
            >
              全部医院
            </button>
            <button
              :class="{ active: attentionOnly }"
              :aria-pressed="attentionOnly"
              @click="attentionOnly = true"
            >
              需关注
              <AnimatedNumber :value="attentionCount" />
            </button>
          </div>
        </div>
      </div>
      <div class="hospital-grid">
        <router-link
          v-for="hospital in filteredHospitals"
          :key="hospital.code"
          :to="'/hospital/' + hospital.code"
          class="card hospital-card"
          draggable="false"
        >
          <div class="hospital-heading">
            <span class="hospital-avatar">
              <el-icon><OfficeBuilding /></el-icon>
            </span>
            <div>
              <h3>{{ hospital.name }}</h3>
              <span class="hospital-code">影像同步链路</span>
            </div>
            <StatusBadge
              :state="hospitalBadge(hospital).state"
              :label="hospital.onboarded === false ? '未接入' : hospitalBadge(hospital).label"
            />
          </div>
          <!-- 两行两列：左列同步/积压双灯上下对齐，右列今日/累计同步量上下对齐 -->
          <div class="hospital-lights">
            <span
              class="light-chip"
              title="失败明细无失败项且主程序正在运行，即为正常"
            >
              <i
                class="dot"
                :style="{ background: LIGHT_COLORS[hospitalState(hospital)] || LIGHT_COLORS.grey }"
              ></i>
              {{ '同步：' + (LIGHT_LABELS[hospitalState(hospital)] || '未知') }}
            </span>
            <span
              class="light-chip volume-chip"
              :title="hospital.todayGb == null ? '当日数据尚未建立（部署首个整点重算后可用）' : '今日同步数据量（当日推进且未失败的文件字节，整点重算最多滞后一小时）'"
            >
              今日同步
              <b><AnimatedNumber :value="fmtGb(hospital.todayGb)" /></b>
            </span>
            <span
              class="light-chip"
              title="积压灯按最老在途检查的滞留时长分级：≤8 小时正常（少量积压属正常吞吐不算异常）、超 8 小时预警、超 24 小时严重"
            >
              <i
                class="dot"
                :style="{ background: LIGHT_COLORS[hospital.backlog] || LIGHT_COLORS.grey }"
              ></i>
              {{ '积压：' + (LIGHT_LABELS[hospital.backlog] || '未知') }}
            </span>
            <span
              class="light-chip volume-chip"
              :title="hospital.totalTb == null ? '累计基线尚未结算（部署首个结算日后可用）' : '累计同步量：影子期≈已扫描数据量，切换后≈落盘占用'"
            >
              累计同步
              <b><AnimatedNumber :value="fmtTb(hospital.totalTb)" /></b>
            </span>
          </div>
          <dl class="hospital-metrics">
            <div>
              <dt>近 24h 新增</dt>
              <dd><AnimatedNumber :value="fmtNum(hospital.newJobs24h)" /></dd>
            </div>
            <div>
              <dt>执行中</dt>
              <dd><AnimatedNumber :value="fmtNum(hospital.executing)" /></dd>
            </div>
            <div>
              <dt>累计成功</dt>
              <dd><AnimatedNumber :value="fmtNum(hospital.success)" /></dd>
            </div>
          </dl>
          <div class="hospital-detail">
            <span>
              失败文件
              <b :class="{ 'text-critical': hospital.failedFiles > 0 }">
                <AnimatedNumber :value="fmtNum(hospital.failedFiles)" />
              </b>
            </span>
            <span>
              最老积压
              <b><AnimatedNumber :value="durationHours(hospital.oldestPendingHours)" /></b>
            </span>
          </div>
          <div class="hospital-trend">
            <div class="spark">
              <EChart v-if="hospital.backlogSpark?.length" :option="sparkOpts[hospital.code]" :height="44" />
              <span v-else class="caption">暂无趋势</span>
            </div>
            <span class="caption">7 天积压</span>
          </div>
          <div class="hospital-footer">
            <span>
              <el-icon><Clock /></el-icon>
              {{ scanText(hospital.lastScanMinutesAgo) }}
            </span>
            <span class="detail-link">
              查看详情
              <el-icon><ArrowRight /></el-icon>
            </span>
          </div>
        </router-link>
      </div>
      <div v-if="!filteredHospitals.length" class="card empty-note">
        <strong>没有符合条件的医院</strong>
        试试其他名称或切换“全部医院”
      </div>
    </template>
  </div>
</template>

<script setup>
import { computed, ref } from 'vue'
import {
  Loading,
  CircleCheck,
  Warning,
  DocumentChecked,
  Coin,
  ArrowRight,
  OfficeBuilding,
  Search,
  Bell,
  Clock,
} from '@element-plus/icons-vue'
import { api, usePoll, fmtNum, PAGE_POLL_MS } from '../api'
import { store } from '../store'
import { LIGHT_COLORS, LIGHT_LABELS } from '../theme'
import { sparkOption, backlogOption } from '../lib/charts'
import { runtimeState, hospitalState as getHospitalState, hospitalBadge as getHospitalBadge, aggregateBacklog, percentText, durationHours, storageState } from '../lib/metrics'
import EChart from '../components/EChart.vue'
import PageHeader from '../components/PageHeader.vue'
import AnimatedNumber from '../components/AnimatedNumber.vue'
import DataState from '../components/DataState.vue'
import StatusBadge from '../components/StatusBadge.vue'
import UsageMeter from '../components/UsageMeter.vue'

const { data, error, loading } = usePoll(
  () => api('/api/overview'),
  PAGE_POLL_MS,
)
const kpi = computed(() => data.value?.kpi)
const hospitals = computed(() => data.value?.hospitals || [])
const mainServiceState = computed(() => data.value?.mainServiceState)
const hospitalState = (hospital) => getHospitalState(hospital, mainServiceState.value)
const hospitalBadge = (hospital) => getHospitalBadge(hospital, mainServiceState.value)
const isRuntimeAlert = (alert) => alert.kind === 'failure' || alert.kind === 'service'
const alerts = computed(() => (data.value?.alerts || []).filter(isRuntimeAlert))
const metricAlerts = computed(() => (data.value?.alerts || []).filter((alert) => !isRuntimeAlert(alert)))
const sortedAlerts = computed(() =>
  [...alerts.value].sort((a, b) => Number(b.level === 'red') - Number(a.level === 'red')),
)
const activeCount = computed(() => hospitals.value.filter((h) => hospitalState(h) === 'green').length)
// 未接入（onboarded=false 的灰卡）不算"需关注"——那是接入进度，不是运行异常
const attentionCount = computed(
  () => hospitals.value.filter((h) => hospitalState(h) !== 'green' && h.onboarded !== false).length,
)
const overallState = computed(() =>
  error.value ? 'grey' : runtimeState(kpi.value?.failedFiles, mainServiceState.value),
)
const overallTitle = computed(
  () =>
    ({
      green: '同步运行正常',
      yellow: '存在失败项，请查看失败明细',
      red: mainServiceState.value === 'missing' ? '主程序未运行，请检查服务' : '存在失败项，请查看失败明细',
      grey: '运行状态待确认',
    })[overallState.value],
)
const overallDescription = computed(() => {
  if (error.value) return '数据更新失败，当前显示上次快照。'
  if (mainServiceState.value === 'missing') return '未检测到主程序进程，请到服务状态页查看。'
  if (kpi.value?.failedFiles > 0)
    return '失败明细中有 ' + kpi.value.failedFiles + ' 个失败项，涉及 ' +
      hospitals.value.filter((hospital) => hospital.failedFiles > 0).length + ' 家医院。'
  if (overallState.value === 'green') return '失败明细无失败项，主程序正在运行。'
  return '暂未取得完整的失败明细统计或主程序运行状态。'
})
// 今日同步走状态推进口径（download_daily 当日行，作业 lsc 判日、文件级排除
// FAILED，整点重算）：行未建立时 filesToday 为 null（页面显示 —），不再按
// mock/live 区分——两种模式都给真实形态
const dailyAvailable = computed(() => kpi.value?.filesToday != null)
const storageClass = computed(
  () =>
    ({ yellow: 'text-warning', red: 'text-critical' })[
      storageState(kpi.value?.storagePercent, kpi.value?.warnline, kpi.value?.redline)
    ],
)
const storageNote = computed(() => {
  const k = kpi.value
  if (!Number.isFinite(k?.storagePercent) || k.storagePercent < 0) return '探测失败，容量状态未知'
  if (k.storagePercent >= k.redline) return '已达到 ' + k.redline + '% 停摆红线'
  return '距 ' + k.redline + '% 红线 ' + (k.redline - k.storagePercent).toFixed(1) + ' 个百分点'
})
const backlog = computed(() => aggregateBacklog(hospitals.value))
const hasBacklog = computed(() => backlog.value.some((point) => point[1] !== null))
const backlogOpts = computed(() => backlogOption(backlog.value))
const sparkOpts = computed(() =>
  Object.fromEntries(hospitals.value.map((h) => [h.code, sparkOption(h.backlogSpark)])),
)
const search = ref('')
const attentionOnly = ref(false)
// 稳定分区排序：黄/红医院置前，两组各自保持原有相对顺序（Array#sort 稳定）；
// 未接入的灰卡不算需关注，不置前
const filteredHospitals = computed(() => {
  const rank = { red: 2, yellow: 1 }
  return hospitals.value
    .filter(
      (h) =>
        (!attentionOnly.value || (hospitalState(h) !== 'green' && h.onboarded !== false)) &&
        (h.name + ' ' + h.code).toLowerCase().includes(search.value.trim().toLowerCase()),
    )
    .slice()
    .sort((a, b) => (rank[hospitalState(b)] || 0) - (rank[hospitalState(a)] || 0))
})
// 数据位格式：null（书签/基线未建立）显示 —；今日量 GB、累计量统一 TB
const fmtGb = (v) => (v == null ? '—' : v.toFixed(1) + ' GB')
const fmtTb = (v) => (v == null ? '—' : v.toFixed(1) + ' TB')
const scanText = (minutes) =>
  minutes == null || minutes >= 9999 ? '暂无扫描记录' : minutes < 1 ? '刚刚扫描' : minutes + ' 分钟前扫描'
</script>

<style scoped>
.metric-notes {
  margin-top: 12px;
  color: var(--text-secondary);
  font-size: 12px;
}
.metric-notes summary {
  cursor: pointer;
}
.metric-notes p {
  margin: 8px 0;
}
.health-banner {
  display: flex;
  align-items: center;
  gap: 15px;
  background: var(--surface);
  border: 1px solid var(--hairline);
  border-left: 3px solid var(--warning);
  border-radius: 12px;
  padding: 18px 23px;
  margin-bottom: 22px;
}
.health-green {
  border-left-color: var(--good);
}
.health-red {
  border-left-color: var(--critical);
}
.health-grey {
  border-left-color: var(--text-muted);
}
.health-icon {
  display: grid;
  place-items: center;
  width: 42px;
  height: 42px;
  border-radius: 12px;
  font-size: 23px;
  color: var(--warning);
  background: var(--warning-soft);
  flex: none;
}
.health-green .health-icon {
  color: var(--good);
  background: var(--good-soft);
}
.health-red .health-icon {
  color: var(--critical);
  background: var(--critical-soft);
}
.health-grey .health-icon {
  color: var(--text-muted);
  background: var(--surface-soft);
}
.health-copy h2 {
  font-size: 14px;
  font-weight: 600;
  margin: 0;
}
.health-copy p {
  margin: 6px 0 0;
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.7;
}
.health-summary {
  display: flex;
  margin-left: auto;
  gap: 27px;
  flex: none;
}
.health-summary > span {
  display: flex;
  flex-direction: column;
  gap: 5px;
  color: var(--text-muted);
  font-size: 10px;
  text-align: center;
}
.health-summary b {
  font-size: 22px;
  font-weight: 500;
  color: var(--text-primary);
  line-height: 1;
}
.overview-kpis {
  grid-template-columns: repeat(5, minmax(0, 1fr));
}
.kpi-tile {
  padding: 18px 20px;
}
.metric-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  margin-bottom: 12px;
}
.metric-icon {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  font-size: 16px;
}
.blue {
  color: var(--accent);
  background: var(--accent-soft);
}
.green {
  color: var(--good);
  background: var(--good-soft);
}
.red {
  color: var(--critical);
  background: var(--critical-soft);
}
.amber {
  color: var(--warning);
  background: var(--warning-soft);
}
.kpi-note .dot {
  width: 5px;
  height: 5px;
  margin-right: 5px;
}
.storage-kpi .usage-meter {
  margin-top: 12px;
}
.storage-kpi .kpi-note {
  font-size: 10px;
}
.overview-middle {
  display: grid;
  grid-template-columns: minmax(0, 1.55fr) minmax(300px, 1fr);
  gap: 20px;
}
.chart-legend {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 10px;
  color: var(--text-secondary);
}
.chart-legend .dot {
  color: var(--accent);
}
.alert-count {
  margin-left: 7px;
  border-radius: 5px;
  padding: 2px 6px;
  font-size: 11px;
  color: var(--warning);
  background: var(--warning-soft);
}
.muted-icon {
  color: var(--text-muted);
  font-size: 18px;
}
.alerts-card .card-heading {
  margin-bottom: 13px;
}
/* 定高恰好三行（62px × 3，含分隔线）：更多滚动、不足留白，模块高度恒定 */
.alert-list {
  height: 186px;
  overflow-y: auto;
  scrollbar-width: thin;
}
.alert-row {
  display: flex;
  gap: 10px;
  align-items: center;
  height: 62px;
  flex: none;
  border-bottom: 1px solid var(--hairline);
}
.alert-row:last-child {
  border: 0;
}
.alert-row > .dot {
  width: 6px;
  height: 6px;
  flex: none;
}
.alert-row > div {
  flex: 1;
  min-width: 0;
}
.alert-row p {
  margin: 0;
  font-size: 11px;
  line-height: 1.7;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.alert-row span {
  display: block;
  margin-top: 4px;
  font-size: 10px;
  color: var(--text-muted);
}
.hospital-search {
  width: 168px;
}
.hospital-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 18px;
}
.hospital-card {
  display: block;
  color: var(--text-primary);
  /* 卡片是 <a>，默认可被原生拖拽：长按触发拖拽会话一旦滞留，整页点击全部失效
     只能刷新——禁掉原生拖拽与长按选词，双保险（配合模板 draggable="false"） */
  -webkit-user-drag: none;
  user-select: none;
  transition:
    transform 0.2s,
    box-shadow 0.2s,
    border-color 0.2s;
}
.hospital-card:hover {
  transform: translateY(-3px);
  box-shadow: 0 7px 22px #304b7012;
  border-color: color-mix(in srgb, var(--accent) 35%, var(--hairline));
}
.hospital-heading {
  display: flex;
  align-items: center;
  gap: 10px;
}
.hospital-avatar {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  font-size: 20px;
  color: var(--accent);
  background: var(--accent-soft);
  border-radius: 10px;
}
.hospital-heading h3 {
  font-size: 14px;
  margin: 0 0 3px;
}
.hospital-code {
  font-size: 9px;
  letter-spacing: 1px;
  color: var(--text-muted);
}
.hospital-heading :deep(.status-badge) {
  margin-left: auto;
  font-size: 10px;
  padding: 4px 7px;
}
.hospital-lights {
  display: grid;
  /* 两行两列：第一行同步+今日同步，第二行积压+累计同步，左右列各自对齐 */
  grid-template-columns: repeat(2, minmax(0, 1fr));
  margin: 20px 0;
  gap: 7px 6px;
  background: var(--surface-soft);
  padding: 10px;
  border-radius: 7px;
}
/* 左列同步/积压两灯（圆点带色），右列今日同步/累计同步两个数据位 */
.light-chip {
  display: flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  font-size: 10px;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
}
.light-chip .dot {
  width: 5px;
  height: 5px;
  flex: none;
}
.volume-chip {
  color: var(--text-muted);
}
.volume-chip b {
  margin-left: 2px;
  font-weight: 500;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
}
.hospital-metrics {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  margin: 0 0 17px;
  gap: 10px;
}
.hospital-metrics dt {
  color: var(--text-muted);
  font-size: 10px;
  margin-bottom: 8px;
}
.hospital-metrics dd {
  font-size: 22px;
  margin: 0;
  font-variant-numeric: tabular-nums;
  font-weight: 400;
  letter-spacing: -0.5px;
}
.hospital-detail {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 10px;
  color: var(--text-muted);
}
.hospital-detail b {
  font-weight: 400;
  color: var(--text-secondary);
  margin-left: 4px;
}
.hospital-detail b.text-critical {
  color: var(--critical);
}
.hospital-trend {
  display: flex;
  gap: 10px;
  align-items: center;
  margin: 14px 0 10px;
}
.spark {
  flex: 1;
  min-width: 0;
}
.hospital-trend .caption {
  font-size: 9px;
}
.hospital-footer {
  display: flex;
  justify-content: space-between;
  font-size: 10px;
  color: var(--text-muted);
  border-top: 1px solid var(--hairline);
  padding-top: 13px;
}
.hospital-footer span {
  display: flex;
  align-items: center;
  gap: 5px;
}
.detail-link {
  color: var(--accent);
}
@media (max-width: 1300px) {
  .hospital-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .overview-kpis {
    gap: 12px;
  }
  .kpi-tile {
    padding: 16px;
  }
  .kpi-value {
    font-size: 26px;
  }
  .kpi-value small {
    font-size: 11px;
  }
  .health-summary {
    gap: 18px;
  }
  .health-copy p {
    max-width: 350px;
  }
}
@media (max-width: 1000px) {
  .overview-kpis {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
  .overview-middle {
    grid-template-columns: 1fr;
  }
  .health-summary {
    display: none;
  }
}
@media (max-width: 640px) {
  .overview-kpis {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .storage-kpi {
    grid-column: span 2;
  }
  .hospital-grid {
    grid-template-columns: 1fr;
  }
  .health-banner {
    padding: 15px;
    align-items: flex-start;
  }
  .health-copy h2 {
    line-height: 1.7;
  }
  .health-icon {
    width: 32px;
    height: 32px;
    font-size: 19px;
  }
  .section-controls {
    width: 100%;
  }
  .hospital-search {
    flex: 1;
    min-width: 110px;
  }
  .hospital-metrics dd {
    font-size: 24px;
  }
}
</style>
