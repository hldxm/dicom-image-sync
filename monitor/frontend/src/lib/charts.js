import { ink, SERIES, CATEGORY_COLORS, BAR_FILL } from '../theme'

// Tooltips use the html renderer for the rounded opaque box; every dynamic label
// (hospital / reason names come from the ledger) is escaped before interpolation,
// so DB-derived strings never enter as raw markup.
const esc = (text) =>
  String(text).replace(
    /[&<>"']/g,
    (ch) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[ch],
  )
const tip = (trigger) => ({
  trigger,
  confine: true,
  backgroundColor: ink().surface,
  borderColor: ink().axis,
  borderWidth: 1,
  borderRadius: 8,
  padding: [9, 13],
  textStyle: { color: ink().primary, fontSize: 12 },
  extraCssText: 'box-shadow: 0 8px 22px rgba(9, 18, 38, 0.16);',
})
const axis = () => ({
  type: 'value',
  min: 0,
  minInterval: 1,
  axisLabel: { color: ink().muted, fontSize: 10 },
  splitLine: { lineStyle: { color: ink().grid, type: 'dashed' } },
})
const categoryAxis = (data) => ({
  type: 'category',
  data,
  axisLine: { lineStyle: { color: ink().axis } },
  axisTick: { show: false },
  axisLabel: { color: ink().muted, fontSize: 10 },
})
const base = () => ({
  animationDuration: 0,
  animationDurationUpdate: 650,
  animationEasingUpdate: 'cubicInOut',
  textStyle: { fontFamily: 'Segoe UI, Microsoft YaHei, sans-serif' },
  aria: { enabled: true },
})
const gradient = (hue) => ({
  type: 'linear',
  x: 0,
  y: 0,
  x2: 0,
  y2: 1,
  colorStops: [
    { offset: 0, color: hue + '38' },
    { offset: 1, color: hue + '02' },
  ],
})

export function sparkOption(points) {
  const hue = SERIES()[0]
  return {
    ...base(),
    grid: { left: 0, right: 0, top: 5, bottom: 2 },
    tooltip: { ...tip('axis'), valueFormatter: (value) => value + ' 项' },
    xAxis: { type: 'time', show: false },
    yAxis: { type: 'value', min: 0, show: false },
    series: [
      {
        id: 'backlog-spark',
        name: '待处理',
        type: 'line',
        showSymbol: false,
        data: points || [],
        lineStyle: { width: 1.8, color: hue },
        areaStyle: { color: gradient(hue) },
        color: hue,
      },
    ],
  }
}

export function backlogOption(points) {
  const hue = SERIES()[0]
  return {
    ...base(),
    grid: { left: 0, right: 15, top: 20, bottom: 4, containLabel: true },
    tooltip: { ...tip('axis'), valueFormatter: (value) => Number(value).toLocaleString('zh-CN') + ' 项' },
    xAxis: {
      type: 'time',
      axisLine: { lineStyle: { color: ink().axis } },
      axisTick: { show: false },
      axisLabel: { color: ink().muted, fontSize: 10, formatter: '{MM}-{dd}' },
    },
    yAxis: axis(),
    dataZoom: [{ type: 'inside' }],
    series: [
      {
        id: 'backlog-history',
        name: '待处理检查',
        type: 'line',
        showSymbol: false,
        data: points || [],
        lineStyle: { width: 2.5 },
        areaStyle: { color: gradient(hue) },
        color: hue,
      },
    ],
  }
}

// ---- 吞吐趋势（服务状态页历史卡）：缩放换档纯前端零请求 ----

/** 可见跨度选档：≤12h→raw（10 秒原始）；≤14d→minute（1 分钟桶）；更宽→hour */
export function selectThroughputTier(spanMs) {
  if (spanMs <= 12 * 3600_000) return 'raw'
  if (spanMs <= 14 * 86_400_000) return 'minute'
  return 'hour'
}

/** 各档采样间隔（毫秒） */
export const TIER_SAMPLE_MS = { raw: 10_000, minute: 60_000, hour: 3_600_000 }

/** 可见窗下限：raw/minute 档 10 分钟到头（分钟桶 10 点、原始 10s 60 点，仍能成线）；
 *  hour 档 12 小时——14 天以前只有小时粒度，再放大会出现「分钟刻度配小时数据」
 *  的空窗（刻度形态必须与数据粒度一致）。缩小上限即数据全量（约半年），到界滑轮无效 */
export function throughputMinSpan(tier) {
  return tier === 'hour' ? 12 * TIER_SAMPLE_MS.hour : 10 * 60_000
}

/** 速率单位按序列最大值自适应（1024 进制，与 fmtBytes 同口径）；轴与 tooltip 同单位 */
export function throughputUnit(maxBps) {
  if (!Number.isFinite(maxBps) || maxBps < 1024) return { label: 'B/s', divisor: 1 }
  if (maxBps < 1024 ** 2) return { label: 'KB/s', divisor: 1024 }
  if (maxBps < 1024 ** 3) return { label: 'MB/s', divisor: 1024 ** 2 }
  return { label: 'GB/s', divisor: 1024 ** 3 }
}

/** 时间轴标签形态随可见跨度切：月 → 天 → 时（整点写 18:00）→ 分 */
export function throughputTimeLabel(spanMs) {
  if (spanMs > 90 * 86_400_000) return '{yyyy}-{MM}'
  if (spanMs > 3 * 86_400_000) return '{MM}-{dd}'
  if (spanMs > 6 * 3600_000) return '{MM}-{dd} {HH}:00'
  return '{HH}:{mm}'
}

/**
 * 滚轮缩放窗计算（纯函数）：锚点按比例收缩/展开，span 触下限（floorPct）或已到
 * 全量时返回 null = 到界无效、零位移。ECharts 内建滚轮不能用的原因：其 minSpan
 * 钳制锚 start 边、span 不足时只把 end 往右顶补齐——到下限后继续滚动会变成窗口
 * 平移而不是无效（sliderMove handleIndex=0 语义），故滚轮由调用方接管。
 */
export function wheelZoomWindow(start, end, factor, anchorPct, floorPct) {
  const span = end - start
  if (!(span > 0) || !Number.isFinite(factor) || factor <= 0) return null
  const nextSpan = Math.min(100, Math.max(floorPct, span * factor))
  if (nextSpan === span) return null
  const ratio = nextSpan / span
  const anchor = Math.min(100, Math.max(0, anchorPct))
  let nextStart = anchor - (anchor - start) * ratio
  let nextEnd = nextStart + nextSpan
  if (nextStart < 0) {
    nextStart = 0
    nextEnd = nextSpan
  }
  if (nextEnd > 100) {
    nextEnd = 100
    nextStart = 100 - nextSpan
  }
  return { start: nextStart, end: nextEnd }
}

/**
 * 轮询出新数据后把当前可见窗按各档数据范围重映射（纯函数）：窗口百分比锚在数据
 * 范围上，数据前缘每轮前移会带着静止页面的窗口一起滑——深缩放的历史窗（如回看
 * 昨晚 20:00-24:00）挂机一晚能滑走数小时。重映射规则：①窗尾贴旧数据尾（容差
 * tailToleranceMs 内）= 用户在看「最新」，保持尾随滚动（end 钉新数据尾、跨度
 * 不变——默认近一周视图即此语义）；②其余历史窗按绝对时间原地锚定——当前档
 * 装不下时（raw 24h 保留窗头部滚过窗位而 minute 仍保存该片段）先换能装下的
 * 粗档保位，只有滚出全部保留期才平移贴全局数据头保持跨度，不塌成零跨度。
 * 窗口还原只依赖旧档范围：当前档在新载荷里整体缺席（采样停摆滚出保留窗）
 * 同样走跨档兜底，不因细档空了把页面留在空态。贴尾钉的是当档自己的新尾——
 * 三档尾天然不对齐（raw 含当前采样、minute 到完结分钟、hour 是桶头），钉全体
 * 最大尾会把窗交给装不下它的粗档、被截到整点丢跟随。
 */
const TIER_COARSER = { raw: ['minute', 'hour'], minute: ['hour'], hour: [] }

function inTier(startMs, endMs, name, range) {
  const [first, last] = range
  const extent = last - first
  const map = (t) => Math.min(100, Math.max(0, ((t - first) / extent) * 100))
  return { tier: name, start: map(startMs), end: map(endMs) }
}

/** 窗口优先落当前档（仍覆盖时零跳变），否则依次换粗档；全部装不下时取最粗档
 *  可覆盖段贴边保跨度（head=max(窗头,档头)、tail=min(窗尾,档尾)）。 */
function mapWindowToTier(startMs, endMs, ranges, tier) {
  const span = endMs - startMs
  for (const name of [tier, ...TIER_COARSER[tier]]) {
    const range = ranges[name]
    if (range && range[0] <= startMs && endMs <= range[1]) return inTier(startMs, endMs, name, range)
  }
  for (const name of ['hour', 'minute', tier]) {
    const range = ranges[name]
    if (!range) continue
    const head = Math.max(startMs, range[0])
    let tail = Math.min(endMs, range[1])
    if (tail <= head) tail = Math.min(head + span, range[1])
    if (tail > head) return inTier(head, tail, name, range)
  }
  return null
}

export function remapWindowOnRefresh(prevRanges, nextRanges, tier, pct, tailToleranceMs) {
  const prev = prevRanges[tier]
  if (!prev || !pct) return null
  const [prevFirst, prevLast] = prev
  if (!(prevLast > prevFirst)) return null
  const prevExtent = prevLast - prevFirst
  const startMs = prevFirst + (prevExtent * pct.start) / 100
  const endMs = prevFirst + (prevExtent * pct.end) / 100
  const span = endMs - startMs
  if (!(span > 0)) return null
  if (endMs >= prevLast - tailToleranceMs) {
    // 贴尾窗钉新数据尾。当档仍在新载荷里必须沿用该档自己的尾——live 三档尾天然
    // 不对齐（raw 含当前 10 秒采样、minute 只到已完结分钟、hour 是小时桶头），
    // 取全体最大尾会把正常贴尾窗交给装不下该尾的粗档、被截到整点丢跟随；只有
    // 当前档整体缺席（停摆滚出保留窗）才取全体可用档的最大尾当「最新」
    const own = nextRanges[tier]
    if (own) return mapWindowToTier(own[1] - span, own[1], nextRanges, tier)
    let nextLast = -Infinity
    for (const range of Object.values(nextRanges)) {
      if (range[1] > nextLast) nextLast = range[1]
    }
    if (!Number.isFinite(nextLast)) return null
    return mapWindowToTier(nextLast - span, nextLast, nextRanges, tier)
  }
  return mapWindowToTier(startMs, endMs, nextRanges, tier)
}

/**
 * 滚轮缩小越出当前档数据范围时的目标窗计算（纯函数）：以光标锚为不动点径向
 * 展开（锚两侧各按 factor 拉伸，不是只推 end），返回绝对毫秒窗，由调用方选
 * 档后重映射百分比。factor ≤1 或范围退化返回 null。
 */
export function zoomOutBeyondTier(firstMs, lastMs, anchorPct, factor) {
  const extent = lastMs - firstMs
  if (!(extent > 0) || !Number.isFinite(factor) || factor <= 1) return null
  const anchorMs = firstMs + (extent * Math.min(100, Math.max(0, anchorPct))) / 100
  return {
    startMs: anchorMs - (anchorMs - firstMs) * factor,
    endMs: anchorMs + (lastMs - anchorMs) * factor,
  }
}

/**
 * 上下双 grid（磁盘一条、网络一条）共享时间轴与单个 inside dataZoom，两个 grid
 * 都带时间轴标签。series = { diskRead, diskWrite, netRx, netTx }，每条为
 * [ts, B/s] 点列；unit/labelPattern 由缩放跨度驱动（调用方持有状态）；
 * zoomRange 仅换档帧传入（把当前可见窗口按新档范围重映射成百分比，防跳变与回环）；
 * minSpanMs = 当前档可见窗下限（time 轴毫秒），放大到下限即停。
 * 滚轮缩放关闭（zoomOnMouseWheel:false）——minSpan 钳制语义见 wheelZoomWindow
 * 注释，缩放由调用方接管后到界才是真无效；拖拽平移仍走原生。
 */
export function throughputOption(series, unit, labelPattern, zoomRange, minSpanMs) {
  const hues = SERIES()
  const value = (v) => {
    const scaled = v / unit.divisor
    return scaled >= 100 ? scaled.toFixed(0) : scaled >= 10 ? scaled.toFixed(1) : scaled.toFixed(2)
  }
  const line = (id, name, data, hue, grid) => ({
    id,
    name,
    type: 'line',
    showSymbol: false,
    xAxisIndex: grid,
    yAxisIndex: grid,
    data: data || [],
    lineStyle: { width: 1.6, color: hue },
    itemStyle: { color: hue },
    // 轴触发 tooltip 下 focus:'series' 会让鼠标一移聚焦系列在两 grid 间切换、
    // 其余系列反复进出 blur 变暗（密集视图肉眼闪烁），禁用 emphasis 状态
    emphasis: { disabled: true },
    sampling: 'lttb',
  })
  const zoom = { type: 'inside', xAxisIndex: [0, 1], zoomOnMouseWheel: false }
  if (minSpanMs > 0) zoom.minValueSpan = minSpanMs
  if (zoomRange) Object.assign(zoom, zoomRange)
  return {
    ...base(),
    legend: {
      top: 0,
      right: 0,
      icon: 'roundRect',
      itemWidth: 10,
      itemHeight: 7,
      textStyle: { color: ink().secondary, fontSize: 11 },
    },
    axisPointer: { link: [{ xAxisIndex: 'all' }] },
    tooltip: {
      ...tip('axis'),
      formatter: (params) => {
        const time = new Date(params[0]?.value?.[0] ?? Date.now())
        const two = (n) => String(n).padStart(2, '0')
        const head =
          `${time.getFullYear()}-${two(time.getMonth() + 1)}-${two(time.getDate())} ` +
          `${two(time.getHours())}:${two(time.getMinutes())}:${two(time.getSeconds())}`
        const rows = (params || [])
          .map((p) => `${p.marker} ${p.seriesName}　${value(p.value[1])} ${unit.label}`)
          .join('<br/>')
        return `<div style="font-weight:500;margin-bottom:4px">${head}</div>${rows}`
      },
    },
    grid: [
      { left: 0, right: 15, top: 26, height: '32%', containLabel: true },
      { left: 0, right: 15, top: '58%', bottom: 8, containLabel: true },
    ],
    xAxis: [
      {
        type: 'time',
        gridIndex: 0,
        axisLine: { lineStyle: { color: ink().axis } },
        axisTick: { show: false },
        // 上 grid 同带时间轴标签（与下 grid 同款同 formatter）
        axisLabel: { color: ink().muted, fontSize: 10, formatter: labelPattern },
      },
      {
        type: 'time',
        gridIndex: 1,
        axisLine: { lineStyle: { color: ink().axis } },
        axisTick: { show: false },
        axisLabel: { color: ink().muted, fontSize: 10, formatter: labelPattern },
      },
    ],
    yAxis: [
      {
        ...axis(),
        name: '磁盘 ' + unit.label,
        nameTextStyle: { color: ink().muted, fontSize: 10 },
        axisLabel: { ...axis().axisLabel, formatter: (v) => value(v) },
      },
      {
        ...axis(),
        gridIndex: 1,
        name: '网络 ' + unit.label,
        nameTextStyle: { color: ink().muted, fontSize: 10 },
        axisLabel: { ...axis().axisLabel, formatter: (v) => value(v) },
      },
    ],
    dataZoom: [zoom],
    series: [
      line('tp-disk-read', '磁盘读取', series.diskRead, hues[0], 0),
      line('tp-disk-write', '磁盘写入', series.diskWrite, hues[2], 0),
      line('tp-net-rx', '网络接收', series.netRx, hues[3], 1),
      line('tp-net-tx', '网络发送', series.netTx, hues[1], 1),
    ],
  }
}

// Discrete daily counts use grouped bars and a shared zero baseline.
export function dailyOption(days) {
  const rows = days || []
  return {
    ...base(),
    grid: { left: 0, right: 8, top: 38, bottom: 4, containLabel: true },
    tooltip: { ...tip('axis'), axisPointer: { type: 'shadow' } },
    legend: {
      top: 0,
      right: 0,
      icon: 'roundRect',
      itemWidth: 10,
      itemHeight: 7,
      textStyle: { color: ink().secondary, fontSize: 11 },
    },
    xAxis: categoryAxis(rows.map((row) => row.day)),
    yAxis: axis(),
    series: [
      {
        id: 'discovered',
        name: '发现检查',
        type: 'bar',
        barMaxWidth: 10,
        itemStyle: { color: SERIES()[0], borderRadius: [3, 3, 0, 0] },
        data: rows.map((row) => ({ name: row.day, value: row.discovered })),
      },
      {
        id: 'completed',
        name: '完成检查',
        type: 'bar',
        barMaxWidth: 10,
        itemStyle: { color: SERIES()[2], borderRadius: [3, 3, 0, 0] },
        data: rows.map((row) => ({ name: row.day, value: row.completed })),
      },
    ],
  }
}

// True proportions with a minimum visible arc: zero categories stay hidden, but any
// non-zero category is floored to ~2% of the true total so small-but-critical slices
// (失败 against a huge 成功 base) never disappear. Only the arc is stretched —
// tooltip and the adjacent legend always show real counts and real shares.
export function categoryRingOption(categories) {
  const rows = categories || []
  const trueTotal = rows.reduce((sum, row) => sum + row.value, 0)
  const MIN_ARC_SHARE = 0.02
  const data = rows.map((row) => ({
    ...row,
    value: trueTotal > 0 && row.value > 0 ? Math.max(row.value, MIN_ARC_SHARE * trueTotal) : row.value,
    trueValue: row.value,
  }))
  return {
    ...base(),
    tooltip: {
      ...tip('item'),
      formatter: (p) =>
        esc(p.name) +
        '：' +
        Number(p.data.trueValue).toLocaleString('zh-CN') +
        '（真实占比 ' +
        (trueTotal > 0 ? ((100 * p.data.trueValue) / trueTotal).toFixed(1) : '0.0') +
        '%）',
    },
    series: [
      {
        id: 'check-categories',
        type: 'pie',
        animationTypeUpdate: 'transition',
        radius: ['72%', '88%'],
        center: ['50%', '50%'],
        label: { show: false },
        emphasis: { scaleSize: 4 },
        stillShowZeroSum: false,
        data: data.map((row) => ({
          ...row,
          id: row.name,
          itemStyle: { color: CATEGORY_COLORS()[row.name] || ink().muted },
        })),
      },
    ],
  }
}

function horizontalBars(items, formatter, axisFormatter) {
  const rows = [...(items || [])].sort((a, b) => b.value - a.value)
  return {
    ...base(),
    grid: { left: 0, right: 64, top: 8, bottom: 8, containLabel: true },
    tooltip: { ...tip('item'), formatter: (p) => esc(p.name) + '：' + formatter(p.value) },
    xAxis: { ...axis(), axisLabel: { ...axis().axisLabel, formatter: axisFormatter } },
    yAxis: {
      ...categoryAxis(rows.map((row) => row.name)),
      inverse: true,
      axisLine: { show: false },
      axisLabel: { color: ink().secondary, fontSize: 11, width: 125, overflow: 'truncate' },
    },
    series: [
      {
        id: 'ranking',
        type: 'bar',
        barWidth: 13,
        showBackground: true,
        backgroundStyle: { color: ink().grid, borderRadius: 3 },
        data: rows.map((row) => ({ name: row.name, value: row.value })),
        itemStyle: { color: BAR_FILL(), borderRadius: [0, 3, 3, 0] },
        label: {
          show: true,
          position: 'right',
          color: ink().secondary,
          fontSize: 11,
          formatter: (p) => formatter(p.value),
        },
      },
    ],
  }
}
export const reasonsBarOption = (items) =>
  horizontalBars(
    items,
    (value) => Number(value).toLocaleString('zh-CN') + ' 次',
    (value) => value,
  )
export const sharesBarOption = (items) =>
  horizontalBars(
    items,
    (value) => (value / 1024).toFixed(1) + ' TiB',
    (value) => (value / 1024).toFixed(0) + ' TiB',
  )
