<template>
  <div class="page">
    <PageHeader
      eyebrow="WORKSPACE / SERVICES"
      title="服务状态"
      description="从主服务、外部依赖到主机资源，检查同步链路的运行基础。"
      :updated-at="data?.generatedAt || lastUpdated"
    />
    <div v-if="data?.mode === 'mock'" class="note-bar">
      演示模式 · 主服务、依赖与主机指标为示例；主服务与监控的累计运行均为演示值，监控本次运行来自本进程 JVM。
    </div>
    <DataState :error="error" :warnings="data?.warnings" :loading="loading" :has-data="!!data" />
    <div v-if="data?.note" class="note-bar">{{ data.note }}</div>
    <template v-if="data">
      <div class="service-top">
        <section class="card process-card">
          <div class="card-heading">
            <div class="service-identity">
              <span class="service-icon">
                <el-icon><Monitor /></el-icon>
              </span>
              <div>
                <h3>影像同步主服务</h3>
                <p>MAIN SYNC SERVICE</p>
              </div>
            </div>
            <StatusBadge :state="svcState.state" :label="svcState.label" />
          </div>
          <template v-if="data.service?.state === 'running'">
            <div class="uptime-label">{{ hasSvcCumulative ? '累计运行（含历史轮次）' : '已连续运行' }}</div>
            <div class="service-uptime">
              <AnimatedNumber
                :value="fmtDur(hasSvcCumulative ? data.service.cumulativeUptimeSeconds : data.service.uptimeSeconds)"
              />
            </div>
            <div v-if="hasSvcCumulative" class="service-run-detail">
              本次运行 <b>{{ fmtDur(data.service.uptimeSeconds) }}</b> · 跨服务重启持续累加，停机时段不计
              <span v-if="data.service.cumulativeSince">（自 {{ data.service.cumulativeSince }} 起记录）</span>
            </div>
            <dl class="process-metrics">
              <div>
                <dt>进程 PID</dt>
                <dd><AnimatedNumber :value="data.service.pid" /></dd>
              </div>
              <div>
                <dt>CPU 占用</dt>
                <dd :style="{ color: svcCpuInk }">
                  <AnimatedNumber :value="metricText(data.service.cpuPercent, 1)" />
                  <small>%</small>
                </dd>
              </div>
              <div>
                <dt>常驻内存</dt>
                <dd>
                  <AnimatedNumber :value="metricText(data.service.rssGb, 2)" />
                  <small>GB</small>
                </dd>
              </div>
              <div>
                <dt>线程数</dt>
                <dd><AnimatedNumber :value="fmtNum(data.service.threads)" /></dd>
              </div>
            </dl>
            <details v-if="data.mode === 'live' && data.service.cmdline" class="command-line">
              <summary>查看实际进程命令（已脱敏）</summary>
              <code>{{ data.service.cmdline }}</code>
            </details>
            <p class="kpi-note">
              {{
                data.mode === 'mock'
                  ? '演示模式不提供虚构启动命令；实际部署参数仅以服务器正在运行的进程为准。'
                  : '数据来自同机 Linux /proc；进程 CPU 按单核 100% 统计，多线程可超过 100%。命令仅作脱敏后的进程信息展示，不是启动操作指引。'
              }}
            </p>
          </template>
          <div v-else class="process-empty">
            <strong>{{ svcState.label }}</strong>
            <div v-if="hasSvcCumulative" class="service-run-detail">
              停止前累计运行 <b>{{ fmtDur(data.service.cumulativeUptimeSeconds) }}</b>
              <span v-if="data.service.cumulativeSince">（自 {{ data.service.cumulativeSince }} 起记录）</span>
              ——停机时段不计，再启动继续累加
            </div>
            <p v-if="data.service?.state === 'missing'">
              未发现匹配「{{ data.service.pattern }}」的进程，请优先检查服务是否停止。
            </p>
            <p v-else-if="data.service">
              进程信息不可读，可能存在权限或用户隔离限制，当前无法判断主服务状态。
            </p>
            <p v-else>
              尚未配置主服务进程探测。设置 SYNC_MONITOR_SERVICE_PATTERN
              后重启生效；仅支持监控与主服务同机部署。可结合各院扫描心跳判断链路活动。
            </p>
          </div>
        </section>
        <section class="card self-card">
          <div class="card-heading">
            <div class="service-identity">
              <span class="service-icon">
                <el-icon><Odometer /></el-icon>
              </span>
              <div>
                <h3>监控服务</h3>
                <p>SYNC MONITOR</p>
              </div>
            </div>
            <StatusBadge :state="selfState.state" :label="selfState.label" />
          </div>
          <div class="kpi-label">{{ hasCumulative ? '累计运行' : '已连续运行' }}</div>
          <div class="self-uptime">
            <AnimatedNumber
              :value="hasCumulative ? fmtDur(data.self.cumulativeUptimeSeconds) : fmtDur(data.self?.uptimeSeconds)"
            />
          </div>
          <div class="self-details">
            <span v-if="hasCumulative">
              本次运行
              <b>{{ fmtDur(data.self.uptimeSeconds) }}</b>
            </span>
            <span>
              数据模式
              <b>{{ data.mode === 'live' ? '实时数据' : data.mode === 'mock' ? '演示数据' : '未知' }}</b>
            </span>
            <span>
              运行环境
              <b>{{ data.self?.javaVersion || '—' }}</b>
            </span>
            <span>
              更新周期
              <b>{{ store.meta?.snapshotMinutes || 5 }} 分钟快照</b>
            </span>
          </div>
          <p class="kpi-note self-note">
            <el-icon><InfoFilled /></el-icon>
            {{ selfNote }}
          </p>
        </section>
      </div>

      <div class="section-heading">
        <h2>
          外部依赖
          <span>{{ data.mode === 'mock' ? '演示状态' : '实时连接探测' }}</span>
        </h2>
        <span class="caption">数据库连接与存储集群状态</span>
      </div>
      <div class="dependency-grid">
        <article v-for="dependency in data.deps" :key="dependency.name" class="card dependency-card">
          <span class="dependency-icon">
            <el-icon><Connection /></el-icon>
          </span>
          <div>
            <h3>{{ dependency.name }}</h3>
            <p>{{ dependency.detail || '暂未提供探测详情' }}</p>
          </div>
          <StatusBadge
            :state="stale ? 'grey' : DEP_STATES[dependency.state] || 'grey'"
            :label="
              stale
                ? '状态待确认'
                : (data.mode === 'mock' ? '演示 · ' : '') + (DEP_LABELS[dependency.state] || '未知')
            "
          />
        </article>
      </div>
      <p class="dependency-note">医院 FTP 链路由扫描心跳与 FTP 停靠状态间接反映，请结合总览查看。</p>

      <div class="section-heading">
        <h2>
          主机资源
          <span v-if="data.host">{{ data.host.os }}</span>
        </h2>
        <span v-if="data.host" class="caption">
          主机已开机
          <template v-if="data.host.uptimeDays != null">
            <AnimatedNumber :value="metricText(data.host.uptimeDays, 1)" />
            天
          </template>
          <template v-else>{{ data.mode === 'mock' ? '未知（演示）' : '未知' }}</template>
        </span>
      </div>
      <template v-if="data.host">
        <div class="grid-2">
          <section class="card resource-card">
            <div class="card-heading">
              <h3>CPU 使用率</h3>
              <span class="soft-tag">
                <AnimatedNumber :value="data.host.cpuCores" />
                核
              </span>
            </div>
            <div class="resource-reading">
              <b :class="resourceClass(data.host.cpuPercent)">
                <AnimatedNumber :value="metricText(data.host.cpuPercent, 1)" />
                <small>%</small>
              </b>
              <span class="caption">{{ resourceLabel(data.host.cpuPercent) }}</span>
            </div>
            <UsageMeter
              :value="data.host.cpuPercent"
              :thresholds="false"
              :color="barInk(data.host.cpuPercent)"
              label="CPU 使用率"
            />
            <div class="resource-footer">
              <span>
                系统负载
                <small>1 / 5 / 15 分钟</small>
              </span>
              <b>
                <AnimatedNumber :value="metricText(data.host.load1, 2)" />
                <i>/</i>
                <AnimatedNumber :value="metricText(data.host.load5, 2)" />
                <i>/</i>
                <AnimatedNumber :value="metricText(data.host.load15, 2)" />
              </b>
            </div>
          </section>
          <section class="card resource-card">
            <div class="card-heading">
              <h3>内存使用率</h3>
              <span class="soft-tag">
                共
                <AnimatedNumber :value="metricText(data.host.memTotalGb, 1)" />
                GB
              </span>
            </div>
            <div class="resource-reading">
              <b :class="resourceClass(data.host.memPercent)">
                <AnimatedNumber :value="metricText(data.host.memPercent, 1)" />
                <small>%</small>
              </b>
              <span class="caption">
                已用
                <AnimatedNumber :value="metricText(data.host.memUsedGb, 1)" />
                GB
              </span>
            </div>
            <UsageMeter
              :value="data.host.memPercent"
              :thresholds="false"
              :color="barInk(data.host.memPercent)"
              label="内存使用率"
            />
            <div class="resource-footer">
              <span>Swap 使用</span>
              <b>
                <AnimatedNumber :value="metricText(data.host.swapUsedGb, 1)" />
                <i>/</i>
                <AnimatedNumber :value="metricText(data.host.swapTotalGb, 1)" />
                GB
              </b>
            </div>
          </section>
        </div>
        <section class="card io-card section-gap">
          <div class="card-heading">
            <div>
              <h3>磁盘与网络吞吐</h3>
              <p>物理盘与网卡的聚合瞬时值 · 500 ms 采样窗</p>
            </div>
            <span class="soft-tag">MB/s</span>
          </div>
          <div class="io-grid">
            <div v-for="item in ioMetrics" :key="item.label" class="io-metric">
              <span class="io-icon" :class="{ teal: item.network }">
                <el-icon>
                  <Bottom v-if="item.input" />
                  <Top v-else />
                </el-icon>
              </span>
              <div>
                <span>{{ item.label }}</span>
                <b>
                  <AnimatedNumber :value="item.value == null ? '—' : item.value.toFixed(1)" />
                  <small>MB/s</small>
                </b>
              </div>
            </div>
          </div>
        </section>
        <section class="card io-card section-gap">
          <div class="card-heading">
            <div>
              <h3>吞吐趋势</h3>
              <p>整机口径 · 10 秒采样 · 默认近一周，滚轮缩放自适应粒度与单位</p>
            </div>
            <span class="soft-tag">滚轮缩放 · 拖拽平移</span>
          </div>
          <EChart
            ref="trendChart"
            class="trend-zoomable"
            :option="trendOption"
            :height="388"
            :empty="!trendReady"
            empty-title="暂无吞吐采样"
            empty-description="采样进行中，首批趋势约 10 分钟后显示（10 秒采样精度）"
            @wheel.capture="onTrendWheel"
            @datazoom="onTrendZoom"
          />
        </section>
        <p class="dependency-note">
          主机资源色彩仅供参考：60% 起提示关注，85% 起提示高占用，未接入告警规则。
        </p>
      </template>
      <div v-else class="card empty-note">
        <strong>主机资源暂不可用</strong>
        当前环境不支持或未完成主机资源采集
      </div>
    </template>
  </div>
</template>

<script setup>
import { computed, ref, watch, onMounted, onUnmounted } from 'vue'
import { Monitor, Odometer, Connection, InfoFilled, Top, Bottom } from '@element-plus/icons-vue'
import { api, usePoll, fmtNum, PAGE_POLL_MS } from '../api'
import { store } from '../store'
import { STATUS, BAR_FILL } from '../theme'
import { responseIsFresh } from '../lib/metrics'
import {
  TIER_SAMPLE_MS,
  remapWindowOnRefresh,
  throughputOption as buildThroughputOption,
  selectThroughputTier,
  throughputMinSpan,
  throughputTimeLabel,
  throughputUnit,
  wheelZoomWindow,
  zoomOutBeyondTier,
} from '../lib/charts'
import PageHeader from '../components/PageHeader.vue'
import AnimatedNumber from '../components/AnimatedNumber.vue'
import DataState from '../components/DataState.vue'
import StatusBadge from '../components/StatusBadge.vue'
import UsageMeter from '../components/UsageMeter.vue'
import EChart from '../components/EChart.vue'

const { data, error, loading, lastUpdated } = usePoll(
  () => api('/api/system'),
  PAGE_POLL_MS,
)
const clock = ref(Date.now())
let clockTimer
onMounted(() => {
  clockTimer = setInterval(() => {
    clock.value = Date.now()
  }, 5000)
})
onUnmounted(() => clearInterval(clockTimer))
const stale = computed(
  () =>
    !!error.value ||
    !responseIsFresh(lastUpdated.value, Math.max(clock.value, Date.now())),
)
const selfState = computed(() =>
  error.value
    ? { state: 'red', label: '连接失败' }
    : stale.value || !data.value?.self
      ? { state: 'grey', label: '状态待确认' }
      : { state: 'green', label: '运行中' },
)
const DEP_STATES = { up: 'green', warn: 'yellow', down: 'red', off: 'grey' }
const DEP_LABELS = { up: '正常', warn: '降级', down: '不可用', off: '未启用' }
// 累计运行（跨重启/换包累加，自身趋势库 monitor_runtime 检查点）可用时主数字换累计、
// 本次降为明细行；不可用（趋势库未就绪/读取失败，或无库的 mock 旧形态）保持本次口径
const hasCumulative = computed(() => data.value?.self?.cumulativeUptimeSeconds != null)
// 主服务同理（service_runtime 检查点，20260930）：跨服务重启累加、停机不计；
// 停止态显示停止前冻结的累计，再启动继续往上加
const hasSvcCumulative = computed(() => data.value?.service?.cumulativeUptimeSeconds != null)
const selfNote = computed(() => {
  const self = data.value?.self
  if (self?.cumulativeUptimeSeconds == null)
    return '状态依据最近一次接口响应；连接失败或响应过期时不会保持绿色。运行时长来自本进程 JVM。'
  const since = self.cumulativeSince ? '（自 ' + self.cumulativeSince + ' 起记录）' : ''
  return (
    '状态依据最近一次接口响应；累计运行跨重启/换包持续累加、停机时段不计入' +
    since +
    '，换包不清零；本次为当前进程运行时长。'
  )
})
const svcState = computed(() => {
  if (stale.value) return { state: 'grey', label: '状态待确认' }
  const service = data.value?.service
  if (!service) return { state: 'grey', label: '探测未启用' }
  if (service.state === 'running')
    return {
      state: data.value.mode === 'mock' ? 'grey' : 'green',
      label: data.value.mode === 'mock' ? '演示 · 运行中' : '运行中',
    }
  if (service.state === 'missing') return { state: 'red', label: '未发现进程' }
  return { state: 'grey', label: '无法探测' }
})
const svcCpuInk = computed(() =>
  data.value?.service?.cpuPercent >= 400
    ? STATUS.critical
    : data.value?.service?.cpuPercent >= 200
      ? STATUS.warning
      : undefined,
)
const resourceClass = (value) => (value >= 85 ? 'text-critical' : value >= 60 ? 'text-warning' : '')
const resourceLabel = (value) =>
  !Number.isFinite(value) ? '采集不可用' : value >= 85 ? '资源占用较高' : value >= 60 ? '建议持续关注' : '资源余量充足'
const metricText = (value, digits) => Number.isFinite(value) && value >= 0 ? value.toFixed(digits) : '—'
const barInk = (value) => (value >= 85 ? STATUS.critical : value >= 60 ? STATUS.warning : BAR_FILL())
const ioMetrics = computed(() => {
  const host = data.value?.host
  return [
    { label: '磁盘读取', value: host?.diskReadMbPerSec, input: true },
    { label: '磁盘写入', value: host?.diskWriteMbPerSec },
    { label: '网络接收', value: host?.netRxMbPerSec, network: true, input: true },
    { label: '网络发送', value: host?.netTxMbPerSec, network: true },
  ]
})
const fmtDur = (seconds) => {
  if (seconds == null || seconds < 0) return '—'
  if (seconds < 60) return Math.round(seconds) + ' 秒'
  if (seconds < 3600) return Math.floor(seconds / 60) + ' 分钟'
  if (seconds < 86400)
    return Math.floor(seconds / 3600) + ' 小时 ' + Math.floor((seconds % 3600) / 60) + ' 分'
  return Math.floor(seconds / 86400) + ' 天 ' + Math.floor((seconds % 86400) / 3600) + ' 小时'
}

// ---- 吞吐趋势（2026-09-22 夜窗实验）：10 分钟轮询整包三档载荷，缩放换档纯前端零请求 ----
const { data: trendData } = usePoll(() => api('/api/throughput'), 600_000)
const TIER_ORDER = ['raw', 'minute', 'hour']
// 初档 minute：就绪判据（首个 ≥2 点的档）库内最快 ~2 分钟出点，但页面可见还受
// 10 分钟预热节奏（refresh-ms）闸住——新部署约 10 分钟出头趋势卡才出首批点，
// 空态文案按此口径；此前绑 hour 档第 2 个小时桶要等跨整点，空占位近一小时
const trendTier = ref('minute')
// 当前缩放窗（对当前档数据范围的百分比）；null = 未缩放全览
const trendZoomPct = ref(null)
// 可见跨度（毫秒）：驱动选档与时间标签形态；null = 未缩放，取当前档全跨度
const trendSpanMs = ref(null)
let trendZoomTimer = null

const tierPoints = (name) => trendData.value?.tiers?.[name]?.points
const tierFullSpan = (name) => {
  const points = tierPoints(name)
  return points && points.length > 1 ? points[points.length - 1][0] - points[0][0] : 0
}
const trendSeries = computed(() => {
  const points = tierPoints(trendTier.value)
  if (!points || points.length < 2) return null
  return {
    diskRead: points.map((p) => [p[0], p[3]]),
    diskWrite: points.map((p) => [p[0], p[4]]),
    netRx: points.map((p) => [p[0], p[1]]),
    netTx: points.map((p) => [p[0], p[2]]),
  }
})
const trendReady = computed(() => !!trendSeries.value)
const trendUnit = computed(() => {
  const series = trendSeries.value
  if (!series) return throughputUnit(0)
  let max = 0
  for (const key of ['diskRead', 'diskWrite', 'netRx', 'netTx']) {
    for (const point of series[key]) {
      if (point[1] > max) max = point[1]
    }
  }
  return throughputUnit(max)
})
const trendOption = computed(() => {
  const series = trendSeries.value
  if (!series) return null
  return buildThroughputOption(
    series,
    trendUnit.value,
    throughputTimeLabel(trendSpanMs.value ?? tierFullSpan(trendTier.value)),
    trendZoomPct.value,
    // 可见窗下限随档位：raw/minute 到 10 分钟即停、hour 档 12 小时（老区间只有小时
    // 粒度，再放大会分钟刻度配小时数据）；到界后 ECharts 原生不发事件，滑动无效
    throughputMinSpan(trendTier.value),
  )
})

/** 阈值选档 + 覆盖兜底：可见窗超出细档数据范围时落到能覆盖的粗档；都不覆盖留阈值档 */
const pickTrendTier = (visibleStart, visibleEnd, visibleSpan) => {
  const want = selectThroughputTier(visibleSpan)
  const covers = (name) => {
    const points = tierPoints(name)
    return (
      points &&
      points.length > 1 &&
      visibleStart >= points[0][0] &&
      visibleEnd <= points[points.length - 1][0]
    )
  }
  for (let i = TIER_ORDER.indexOf(want); i < TIER_ORDER.length; i++) {
    if (covers(TIER_ORDER[i])) return TIER_ORDER[i]
  }
  return want
}

/** 默认进近一周：数据首次就绪即定格 7 天窗（覆盖兜底选最细可用档，满 14 天数据时
 *  为 minute 档），此后只随用户缩放变化。就绪判据=minute 档 ≥2 点（hour 档的第 2
 *  个小时桶要等跨整点，新部署会白等近一小时）；数据不足 7 天时窗钳到全量，标签
 *  跨度按钳制后的实际可见窗记，不虚记 7 天（否则几小时数据配 {MM}-{dd} 标签，
 *  同一天内看不出小时） */
const DEFAULT_TREND_SPAN_MS = 7 * 86_400_000
let trendViewInitiated = false
const initTrendView = () => {
  const ready = tierPoints('minute')
  if (!ready || ready.length < 2) return
  const end = ready[ready.length - 1][0]
  const start = end - DEFAULT_TREND_SPAN_MS
  const tier = pickTrendTier(start, end, DEFAULT_TREND_SPAN_MS)
  const points = tierPoints(tier)
  if (!points || points.length < 2) return
  const first = points[0][0]
  const extent = points[points.length - 1][0] - first
  if (extent <= 0) return
  const pct = (t) => Math.min(100, Math.max(0, ((t - first) / extent) * 100))
  trendZoomPct.value = { start: pct(start), end: pct(end) }
  trendTier.value = tier
  const visibleStart = Math.max(start, first)
  const visibleEnd = Math.min(end, points[points.length - 1][0])
  trendSpanMs.value = Math.max(60_000, visibleEnd - visibleStart)
}
// pre 时机：首轮渲染前落好窗位，首帧即近一周，不闪全量视图
watch(trendReady, (ready) => {
  if (ready && !trendViewInitiated) {
    trendViewInitiated = true
    initTrendView()
  }
})

// 轮询出新数据：当前窗按各档数据范围重映射（纯函数，规则见 charts.js）——窗口
// 百分比锚在数据范围上，数据前缘前移会带着静止页面的窗口一起滑，深缩放的
// 历史窗挂机一晚能滑走数小时；贴尾窗（含默认近一周）保持尾随滚动不受影响。
// 当前档装不下历史窗时（raw 24h 头部滚出而 minute 仍保存）直接换粗档保位，
// 不先平移/裁剪再换档——那会把正在看的历史时段挪走
const tierRanges = (payload) => {
  const ranges = {}
  for (const name of TIER_ORDER) {
    const points = payload?.tiers?.[name]?.points
    if (points && points.length > 1) ranges[name] = [points[0][0], points[points.length - 1][0]]
  }
  return ranges
}
watch(trendData, (next, prev) => {
  if (!trendViewInitiated) return
  const pct = trendZoomPct.value
  if (!pct) return
  const remapped = remapWindowOnRefresh(
    tierRanges(prev),
    tierRanges(next),
    trendTier.value,
    pct,
    2 * TIER_SAMPLE_MS[trendTier.value],
  )
  if (!remapped) return
  if (remapped.tier !== trendTier.value) trendTier.value = remapped.tier
  trendZoomPct.value = { start: remapped.start, end: remapped.end }
  // setOption 换窗不发 datazoom 事件，跨度须显式刷新（贴尾跟随/绝对锚定都不变
  // 跨度，只有窗头被保留期滚出削掉时会收窄）
  const window = visibleWindow(remapped.start, remapped.end)
  if (window) trendSpanMs.value = Math.max(60_000, window.endMs - window.startMs)
  applyTrendZoom(remapped.start, remapped.end)
})

/** 百分比窗 → 绝对毫秒窗（按当前档数据范围解读事件载荷） */
const visibleWindow = (start, end) => {
  const points = tierPoints(trendTier.value)
  if (!points || points.length < 2) return null
  const first = points[0][0]
  const extent = points[points.length - 1][0] - first
  if (extent <= 0) return null
  return { startMs: first + (extent * start) / 100, endMs: first + (extent * end) / 100 }
}

const applyTrendZoom = (start, end) => {
  const window = visibleWindow(start, end)
  if (!window) return
  const visibleSpan = Math.max(60_000, window.endMs - window.startMs)
  const next = pickTrendTier(window.startMs, window.endMs, visibleSpan)
  if (next === trendTier.value) return
  // 换档：绝对可见窗按新档范围重映射成百分比，防跳变与回环（跨度阈值 12h/14d
  // 处切换，窗口始终远大于档位下限，无需再设保底宽度）
  const nextPoints = tierPoints(next)
  if (!nextPoints || nextPoints.length < 2) return
  const nextFirst = nextPoints[0][0]
  const nextExtent = Math.max(1, nextPoints[nextPoints.length - 1][0] - nextFirst)
  const pct = (t) => Math.min(100, Math.max(0, ((t - nextFirst) / nextExtent) * 100))
  trendZoomPct.value = { start: pct(window.startMs), end: pct(window.endMs) }
  trendTier.value = next
}

const onTrendZoom = (payload) => {
  const batch = payload?.batch?.[0] || payload || {}
  const start = Number.isFinite(+batch.start) ? +batch.start : 0
  const end = Number.isFinite(+batch.end) ? +batch.end : 100
  // 活窗实时回写：option 重建（标签形态/单位变化、轮询刷新）时携带的就是当前
  // 真实窗口。此前只在换档帧更新、其余重建带陈旧百分比把视图弹回旧位置——
  // 「放大播放动画后突然弹回」即此
  trendZoomPct.value = { start, end }
  const window = visibleWindow(start, end)
  if (window) trendSpanMs.value = Math.max(60_000, window.endMs - window.startMs)
  // 换档判定去抖 200ms：只负责选档与重映射，窗位如上始终实时跟踪
  clearTimeout(trendZoomTimer)
  trendZoomTimer = setTimeout(() => applyTrendZoom(start, end), 200)
}

const trendChart = ref(null)

/** 光标像素 → 时间毫秒 → 当前档百分比锚点（convertFromPixel 失败退窗中心锚）。
 *  单轴换算（{xAxisIndex:0}）收横向像素标量——传 [x,y] 数组返回 NaN，锚点恒退
 *  窗中心（438128b 光标锚从未真正生效即此）；要二维须用 {gridIndex:0} 再取 [0] */
const wheelAnchorPct = (instance, e, first, extent) => {
  try {
    const rect = e.currentTarget.getBoundingClientRect()
    const ms = instance.convertFromPixel({ xAxisIndex: 0 }, e.clientX - rect.left)
    if (Number.isFinite(ms)) return ((ms - first) / extent) * 100
  } catch {
    /* 掉到窗中心锚 */
  }
  const win = trendZoomPct.value || { start: 0, end: 100 }
  return (win.start + win.end) / 2
}

// 滚轮缩放接管（ECharts 原生关闭）：其 minSpan 钳制锚 start 边、span 不足只把
// end 往右顶——到下限后继续滚动会平移窗口而非无效。自己算窗口时 span 已在下限/
// 全量则返回 null 直接不动，到界是真无效；拖拽平移仍走 ECharts 原生。
// 监听必须挂捕获阶段（模板 @wheel.capture）：zrender 对坐标系内的滚轮先
// stop(e.event)（preventDefault+stopPropagation，控制器参数还硬编码
// zoomOnMouseWheel:true 无视组件配置）——冒泡监听在图上永远收不到事件，只剩
// 两 grid 之间的空白（不在任何坐标系内）能用；捕获先于画布监听执行，再主动
// stopPropagation 让 zrender 车道彻底出局，避免双重处理
const onTrendWheel = (e) => {
  const series = trendSeries.value
  const points = tierPoints(trendTier.value)
  if (!series || !points || points.length < 2) return
  e.preventDefault()
  e.stopPropagation()
  const first = points[0][0]
  const extent = points[points.length - 1][0] - first
  if (!(extent > 0)) return
  const instance = trendChart.value?.getChart?.()
  if (!instance) return
  const win = trendZoomPct.value || { start: 0, end: 100 }
  // 滚轮上（deltaY<0）= 放大：因子<1 缩窗；触控板连续小增量同式平滑。
  // deltaY 单位归一：Chrome/Edge 像素制（一格约 ±100），Firefox 行制（一格 3 行）
  // 不折算会慢 30 倍——按每行 33px 折成像素（页制罕见，按 30 行近似）
  const deltaY =
    e.deltaMode === 1 ? e.deltaY * 33 : e.deltaMode === 2 ? e.deltaY * 900 : e.deltaY
  const factor = Math.exp(deltaY * 0.0015)
  const anchorPct = wheelAnchorPct(instance, e, first, extent)
  const next = wheelZoomWindow(
    win.start,
    win.end,
    factor,
    anchorPct,
    (throughputMinSpan(trendTier.value) / extent) * 100,
  )
  if (!next) {
    // 档内已到全量、仍是缩小诉求：越出当前档续入粗档；换不成（hour 半年已是
    // 全量）= 真到界，不动
    if (factor > 1) escalateTrendZoomOut(factor, anchorPct)
    return
  }
  if (factor > 1 && next.start === 0 && next.end === 100) {
    // 一步张满当前档：先试换粗档（不先 dispatch——dispatch 发 datazoom 事件，
    // 200ms 去抖会按旧档百分比重读窗口，把刚升级的窗冲掉）；换不成必须回落
    // 应用当档 {0,100}，否则最粗档永远差一步到全量
    if (!escalateTrendZoomOut(factor, anchorPct))
      instance.dispatchAction({ type: 'dataZoom', dataZoomIndex: 0, ...next })
    return
  }
  instance.dispatchAction({ type: 'dataZoom', dataZoomIndex: 0, ...next })
}

/** 档内张满后继续缩小：以光标锚为不动点把目标窗径向展开越出当前档（zoomOutBeyondTier
 *  纯函数），按跨度阈值+覆盖兜底选粗档重映射。只改 refs 不 dispatchAction——
 *  option 重建天然携带 dataZoom 百分比（57c001a 教训：dispatch 触发的事件链会
 *  按旧档重读窗口把新窗冲掉）；返回是否换档成功，粗档给不出更宽历史（如 hour
 *  已全量）返回 false 由调用方决定是否回落应用当档已算出的窗口 */
const escalateTrendZoomOut = (factor, anchorPct) => {
  const points = tierPoints(trendTier.value)
  if (!points || points.length < 2) return false
  const first = points[0][0]
  const last = points[points.length - 1][0]
  const target = zoomOutBeyondTier(first, last, anchorPct, factor)
  if (!target) return false
  const tier = pickTrendTier(target.startMs, target.endMs, target.endMs - target.startMs)
  if (tier === trendTier.value) return false
  const nextPoints = tierPoints(tier)
  if (!nextPoints || nextPoints.length < 2) return false
  const nextFirst = nextPoints[0][0]
  const nextLast = nextPoints[nextPoints.length - 1][0]
  const nextExtent = nextLast - nextFirst
  if (nextExtent <= 0) return false
  const clampStart = Math.max(target.startMs, nextFirst)
  const clampEnd = Math.min(target.endMs, nextLast)
  if (clampEnd - clampStart <= last - first) return false
  const pct = (t) => Math.min(100, Math.max(0, ((t - nextFirst) / nextExtent) * 100))
  trendZoomPct.value = { start: pct(clampStart), end: pct(clampEnd) }
  trendTier.value = tier
  trendSpanMs.value = Math.max(60_000, clampEnd - clampStart)
  return true
}
onUnmounted(() => clearTimeout(trendZoomTimer))
</script>

<style scoped>
.service-top {
  display: grid;
  grid-template-columns: minmax(0, 1.8fr) minmax(260px, 1fr);
  gap: 20px;
}
.process-card {
  padding: 25px 28px;
}
.service-identity {
  display: flex;
  align-items: center;
  gap: 12px;
}
.service-icon {
  width: 43px;
  height: 43px;
  display: grid;
  place-items: center;
  color: var(--accent);
  background: var(--accent-soft);
  border-radius: 12px;
  font-size: 23px;
}
.service-identity p {
  font-size: 9px;
  letter-spacing: 1.4px;
  margin-top: 6px;
}
.uptime-label {
  color: var(--text-muted);
  font-size: 11px;
  margin-top: 24px;
}
.service-uptime {
  font-size: 32px;
  font-weight: 500;
  letter-spacing: -0.5px;
  margin-top: 8px;
}
.service-run-detail {
  color: var(--text-muted);
  font-size: 11px;
  margin-top: 8px;
}
.service-run-detail b {
  font-size: 12px;
  color: var(--text-strong, inherit);
}
.process-metrics {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 12px;
  margin: 24px 0;
}
.process-metrics dt {
  color: var(--text-muted);
  font-size: 10px;
  margin-bottom: 9px;
}
.process-metrics dd {
  margin: 0;
  font-size: 21px;
  font-variant-numeric: tabular-nums;
}
.process-metrics small {
  font-size: 11px;
  color: var(--text-muted);
}
.command-line {
  display: block;
  background: var(--surface-soft);
  border-radius: 7px;
  padding: 10px;
}
.command-line code {
  display: block;
  margin-top: 10px;
  font-size: 10px;
  color: var(--text-secondary);
  overflow-wrap: anywhere;
  line-height: 1.7;
  padding-top: 2px;
}
.command-line summary {
  font-size: 11px;
  color: var(--text-secondary);
  cursor: pointer;
}
.process-card .kpi-note {
  font-size: 10px;
  margin-bottom: 0;
}
.self-card {
  padding: 25px;
}
.self-card .kpi-label {
  margin-top: 24px;
}
.self-uptime {
  font-size: 28px;
  font-weight: 500;
  margin: 12px 0 26px;
}
.self-details {
  display: flex;
  flex-direction: column;
  gap: 17px;
}
.self-details > span {
  display: flex;
  justify-content: space-between;
  gap: 15px;
  font-size: 11px;
  color: var(--text-muted);
}
.self-details b {
  color: var(--text-secondary);
  font-weight: 400;
}
.self-note {
  display: flex;
  gap: 7px;
  border-top: 1px solid var(--hairline);
  margin: 23px 0 0;
  padding-top: 17px;
  font-size: 10px;
  line-height: 1.8;
}
.self-note .el-icon {
  margin-top: 3px;
  flex: none;
}
.process-empty {
  padding: 24px 0;
}
.process-empty strong {
  font-size: 22px;
  font-weight: 500;
}
.process-empty p {
  color: var(--text-secondary);
  line-height: 1.9;
  font-size: 12px;
  overflow-wrap: anywhere;
}
.dependency-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(245px, 1fr));
  gap: 16px;
}
.dependency-card {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 20px;
  position: relative;
}
.dependency-icon {
  width: 32px;
  height: 32px;
  display: grid;
  place-items: center;
  border-radius: 9px;
  color: var(--accent);
  background: var(--accent-soft);
  font-size: 19px;
  flex: none;
}
.dependency-card > div {
  min-width: 0;
  flex: 1;
}
.dependency-card h3 {
  font-size: 12px;
  margin: 3px 0 9px;
  padding-right: 54px;
  line-height: 1.7;
}
.dependency-card p {
  font-size: 10px;
  margin: 0;
  color: var(--text-muted);
  overflow-wrap: anywhere;
  line-height: 1.7;
}
.dependency-card :deep(.status-badge) {
  position: absolute;
  right: 16px;
  top: 21px;
  padding: 4px 7px;
  font-size: 10px;
}
.dependency-note {
  font-size: 10px;
  color: var(--text-muted);
  margin: 13px 0 0;
  line-height: 1.8;
}
.resource-reading {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  margin: 14px 0 24px;
}
.resource-reading b {
  font-size: 42px;
  font-weight: 500;
  letter-spacing: -1px;
  font-variant-numeric: tabular-nums;
}
.resource-reading small {
  font-size: 20px;
  font-weight: 400;
  margin-left: 4px;
}
.resource-footer {
  display: flex;
  justify-content: space-between;
  gap: 16px;
  border-top: 1px solid var(--hairline);
  margin-top: 25px;
  padding-top: 17px;
  color: var(--text-secondary);
  font-size: 11px;
}
.resource-footer small {
  color: var(--text-muted);
  margin-left: 6px;
  font-size: 10px;
}
.resource-footer b {
  font-weight: 400;
  font-variant-numeric: tabular-nums;
}
.resource-footer i {
  font-style: normal;
  margin: 0 7px;
  color: var(--text-muted);
}
.io-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 20px;
  padding: 8px 0;
}
.io-metric {
  display: flex;
  gap: 14px;
  align-items: center;
}
.io-icon {
  width: 35px;
  height: 35px;
  display: grid;
  place-items: center;
  background: var(--accent-soft);
  color: var(--accent);
  border-radius: 10px;
  font-size: 19px;
}
.io-icon.teal {
  color: var(--good);
  background: var(--good-soft);
}
.io-metric > div {
  display: flex;
  flex-direction: column;
  gap: 7px;
}
.io-metric > div > span {
  font-size: 11px;
  color: var(--text-muted);
}
.io-metric b {
  font-size: 24px;
  font-weight: 400;
  font-variant-numeric: tabular-nums;
}
.io-metric small {
  font-size: 10px;
  color: var(--text-muted);
}
/* 吞吐图可拖拽平移：光标直接给出可抓手暗示（悬停=grab，按下拖动=grabbing）；
   class 经属性透传落在 EChart 根节点，内层画布一并钉住防 zrender 内联样式抢占 */
.trend-zoomable,
.trend-zoomable :deep(.echart-box) {
  cursor: grab;
}
.trend-zoomable:active,
.trend-zoomable:active :deep(.echart-box) {
  cursor: grabbing;
}
@media (max-width: 1100px) {
  .io-grid {
    grid-template-columns: repeat(2, 1fr);
    gap: 24px;
  }
  .dependency-grid {
    grid-template-columns: 1fr;
  }
}
@media (max-width: 760px) {
  .service-top {
    grid-template-columns: 1fr;
  }
  .process-card {
    padding: 20px;
  }
  .process-metrics {
    grid-template-columns: repeat(2, 1fr);
    gap: 20px;
  }
  .process-metrics dd {
    font-size: 22px;
  }
  .resource-footer {
    flex-wrap: wrap;
    gap: 10px;
  }
  .service-uptime {
    font-size: 30px;
  }
  .io-metric {
    gap: 9px;
  }
  .io-metric b {
    font-size: 21px;
  }
  .section-heading h2 span {
    display: block;
    margin: 8px 0 0;
    font-size: 10px;
    overflow-wrap: anywhere;
  }
}
</style>
