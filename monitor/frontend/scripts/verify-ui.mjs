/** Run against the local mock API: node scripts/verify-ui.mjs. No browser or production writes. */
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import { parse, compileScript } from '@vue/compiler-sfc'
import { createRenderer, defineComponent, h, nextTick, ref } from 'vue'
import { createRouter, createMemoryHistory } from 'vue-router'
import * as echarts from 'echarts'
import {
  aggregateBacklog,
  runtimeState,
  hospitalState,
  hospitalBadge,
  daysToRedline,
  storageState,
  responseIsFresh,
} from '../src/lib/metrics.js'
import { digitColumns } from '../src/lib/digits.js'
import { connectTableScroll } from '../src/lib/tableScroll.js'
import { hospitalName, normalizeHospitalNames } from '../src/lib/hospitals.js'

const apiRoot = process.env.MONITOR_TEST_API || 'http://127.0.0.1:18090'
const get = async (path) => {
  const response = await fetch(apiRoot + path, { signal: AbortSignal.timeout(10000) })
  assert.equal(response.status, 200, path)
  return response.json()
}
const meta = await get('/api/meta')
assert.equal(meta.mode, 'mock', 'Use a local mock server for the UI checks')
const [overview, storage, system, throughput, failures, hospitalEntries] = await Promise.all([
  get('/api/overview'),
  get('/api/storage'),
  get('/api/system'),
  get('/api/throughput'),
  get('/api/failures?size=200'),
  Promise.all(
    meta.hospitals.map(async (hospital) => [hospital.code, await get('/api/hospitals/' + hospital.code)]),
  ),
])
const hospitals = Object.fromEntries(hospitalEntries)
const fixtures = { overview, storage, system, throughput }
const requests = []
const heldHospitals = new Map()
let failureOverride
const nativeFetch = globalThis.fetch
globalThis.fetch = async (path) => {
  const url = new URL(path, apiRoot)
  requests.push(url.pathname + url.search)
  if (heldHospitals.has(url.pathname))
    await new Promise((resolve) => heldHospitals.set(url.pathname, resolve))
  let body
  if (url.pathname === '/api/meta') body = meta
  else if (url.pathname.startsWith('/api/hospitals/')) body = hospitals[url.pathname.split('/').at(-1)]
  else if (url.pathname === '/api/failures') {
    const rows = failures.items.filter(
      (item) =>
        (!url.searchParams.get('hospital') || item.hospital === url.searchParams.get('hospital')) &&
        (!url.searchParams.get('reason') || item.reason === url.searchParams.get('reason')),
    )
    const page = Number(url.searchParams.get('page') || 1)
    const size = Number(url.searchParams.get('size') || 20)
    body = failureOverride || {
      ...failures,
      total: rows.length,
      items: rows.slice((page - 1) * size, page * size),
      reasonCounts: failures.reasonCounts.map((option) => ({
        ...option,
        count: failures.items.filter(
          (item) =>
            (!url.searchParams.get('hospital') || item.hospital === url.searchParams.get('hospital')) &&
            item.reason === option.value,
        ).length,
      })),
    }
  } else body = fixtures[url.pathname.split('/').at(-1)]
  if (body instanceof Error) throw body
  return { ok: true, json: async () => structuredClone(body) }
}
globalThis.localStorage = { getItem: () => null, setItem: () => {} }
const visibilityListeners = new Set()
const preferenceListeners = new Set()
const motionPreference = {
  matches: false,
  addEventListener: (_, fn) => preferenceListeners.add(fn),
  removeEventListener: (_, fn) => preferenceListeners.delete(fn),
}
globalThis.matchMedia = () => motionPreference
globalThis.document = {
  visibilityState: 'visible',
  addEventListener: (_, fn) => visibilityListeners.add(fn),
  removeEventListener: (_, fn) => visibilityListeners.delete(fn),
  documentElement: { classList: { toggle: () => {} } },
  createElement: () => ({ getContext: () => null }),
}

// Compile the actual templates and mount them with a DOM-independent Vue renderer.
// Element Plus and canvas are boundary stubs; browser layout is not asserted here.
const rootDir = fileURLToPath(new URL('../', import.meta.url))
const vite = await createServer({
  configFile: false,
  root: rootDir,
  cacheDir: 'node_modules/.vite-ui-verification',
  optimizeDeps: { noDiscovery: true, include: [] },
  appType: 'custom',
  server: { middlewareMode: true },
  plugins: [
    {
      name: 'ui-verification-sfc',
      async transform(source, id) {
        if (!id.endsWith('.vue')) return
        if (id.endsWith('/EChart.vue'))
          return 'import { h } from "vue"; let count = 0; export default { props: ["option", "height", "empty"], setup(props) { const instance = ++count; return () => h("chart-stub", { ...props, instance }) } }'
        const { descriptor } = parse(await readFile(id, 'utf8'), { filename: id })
        return { code: compileScript(descriptor, { id, inlineTemplate: true }).content, map: null }
      },
    },
  ],
})
const element = (type, text = '') => ({ type, text, props: {}, style: {}, children: [], parent: null })
const renderer = createRenderer({
  createElement: (type) => element(type),
  createText: (text) => element('#text', text),
  createComment: (text) => element('#comment', text),
  setText: (node, text) => {
    node.text = text
  },
  setElementText: (node, text) => {
    node.text = text
    node.children = []
  },
  patchProp: (node, key, previous, value) => {
    node.props[key] = value
  },
  parentNode: (node) => node.parent,
  nextSibling: (node) => node.parent?.children[node.parent.children.indexOf(node) + 1] || null,
  insert(node, parent, anchor) {
    if (node.parent) node.parent.children.splice(node.parent.children.indexOf(node), 1)
    const index = anchor ? parent.children.indexOf(anchor) : -1
    if (index < 0) parent.children.push(node)
    else parent.children.splice(index, 0, node)
    node.parent = parent
  },
  remove(node) {
    if (node.parent) node.parent.children.splice(node.parent.children.indexOf(node), 1)
    node.parent = null
  },
})
const flatten = (node) => [node, ...node.children.flatMap(flatten)]
const textOf = (node) =>
  flatten(node)
    .map((child) => child.text)
    .join(' ')
const settle = async () => {
  for (let index = 0; index < 8; index++) {
    await new Promise((resolve) => setImmediate(resolve))
    await nextTick()
  }
}
const warnings = []
const errors = []
const stub = (name) =>
  defineComponent({
    name,
    props: ['modelValue', 'currentPage', 'data', 'title'],
    emits: ['update:modelValue', 'update:currentPage'],
    setup(props, { slots, attrs, emit }) {
      return () =>
        h(
          name,
          {
            ...attrs,
            ...props,
            onChange: (value) =>
              emit(name === 'el-pagination' ? 'update:currentPage' : 'update:modelValue', value),
          },
          name === 'el-table-column' ? [] : slots.default?.(),
        )
    },
  })
let mountedApp
const nativeSetTimeout = globalThis.setTimeout
const nativeClearTimeout = globalThis.clearTimeout
const pollTimers = new Map()
const tickPolling = async () => {
  const due = [...pollTimers.values()]
  pollTimers.clear()
  await Promise.all(due.map((run) => run()))
  await settle()
}
try {
  // The rail shares native scroll positions; no canvas or browser layout assumptions.
  const scrollNode = () => {
    const listeners = new Map()
    return {
      scrollLeft: 0,
      clientWidth: 700,
      scrollWidth: 1200,
      addEventListener: (name, fn) => listeners.set(name, fn),
      removeEventListener: (name) => listeners.delete(name),
      scroll() {
        listeners.get('scroll')?.()
      },
    }
  }
  const viewport = scrollNode()
  const rail = scrollNode()
  let dimensions
  const bridge = connectTableScroll(viewport, rail, (value) => {
    dimensions = value
  })
  assert.deepEqual(dimensions, { width: 700, contentWidth: 1200, visible: true })
  rail.scrollLeft = 275
  rail.scroll()
  assert.equal(viewport.scrollLeft, 275)
  viewport.scrollLeft = 420
  viewport.scroll()
  assert.equal(rail.scrollLeft, 420)
  bridge.measure()
  assert.equal(rail.scrollLeft, 420, 'Data updates must preserve horizontal scroll')
  viewport.clientWidth = 1200
  bridge.measure()
  assert.equal(dimensions.visible, false)
  bridge.disconnect()
  rail.scrollLeft = 0
  rail.scroll()
  assert.equal(viewport.scrollLeft, 420, 'Remove scroll listeners on deactivation/unmount')
  console.log('PASS: bidirectional top table scrollbar, resize and cleanup')
  const { api, fmtBytes, fmtNum, usePoll } = await vite.ssrLoadModule('/src/api.js')
  const fixtureFetch = globalThis.fetch
  try {
    // A connection or body that stalls must release the polling loop via AbortSignal.
    for (const stallBody of [false, true]) {
      globalThis.fetch = async (_, { signal }) => {
        const stalled = () => new Promise((_, reject) => {
          signal.addEventListener('abort', () => reject(new Error('aborted')), { once: true })
        })
        return stallBody ? { ok: true, json: stalled } : stalled()
      }
      await assert.rejects(api('/api/system', 10), /请求超时/)
    }
  } finally {
    globalThis.fetch = fixtureFetch
  }
  assert((await api('/api/system')).mode === 'mock', 'Requests recover after a timeout')
  console.log('PASS: stalled connection/body timeout and subsequent recovery')
  assert.equal(fmtBytes(1024 ** 3), '1.00 GB')
  assert.equal(fmtBytes(1024 ** 4), '1.00 TB')
  assert.equal(fmtBytes(1024 ** 5), '1.00 PB')
  assert.equal(hospitalName('XXX5'), '医院5')
  assert.equal(hospitalName('xxx2'), '医院2')
  assert.equal(hospitalName('xxx3'), '医院3')
  assert.equal(hospitalName('xxx4'), '医院4')
  assert.equal(hospitalName('xxx11'), '医院11')
  assert.equal(
    normalizeHospitalNames('/api/overview', { alerts: [{ text: 'xxx5 异常，XXX11 扫描偏慢' }] }).alerts[0]
      .text,
    '医院5 异常，医院11 扫描偏慢',
  )
  assert.deepEqual(
    digitColumns('95').map((c) => c.key),
    digitColumns('96').map((c) => c.key),
  )
  assert.equal(digitColumns('1,000').at(-1).key, digitColumns('999').at(-1).key)
  assert.equal(storageState(-1), 'grey')
  assert.equal(storageState(95), 'red')
  assert.equal(storageState(85), 'yellow')
  assert(responseIsFresh(new Date(100000), 120000, 30))
  assert(!responseIsFresh(new Date(100000), 161000, 30), 'A stalled request cannot keep a green self badge')
  assert(!responseIsFresh(null, 120000, 30))
  assert(!responseIsFresh(new Date(140000), 120000, 30))
  assert.equal(runtimeState(0, 'running'), 'green')
  assert.equal(runtimeState(0, 'missing'), 'red')
  assert.equal(runtimeState(1, 'running'), 'yellow')
  assert.equal(runtimeState(100, 'running'), 'red')
  for (const state of [undefined, null, 'unknown']) assert.equal(runtimeState(0, state), 'grey')
  for (const count of [undefined, null, -1, NaN]) assert.equal(runtimeState(count, 'running'), 'grey')
  for (const light of ['green', 'yellow', 'red', 'grey']) {
    const hospital = { failedFiles: 0, sync: light, activity: light, backlog: light }
    assert.equal(hospitalState(hospital, 'running'), 'green', '扫描/积压不改变正常定义')
    assert.equal(hospitalBadge(hospital, 'running').label, '正常')
  }
  assert.equal(hospitalBadge({ failedFiles: 0 }, 'missing').label, '主程序未运行')
  assert.equal(hospitalBadge({ failedFiles: 1 }, 'running').label, '存在失败')
  assert.equal(hospitalBadge({ failedFiles: 1 }, 'running').state, 'yellow')
  assert.equal(hospitalBadge({ failedFiles: null }, 'running').state, 'grey')
  assert.equal(hospitalBadge({ failedFiles: 0 }).label, '状态待确认')
  assert.deepEqual(
    aggregateBacklog([
      {
        backlogSpark: [
          [1, 3],
          [2, 4],
        ],
      },
      {
        backlogSpark: [
          [1, 5],
          [3, 6],
        ],
      },
    ]),
    [
      [1, 8],
      [2, null],
      [3, null],
    ],
  )
  assert.deepEqual(
    aggregateBacklog([
      {
        backlogSpark: [
          [1, 3],
          [1, 3],
        ],
      },
      { backlogSpark: [[1, 5]] },
    ]),
    [[1, 8]],
  )
  assert.equal(daysToRedline({ percent: 85, redline: 85, totalGb: 100, usedGb: 85 }, 2), 0)
  assert.equal(daysToRedline({ percent: 80, redline: 85, totalGb: 100, usedGb: 80 }, 0), null)
  assert.equal(daysToRedline({ percent: 80, redline: 85, totalGb: 100, usedGb: 80 }, 2), 2.5)
  console.log('PASS: units, unknown states, capacity forecasts and missing trend samples')

  let poll,
    resolvers = []
  const pollApp = renderer.createApp(
    defineComponent({
      setup() {
        poll = usePoll(() => new Promise((resolve) => resolvers.push(resolve)), 60000)
        return () => null
      },
    }),
  )
  pollApp.mount(element('root'))
  const latest = poll.refresh()
  resolvers[1]('latest')
  await latest
  resolvers[0]('old')
  await settle()
  assert.equal(poll.data.value, 'latest')
  pollApp.unmount()
  console.log('PASS: late responses cannot overwrite the latest selected data')

  const numberComponent = (await vite.ssrLoadModule('/src/components/AnimatedNumber.vue')).default
  const number = ref('95')
  const numberApp = renderer.createApp({ setup: () => () => h(numberComponent, { value: number.value }) })
  const numberTree = element('root')
  numberApp.mount(numberTree)
  await settle()
  const tens = flatten(numberTree).find((node) => node.props.class === 'number-current' && node.text === '9')
  number.value = '96'
  await settle()
  assert.equal(flatten(numberTree).filter((node) => node.props.class?.includes('number-enter')).length, 1)
  assert(flatten(numberTree).includes(tens), 'Unchanged digit must keep its DOM node')
  assert.equal(flatten(numberTree).find((node) => node.props.class === 'number-previous').text, '5')
  document.visibilityState = 'hidden'
  visibilityListeners.forEach((fn) => fn())
  number.value = '97'
  await settle()
  assert(!flatten(numberTree).some((node) => node.props.class?.includes('number-enter')))
  document.visibilityState = 'visible'
  visibilityListeners.forEach((fn) => fn())
  await settle()
  assert(
    !flatten(numberTree).some((node) => node.props.class?.includes('number-enter')),
    'No replay after returning to the tab',
  )
  motionPreference.matches = true
  preferenceListeners.forEach((fn) => fn())
  number.value = '98'
  await settle()
  assert(!flatten(numberTree).some((node) => node.props.class?.includes('number-enter')))
  motionPreference.matches = false
  preferenceListeners.forEach((fn) => fn())
  number.value = '999'
  number.value = '1,000'
  await settle()
  assert.equal(flatten(numberTree).find((node) => node.props['data-value']).props['data-value'], '1,000')
  number.value = '—'
  await settle()
  assert(!flatten(numberTree).some((node) => node.props.class?.includes('number-enter')))
  numberApp.unmount()
  console.log('PASS: changed-digit rolling, carry, rapid updates, hidden-tab suppression and reduced motion')

  const charts = await vite.ssrLoadModule('/src/lib/charts.js')
  const { store } = await vite.ssrLoadModule('/src/store.js')
  const firstHospital = hospitals[meta.hospitals[0].code]

  // 吞吐趋势：选档阈值、单位自适应（1024 进制）、时间标签形态（整点 18:00 不写 18时）、
  // 可见窗下限（raw/minute 10 分钟、hour 档 12 小时——刻度形态不越过数据粒度）、
  // 双 grid 时间轴、换档窗口透传与 dataZoom 联动
  assert.equal(charts.selectThroughputTier(12 * 3600_000), 'raw')
  assert.equal(charts.selectThroughputTier(12 * 3600_000 + 1), 'minute')
  assert.equal(charts.selectThroughputTier(14 * 86_400_000), 'minute')
  assert.equal(charts.selectThroughputTier(14 * 86_400_000 + 1), 'hour')
  assert.equal(charts.throughputUnit(999).label, 'B/s')
  assert.equal(charts.throughputUnit(1024).label, 'KB/s')
  assert.equal(charts.throughputUnit(5 * 1024 ** 2).label, 'MB/s')
  assert.equal(charts.throughputUnit(3 * 1024 ** 3).label, 'GB/s')
  assert.equal(charts.throughputUnit(5 * 1024 ** 2).divisor, 1024 ** 2)
  assert.equal(charts.throughputTimeLabel(91 * 86_400_000), '{yyyy}-{MM}')
  assert.equal(charts.throughputTimeLabel(4 * 86_400_000), '{MM}-{dd}')
  assert.equal(charts.throughputTimeLabel(7 * 3600_000), '{MM}-{dd} {HH}:00')
  assert.equal(charts.throughputTimeLabel(3600_000), '{HH}:{mm}')
  assert.equal(charts.throughputMinSpan('raw'), 10 * 60_000, 'Raw zoom floor is 10 minutes')
  assert.equal(charts.throughputMinSpan('minute'), 10 * 60_000, 'Minute zoom floor is 10 minutes')
  assert.equal(charts.throughputMinSpan('hour'), 12 * 3_600_000, 'Hour regions stop at hour granularity')
  const throughputSeries = (points) => ({
    diskRead: points.map((p) => [p[0], p[3]]),
    diskWrite: points.map((p) => [p[0], p[4]]),
    netRx: points.map((p) => [p[0], p[1]]),
    netTx: points.map((p) => [p[0], p[2]]),
  })
  assert(throughput.tiers.hour.points.length > 1, 'Mock throughput carries hour-tier history')
  const trendZoomOption = charts.throughputOption(
    throughputSeries(throughput.tiers.minute.points),
    charts.throughputUnit(50 * 1024 ** 2),
    '{MM}-{dd}',
    { start: 10, end: 60 },
    charts.throughputMinSpan('minute'),
  )
  assert.equal(trendZoomOption.dataZoom[0].xAxisIndex.length, 2, 'One dataZoom drives both grids')
  assert.equal(trendZoomOption.dataZoom[0].start, 10, 'Tier switch carries the remapped window')
  assert.equal(
    trendZoomOption.dataZoom[0].minValueSpan,
    10 * 60_000,
    'Zoom floor reaches the dataZoom config',
  )
  assert.equal(
    trendZoomOption.dataZoom[0].zoomOnMouseWheel,
    false,
    'Native wheel zoom is off (its minSpan clamp pans the window at the floor)',
  )
  // 自接管滚轮的窗口数学：锚点收缩、边界钳制、到下限/全量零位移（返回 null）
  assert.deepEqual(charts.wheelZoomWindow(40, 60, 0.5, 50, 5), { start: 45, end: 55 })
  assert.deepEqual(charts.wheelZoomWindow(0, 10, 0.5, 0, 5), { start: 0, end: 5 }, 'Left edge stays pinned')
  assert.deepEqual(charts.wheelZoomWindow(90, 100, 0.5, 100, 5), { start: 95, end: 100 }, 'Right edge stays pinned')
  assert.equal(
    charts.wheelZoomWindow(40, 45, 0.5, 50, 5),
    null,
    'At the zoom floor further wheel-in is inert (no pan)',
  )
  assert.equal(
    charts.wheelZoomWindow(0, 100, 2, 50, 5),
    null,
    'At full extent further wheel-out is inert',
  )
  assert.deepEqual(
    charts.wheelZoomWindow(30, 40, 0.8, 200, 5),
    { start: 44, end: 52 },
    'Anchor beyond the data is clamped to the right edge, window pulls toward it',
  )
  // 越档续缩：以光标锚为不动点径向展开（锚两侧各按 factor 拉伸，不是只推 end）
  assert.deepEqual(
    charts.zoomOutBeyondTier(0, 1000, 50, 1.25),
    { startMs: 500 - 500 * 1.25, endMs: 500 + 500 * 1.25 },
    'Center anchor expands both sides radially',
  )
  assert.deepEqual(charts.zoomOutBeyondTier(0, 1000, 0, 1.5), { startMs: 0, endMs: 1000 * 1.5 })
  assert.deepEqual(charts.zoomOutBeyondTier(0, 1000, 100, 1.5), { startMs: 1000 - 1000 * 1.5, endMs: 1000 })
  assert.equal(charts.zoomOutBeyondTier(0, 1000, 50, 1), null, 'Zoom-in never escalates the tier')
  // 轮询重映射（跨档）：窗口百分比锚在数据范围上，数据前移须重锚——历史窗绝对
  // 锚定、贴尾窗跟随滚动（默认近一周语义）；当前档装不下时换粗档保位（raw 头部
  // 滚过而 minute 仍保存该片段），只有滚出全部保留期才贴全局数据头
  const tierRanges = (raw, minute, hour) => ({
    ...(raw && { raw }),
    ...(minute && { minute }),
    ...(hour && { hour }),
  })
  assert.deepEqual(
    charts.remapWindowOnRefresh(tierRanges([0, 1000]), tierRanges([0, 1010]), 'raw', { start: 10, end: 20 }, 0),
    { tier: 'raw', start: (100 / 1010) * 100, end: (200 / 1010) * 100 },
    'A mid-history window keeps its absolute position when data extends',
  )
  assert.deepEqual(
    charts.remapWindowOnRefresh(tierRanges([0, 1000]), tierRanges([0, 1010]), 'raw', { start: 90, end: 100 }, 0),
    { tier: 'raw', start: (910 / 1010) * 100, end: 100 },
    'A tail-pinned window rolls forward with fresh data (default week-view semantics)',
  )
  assert.deepEqual(
    charts.remapWindowOnRefresh(
      tierRanges([0, 1000], [0, 1200]),
      tierRanges([200, 1210], [0, 1200]),
      'raw',
      { start: 10, end: 20 },
      0,
    ),
    { tier: 'minute', start: (100 / 1200) * 100, end: (200 / 1200) * 100 },
    'A window the raw retention head rolled past re-anchors absolutely on the minute tier',
  )
  assert.deepEqual(
    charts.remapWindowOnRefresh(
      tierRanges([0, 1000], [0, 1200]),
      tierRanges([200, 1210], [150, 1200], [500, 2000]),
      'raw',
      { start: 10, end: 20 },
      0,
    ),
    { tier: 'hour', start: 0, end: (100 / 1500) * 100 },
    'A window beyond every retention head clamps to the coarsest tier head, span intact',
  )
  assert.equal(
    charts.remapWindowOnRefresh(tierRanges([0, 1000]), tierRanges([0, 1010]), 'raw', null, 0),
    null,
    'No zoom state means nothing to remap',
  )
  // 细档整体滚出保留窗（停摆两天 raw 空了）：当前档在新载荷缺席不再挡住重映射
  // ——历史窗仍绝对锚定落到仍覆盖的粗档；贴尾窗改钉全体可用档的最大尾
  assert.deepEqual(
    charts.remapWindowOnRefresh(
      tierRanges([0, 1000], [0, 1200]),
      tierRanges(undefined, [0, 1200], [0, 2000]),
      'raw',
      { start: 10, end: 20 },
      0,
    ),
    { tier: 'minute', start: (100 / 1200) * 100, end: (200 / 1200) * 100 },
    'A window whose current tier went empty still re-anchors on the coarser tier',
  )
  assert.deepEqual(
    charts.remapWindowOnRefresh(
      tierRanges([0, 1000], [0, 1200]),
      tierRanges(undefined, [0, 1200], [0, 2000]),
      'raw',
      { start: 90, end: 100 },
      0,
    ),
    { tier: 'hour', start: (1900 / 2000) * 100, end: 100 },
    'A tail window chases the newest available tail when its tier went empty',
  )
  // live 三档尾天然不对齐（raw=当前 10s 采样最新、minute=已完结分钟、hour=小时
  // 桶头最旧）：当档仍在新载荷里时贴尾沿用该档自己的尾——取全体最大尾会把窗
  // 交给装不下该尾的粗档、尾被截到小时整点、跨度缩短且下轮被当历史窗丢跟随
  {
    const prev = tierRanges([1000, 2000], [500, 1990], [600, 1800])
    const next1 = tierRanges([1000, 2600], [500, 2590], [600, 1800])
    const next2 = tierRanges([1000, 3200], [500, 3190], [600, 2400])
    const r1 = charts.remapWindowOnRefresh(prev, next1, 'minute', { start: 20, end: 100 }, 0)
    assert.deepEqual(
      r1,
      { tier: 'minute', start: ((2590 - 1192 - 500) / 2090) * 100, end: 100 },
      'A tail window keeps its own tier tail when tiers end at different times',
    )
    assert.deepEqual(
      charts.remapWindowOnRefresh(next1, next2, r1.tier, r1, 0),
      { tier: 'minute', start: ((3190 - 1192 - 500) / 2690) * 100, end: 100 },
      'The minute tail window follows on the next refresh, span intact',
    )
  }
  assert.deepEqual(
    charts.remapWindowOnRefresh(
      tierRanges([1000, 2000], [500, 1990], [600, 1800]),
      tierRanges([1000, 2600], [500, 2590], [600, 2400]),
      'hour',
      { start: 30, end: 100 },
      0,
    ),
    { tier: 'hour', start: ((2400 - 840 - 600) / 1800) * 100, end: 100 },
    'An hour tail window follows its own hourly tail, not the raw tail',
  )
  // 真实 ECharts 坐标换算 API 形状：单轴 convertFromPixel 收横向像素标量，数组
  // 形态返回 NaN（光标锚恒退窗中心的根因；SSR 实例钉住 API 契约）
  {
    const anchorChart = echarts.init(null, null, { renderer: 'svg', ssr: true, width: 600, height: 300 })
    anchorChart.setOption({
      animation: false,
      grid: { left: 50, right: 50, top: 20, bottom: 30 },
      xAxis: { type: 'value', min: 0, max: 1000 },
      yAxis: { type: 'value' },
      series: [{ type: 'line', data: [[0, 0], [1000, 1]] }],
    })
    assert.equal(
      anchorChart.convertFromPixel({ xAxisIndex: 0 }, 150),
      200,
      'Scalar x-pixels convert on the single-axis form (grid 50-550, axis 0-1000)',
    )
    assert(
      Number.isNaN(anchorChart.convertFromPixel({ xAxisIndex: 0 }, [150, 100])),
      'Array input is the wrong shape for the single-axis form and must yield NaN',
    )
    assert.equal(
      anchorChart.convertFromPixel({ gridIndex: 0 }, [150, 100])[0],
      200,
      'The two-dimensional form needs gridIndex and reads the x component',
    )
    anchorChart.dispose()
  }
  assert(
    trendZoomOption.xAxis.every((axis) => axis.axisLabel && axis.axisLabel.formatter === '{MM}-{dd}'),
    'Both grids carry time-axis labels',
  )
  assert(
    trendZoomOption.series.every(
      (series) => series.emphasis && series.emphasis.disabled && !series.emphasis.focus,
    ),
    'No series focus emphasis (mousemove would flip blur states and flicker)',
  )
  assert(trendZoomOption.series.every((series) => series.sampling === 'lttb'), 'Downsample long series')
  const trendTipHtml = trendZoomOption.tooltip.formatter([
    { marker: '', seriesName: '磁盘读取', value: [throughput.tiers.minute.points[0][0], 52_428_800] },
  ])
  assert(
    trendTipHtml.includes('MB/s'),
    'Tooltip renders rates in the tier unit',
  )
  assert(
    !trendTipHtml.includes('底噪'),
    'Tooltip carries no machine-scope editorial note (removed 2026-09-23 by user request)',
  )
  console.log('PASS: throughput tier thresholds, adaptive units, label patterns and zoom passthrough')

  for (const dark of [false, true]) {
    store.dark = dark
    const chartOptions = [
      charts.backlogOption(aggregateBacklog(overview.hospitals)),
      charts.categoryRingOption(firstHospital.categoryCounts),
      charts.dailyOption(firstHospital.daily),
      charts.reasonsBarOption(hospitals.xxx5?.failureReasons || []),
      charts.sharesBarOption(storage.shares),
      charts.categoryRingOption([]),
      charts.throughputOption(
        throughputSeries(throughput.tiers.hour.points),
        charts.throughputUnit(96 * 1024 ** 2),
        charts.throughputTimeLabel(180 * 86_400_000),
      ),
    ]
    for (const option of chartOptions) {
      const chart = echarts.init(null, null, { renderer: 'svg', ssr: true, width: 560, height: 270 })
      chart.setOption({ ...option, animation: false })
      const svg = chart.renderToSVGString()
      assert(svg.includes('<svg'))
      assert(!svg.includes('NaN'), 'Chart geometry must be finite')
      chart.dispose()
    }
  }
  console.log('PASS: all chart types render in light/dark themes, including empty distributions')

  const ring = charts.categoryRingOption([
    { name: '成功', value: 9996 },
    { name: '执行中', value: 0 },
    { name: '失败', value: 4 },
  ])
  const ringDatum = (name) => ring.series[0].data.find((row) => row.name === name)
  assert(ringDatum('失败').value >= 200, 'Non-zero slice must keep a visible minimum arc')
  assert.equal(ringDatum('失败').trueValue, 4)
  assert.equal(ringDatum('成功').value, 9996, 'Large slice keeps its true value as the arc')
  assert.equal(ringDatum('成功').trueValue, 9996)
  assert.equal(ringDatum('执行中').value, 0, 'Zero categories stay hidden')
  const ringTip = ring.tooltip.formatter({ name: '失败', data: ringDatum('失败') })
  assert(ringTip.includes('4') && ringTip.includes('真实占比 0.0%'), 'Tooltip shows real count and share')
  assert(hospitals.xxx5.failedFiles > 0, 'xxx5 detail must expose the failed-file stock')
  assert.equal(
    hospitals.xxx5.failedFiles,
    hospitals.xxx5.failureReasons.reduce((sum, row) => sum + row.value, 0),
    'Failed-file stock equals the sum of failure reasons',
  )
  assert.deepEqual(
    hospitals.xxx5.categoryCounts.map((row) => row.name),
    ['成功', '执行中', '无影像', '隔离'],
    'Ring and legend order: 成功 → 执行中 → 无影像 → 隔离（f56f061 四类互斥）',
  )
  // 失败是文件级指标单列 failedFiles/failureReasons（f56f061）：环图检查口径
  // 不得再挂「失败」类目——单位混加会虚增检查总数、扭曲成功占比
  assert(
    !hospitals.xxx5.categoryCounts.some((row) => row.name === '失败'),
    'Ring must not carry a file-level failure category',
  )
  assert(
    hospitals.xxx5.categoryCounts.find((row) => row.name === '隔离').value > 0,
    'xxx5 mock seeds quarantined/blocked jobs into the isolated category',
  )
  assert(
    overview.kpi.failedFiles > 0,
    'Overview KPI failed-file total (failures-page same source) is exposed',
  )
  const chainPrefix = [
    '已发现',
    '静默判稳中',
    '待下载',
    '下载解析中',
    '暂存待发布',
    '文件已传输',
    '收尾中',
    '已收尾（下载完成）',
    '追加中',
  ]
  assert.deepEqual(
    hospitals.xxx1.stateCounts.slice(0, chainPrefix.length).map((row) => row.name),
    chainPrefix,
    'State rows follow the canonical chain order',
  )
  console.log('PASS: ring minimum arc, failed-file stock and canonical state ordering')

  const mergedChart = echarts.init(null, null, { renderer: 'svg', ssr: true, width: 560, height: 270 })
  mergedChart.setOption({
    ...charts.reasonsBarOption(hospitals.xxx5?.failureReasons || []),
    animation: false,
  })
  const originalSeries = mergedChart.getModel().getSeriesByIndex(0)
  mergedChart.setOption(
    { ...charts.reasonsBarOption([]), animation: false },
    { notMerge: false, replaceMerge: ['series'] },
  )
  assert.equal(mergedChart.getModel().getSeriesByIndex(0), originalSeries)
  assert.equal(mergedChart.getModel().getSeriesByIndex(0).getData().count(), 0)
  mergedChart.setOption(
    { ...charts.reasonsBarOption([{ name: '解析失败', value: 3 }]), animation: false },
    { notMerge: false, replaceMerge: ['series'] },
  )
  assert.equal(mergedChart.getModel().getSeriesByIndex(0), originalSeries)
  assert.equal(mergedChart.getModel().getSeriesByIndex(0).getData().count(), 1)
  mergedChart.dispose()
  console.log('PASS: chart series reuse and transition to/from empty data without stale items')

  const routes = await Promise.all(
    [
      ['/', 'Overview'],
      ['/hospital/:code?', 'Hospital'],
      ['/failures', 'Failures'],
      ['/storage', 'Storage'],
      ['/service', 'Service'],
    ].map(async ([path, name]) => ({
      path,
      component: (await vite.ssrLoadModule('/src/views/' + name + 'View.vue')).default,
    })),
  )
  const router = createRouter({ history: createMemoryHistory(), routes })
  const appComponent = (await vite.ssrLoadModule('/src/App.vue')).default
  mountedApp = renderer.createApp(appComponent)
  mountedApp.config.warnHandler = (message) => warnings.push(message)
  mountedApp.config.errorHandler = (error) => errors.push(error)
  for (const name of [
    'el-icon',
    'el-select',
    'el-option',
    'el-input',
    'el-table',
    'el-table-column',
    'el-pagination',
    'el-alert',
    'el-skeleton',
  ])
    mountedApp.component(name, stub(name))
  mountedApp.use(router)
  globalThis.setTimeout = (callback, delay, ...args) => {
    // 30000 = App.vue meta 轮询；60000 = 页面快照轮询（PAGE_POLL_MS）。
    // 600000 = 吞吐趋势轮询：刻意走原生定时器（tickPolling 不驱动它），页面卸载时 clearTimeout 原样清除
    if (callback.name === 'run' && (delay === 30000 || delay === 60000)) {
      const token = {}
      pollTimers.set(token, callback)
      return token
    }
    return nativeSetTimeout(callback, delay, ...args)
  }
  globalThis.clearTimeout = (token) => {
    if (!pollTimers.delete(token)) nativeClearTimeout(token)
  }
  await router.push('/')
  await router.isReady()
  const tree = element('root')
  mountedApp.mount(tree)
  await settle()
  assert(textOf(tree).includes('全院积压趋势'))
  assert(!textOf(tree).includes('刷新数据'))
  assert(textOf(tree).includes('医院5'))
  assert(!textOf(tree).includes('XXX5'))
  assert.equal(
    flatten(tree).filter((node) => node.props.class?.includes('hospital-card')).length,
    meta.hospitals.length,
  )
  assert(textOf(tree).includes('同步：正常'), 'Card slot renders light label horizontally')
  assert(textOf(tree).includes('今日同步'))
  assert(textOf(tree).includes('累计同步'))
  const cardTexts = flatten(tree)
    .filter((node) => node.props.class?.includes('hospital-card'))
    .map(textOf)
  assert(
    cardTexts[0].includes('医院5'),
    '有实际失败的医院排在最前，扫描偏慢不再排入需关注',
  )
  const search = flatten(tree).find((node) => node.type === 'el-input')
  search.props.onChange('XXX5')
  await settle()
  assert.equal(flatten(tree).filter((node) => node.props.class?.includes('hospital-card')).length, 1)
  // 搜索只剩 xxx5 一张卡：进程运行时，角标以实际失败数为准，心跳和积压不影响。
  for (const [lights, expectFail] of [
    [{ failedFiles: 0, activity: 'green', failure: 'green', sync: 'green', backlog: 'red' }, false],
    [{ failedFiles: 0, activity: 'red', failure: 'green', sync: 'red', backlog: 'green' }, false],
    [{ failedFiles: 100, activity: 'green', failure: 'red', sync: 'red', backlog: 'red' }, true],
    [{ failedFiles: 1, activity: 'green', failure: 'yellow', sync: 'yellow', backlog: 'green' }, true],
  ]) {
    fixtures.overview = {
      ...overview,
      hospitals: overview.hospitals.map((h) => (h.code === 'xxx5' ? { ...h, ...lights } : h)),
    }
    await tickPolling()
    assert(
      textOf(flatten(tree).find((node) => node.props.class?.includes('hospital-card'))).includes('存在失败') === expectFail,
      '角标按失败面二元（存在失败应' + (expectFail ? '出现' : '隐没') + '）',
    )
  }
  // 七院无失败且主程序运行，即使心跳、积压全部红，横幅、正常数与筛选仍须正常。
  const healthyOverview = {
    ...overview,
    mainServiceState: 'running',
    kpi: { ...overview.kpi, failedFiles: 0 },
    warnings: [],
    alerts: [],
    hospitals: overview.hospitals.map((hospital) => ({
      ...hospital,
      onboarded: true,
      activity: 'red',
      failure: 'green',
      sync: 'red',
      backlog: 'red',
      failedFiles: 0,
      oldestPendingHours: 888,
    })),
  }
  const banner = () => flatten(tree).find((node) => node.props.class?.includes('health-banner'))
  const summaryValues = () =>
    flatten(banner())
      .filter((node) => node.props['data-value'] !== undefined)
      .map((node) => node.props['data-value'])
  const attentionButton = () =>
    flatten(tree).find((node) => node.type === 'button' && textOf(node).includes('需关注'))
  search.props.onChange('')
  fixtures.overview = healthyOverview
  await tickPolling()
  assert(textOf(banner()).includes('同步运行正常'), '历史积压不能把同步正常、零告警的总览染红')
  assert.deepEqual(summaryValues(), [String(meta.hospitals.length), String(meta.hospitals.length), '0'])
  assert(textOf(tree).includes('积压：异常'), '积压仍在卡片展示，不抹掉积压事实')
  assert.equal(flatten(attentionButton()).find((node) => node.props['data-value'] !== undefined).props['data-value'], '0')
  attentionButton().props.onClick()
  await settle()
  assert.equal(flatten(tree).filter((node) => node.props.class?.includes('hospital-card')).length, 0)
  flatten(tree).find((node) => node.type === 'button' && textOf(node).includes('全部医院')).props.onClick()
  await settle()

  // 失败以明细同源计数为准；扫描偏慢不再是异常，失败数未知仍不能当零。
  for (const [lights, expectedState] of [
    [{ failure: 'yellow', sync: 'yellow', failedFiles: 14 }, 'yellow'],
    [{ failure: 'red', sync: 'red', failedFiles: 100 }, 'red'],
    [{ failure: 'grey', sync: 'grey', failedFiles: null }, 'grey'],
  ]) {
    fixtures.overview = {
      ...healthyOverview,
      kpi: { ...healthyOverview.kpi, failedFiles: lights.failedFiles },
      hospitals: healthyOverview.hospitals.map((hospital, index) => index === 0 ? { ...hospital, ...lights } : hospital),
    }
    await tickPolling()
    assert(banner().props.class.includes('health-' + expectedState))
    if (lights.failedFiles > 0) assert.match(textOf(banner()), /1 家医院/)
    assert.equal(summaryValues()[1], String(meta.hospitals.length - 1))
  }
  for (const level of ['yellow', 'red']) {
    fixtures.overview = { ...healthyOverview, alerts: [{ kind: 'metric', level, text: '存储告警' }] }
    await tickPolling()
    assert(banner().props.class.includes('health-green'), '无失败且主程序在运行，其他指标不改变正常')
    assert.equal(summaryValues()[2], '0')
    assert(textOf(tree).includes('其他指标参考'), '参考指标仍可展开查看')
  }
  fixtures.overview = { ...healthyOverview, warnings: ['最老在途查询失败'] }
  await tickPolling()
  assert(textOf(banner()).includes('同步运行正常'), '无关指标查询失败不改变两个核心事实')
  assert(flatten(tree).some((node) => node.type === 'el-alert' && node.props.title === '最老在途查询失败'), '数据提示仍保留')
  fixtures.overview = {
    ...healthyOverview,
    mainServiceState: 'missing',
    alerts: [{ kind: 'service', level: 'red', text: '主服务进程未发现' }],
  }
  await tickPolling()
  assert(textOf(banner()).includes('主程序未运行'))
  assert.deepEqual(summaryValues(), [String(meta.hospitals.length), '0', '1'])
  for (const state of ['unknown', undefined]) {
    fixtures.overview = { ...healthyOverview, mainServiceState: state }
    await tickPolling()
    assert(textOf(banner()).includes('运行状态待确认'), '主程序状态无法取得时不猜测正常')
    assert.equal(summaryValues()[1], '0')
  }
  fixtures.overview = {
    ...healthyOverview,
    hospitals: [...healthyOverview.hospitals, { code: 'offline', name: '未接入院', onboarded: false, sync: 'grey', backlog: 'grey' }],
  }
  await tickPolling()
  assert(textOf(banner()).includes('同步运行正常'), '未接入院不计作运行异常')
  console.log('PASS: normal means zero failure items and a running main process; other metrics stay informational')

  fixtures.overview = overview
  await tickPolling()
  const themeToggle = flatten(tree).find((node) => node.props.class === 'theme-toggle')
  const previousTheme = store.dark
  themeToggle.props.onClick()
  assert.equal(store.dark, !previousTheme)

  await router.push('/hospital/xxx5')
  await settle()
  assert(textOf(tree).includes('医院5 · 医院详情'))
  assert(textOf(tree).includes('扫描失败'))
  assert(textOf(tree).includes('同步状态明细'), 'State card renamed from 台账状态明细')
  assert(!textOf(tree).includes('台账状态明细'))
  assert(textOf(tree).includes('失败文件'), 'File-level failure stock surfaced on the state card')
  assert(
    textOf(tree).includes('与失败明细页同源'),
    'State card notes the failures-page same-source semantics',
  )
  const hospitalCharts = flatten(tree).filter((node) => node.type === 'chart-stub')
  const chartInstances = hospitalCharts.map((node) => node.props.instance)
  const selector = flatten(tree).find((node) => node.type === 'el-select')
  assert(!selector.props.filterable, 'Hospital selector must not accept input')
  heldHospitals.set('/api/hospitals/xxx1', null)
  selector.props.onChange('xxx1')
  await settle()
  assert(
    textOf(tree).includes('医院5 · 医院详情'),
    'Keep the displayed hospital identity until the response arrives',
  )
  assert(
    !flatten(tree).some((node) => node.props.class?.includes('initial-loading')),
    'Do not replace charts with a skeleton',
  )
  assert.deepEqual(
    flatten(tree).filter((node) => node.type === 'chart-stub'),
    hospitalCharts,
  )
  heldHospitals.get('/api/hospitals/xxx1')()
  heldHospitals.delete('/api/hospitals/xxx1')
  await settle()
  assert(textOf(tree).includes('医院1 · 医院详情'))
  assert(!textOf(tree).includes('医院5 · 医院详情'))
  assert.deepEqual(
    flatten(tree)
      .filter((node) => node.type === 'chart-stub')
      .map((node) => node.props.instance),
    chartInstances,
    'Switching hospitals must reuse chart instances',
  )

  await router.push('/failures')
  await settle()
  let failureSelects = flatten(tree).filter((node) => node.type === 'el-select')
  assert.equal(failureSelects[0].props.modelValue, '', 'Default to all hospitals, not the first one')
  assert(textOf(failureSelects[0]).includes('全部医院'))
  assert(textOf(failureSelects[0]).includes('有失败'))
  assert(textOf(failureSelects[0]).includes('无失败记录'))
  assert(!textOf(tree).includes('定位问题，从一条记录开始'))
  assert(
    flatten(tree).indexOf(failureSelects[0]) <
      flatten(tree).findIndex((node) => node.props.class?.includes('failure-summary')),
  )
  assert.equal(
    flatten(tree).find((node) => node.type === 'el-table').props.data.length,
    Math.min(20, failures.total),
  )
  const failureTable = flatten(tree).find((node) => node.type === 'el-table')
  failureSelects[0].props.onChange('xxx1')
  await settle()
  assert.equal(
    flatten(tree).find((node) => node.type === 'el-table'),
    failureTable,
    'Filters reuse table instance',
  )
  failureSelects = flatten(tree).filter((node) => node.type === 'el-select')
  assert(
    flatten(failureSelects[1])
      .filter((node) => node.props.class?.includes('option-count'))
      .every((node) => node.props.class.includes('count-good')),
  )
  assert(
    textOf(failureSelects[0]).includes('有失败'),
    'Healthy hospital must not hide other hospital failures',
  )
  await router.push('/failures?hospital=xxx5')
  await settle()
  assert(requests.some((path) => path.includes('failures?hospital=xxx5')))
  if (failures.total > 20) {
    flatten(tree)
      .find((node) => node.type === 'el-pagination')
      .props.onChange(2)
    await settle()
    assert(requests.at(-1).includes('page=2'))
    assert.equal(flatten(tree).find((node) => node.type === 'el-pagination').props.currentPage, 2)
  }
  const selects = flatten(tree).filter((node) => node.type === 'el-select')
  selects[1].props.onChange(failures.reasons[0])
  await settle()
  assert(requests.at(-1).includes('page=1'))
  assert(requests.at(-1).includes('reason='))
  const reasonOptions = flatten(tree).filter((node) => node.props.class?.includes('option-count'))
  assert(reasonOptions.some((node) => node.props.class.includes('count-critical')))
  assert(textOf(tree).includes('医院5 / ' + failures.reasons[0]))

  // A new filter request must retain old records until it commits, and reject late responses.
  heldHospitals.set('/api/failures', null)
  flatten(tree)
    .filter((node) => node.type === 'el-select')[0]
    .props.onChange('xxx1')
  await settle()
  const releaseOldFailureRequest = heldHospitals.get('/api/failures')
  assert(textOf(tree).includes('上次筛选下的失败文件'))
  assert(textOf(tree).includes('暂时保留上次记录'))
  assert(
    flatten(tree)
      .filter((node) => node.props.class?.includes('option-count'))
      .every((node) => node.props.class.includes('count-unknown')),
  )
  heldHospitals.delete('/api/failures')
  flatten(tree)
    .filter((node) => node.type === 'el-select')[0]
    .props.onChange('')
  await settle()
  releaseOldFailureRequest()
  await settle()
  assert(textOf(tree).includes('全部医院 / ' + failures.reasons[0]))
  assert(!textOf(tree).includes('上次筛选下的失败文件'))

  failureOverride = { items: [], reasons: failures.reasons, warnings: ['测试：失败统计不可用'] }
  await tickPolling()
  assert(
    flatten(tree)
      .filter((node) => node.props.class?.includes('option-count'))
      .every((node) => node.props.class.includes('count-unknown')),
  )
  assert(textOf(tree).includes('统计待获取'))
  failureOverride = null
  await tickPolling()
  console.log(
    'PASS: all-hospital default, scoped counts/colors, stable filter transitions and unavailable statistics',
  )

  await router.push('/storage')
  await settle()
  assert(textOf(tree).includes('预计距离停摆红线'))
  assert(textOf(tree).includes('SeaweedFS 存储集群'))
  assert(textOf(tree).includes('红线前余量'))
  assert(textOf(tree).includes('观测期日均变化'))
  assert(textOf(tree).includes('演示模式'))
  assert(textOf(tree).includes('不能确认底层实际物理余量'))
  assert(!textOf(tree).includes('可用卷槽位'))
  assert(!textOf(tree).includes('暂存区文件'))
  assert(!textOf(tree).includes('物理总容量'))
  assert(textOf(tree).includes('各院文件量'))
  // 写入探针卡：mock 健康结果绿；注入失败/停用形态核对灯位与错误现场
  assert(textOf(tree).includes('存储写入可用性'))
  assert(textOf(tree).includes('写入正常'), 'Mock probe renders healthy badge')
  fixtures.storage = {
    ...storage,
    probe: { ...storage.probe, ok: false, error: '写入 probe-3.bin 失败: 设备上没有空间' },
  }
  await tickPolling()
  assert(textOf(tree).includes('写入失败'))
  assert(textOf(tree).includes('设备上没有空间'))
  fixtures.storage = { ...storage, probe: { ...storage.probe, enabled: false, ran: false } }
  await tickPolling()
  assert(textOf(tree).includes('未启用'))
  fixtures.storage = {
    ...storage,
    probe: { ...storage.probe, ran: false, attemptStartedAtMs: Date.now() - 120 * 60_000 },
  }
  await tickPolling()
  assert(textOf(tree).includes('首轮卡死'), 'First attempt older than watchdog threshold shows yellow')
  fixtures.storage = {
    ...storage,
    probe: { ...storage.probe, ran: false, attemptStartedAtMs: Date.now() - 60_000 },
  }
  await tickPolling()
  assert(textOf(tree).includes('等待首轮'), 'Fresh first attempt stays waiting, not dead')
  fixtures.storage = storage
  await tickPolling()
  await router.push('/service')
  await settle()
  assert(textOf(tree).includes('影像同步主服务'))
  assert(textOf(tree).includes('监控服务'))
  assert(textOf(tree).includes('运行中'), 'Monitor card carries a running badge')
  // 监控累计运行（20260924）：mock 带演示累计——主数字=累计、本次降为明细行；
  // 注入无累计形态（live 趋势库不可用的回落）核对只显示本次运行
  assert(textOf(tree).includes('累计运行'), 'Monitor card promotes cumulative uptime as headline')
  assert(textOf(tree).includes('本次运行'), 'Session uptime kept as secondary detail')
  fixtures.system = {
    ...system,
    self: { ...system.self, cumulativeUptimeSeconds: null, cumulativeSince: null },
  }
  await tickPolling()
  assert(textOf(tree).includes('已连续运行'), 'Falls back to session-only uptime without cumulative')
  fixtures.system = system
  await tickPolling()
  // 主服务累计运行（20260930）：跨服务重启累加；停止态显示停止前冻结的累计
  assert(textOf(tree).includes('跨服务重启持续累加'), 'Service card marks restart-cumulative uptime')
  fixtures.system = {
    ...system,
    service: { ...system.service, state: 'missing', uptimeSeconds: null },
  }
  await tickPolling()
  assert(textOf(tree).includes('停止前累计运行'), 'Stopped service keeps frozen cumulative uptime')
  assert(textOf(tree).includes('再启动继续累加'), 'Frozen line explains resume semantics')
  fixtures.system = system
  await tickPolling()
  assert(textOf(tree).includes('磁盘与网络吞吐'))
  assert(textOf(tree).includes('吞吐趋势'))
  assert(textOf(tree).includes('整机口径 · 10 秒采样'), 'Trend card subtitle marks whole-machine sampling semantics')
  assert(
    flatten(tree).some(
      (node) => node.type === 'chart-stub' && typeof node.props.onWheelCapture === 'function',
    ),
    'Trend chart carries the capture-phase wheel takeover via attr fallthrough (@wheel.capture compiles to onWheelCapture)',
  )
  assert(!textOf(tree).includes('/opt/xxx-sync/sync-main.jar'))
  assert(!flatten(tree).some((node) => node.type === 'details'), 'Never show a mock launch command')
  const selfCard = () => flatten(tree).find((node) => node.props.class?.includes('self-card'))
  assert(textOf(selfCard()).includes('运行中'))
  fixtures.system = {
    ...system,
    mode: 'live',
    service: { ...system.service, cmdline: 'java -jar /verified/dicom-parser.jar' },
  }
  await tickPolling()
  assert(textOf(tree).includes('查看实际进程命令（已脱敏）'))
  assert(textOf(tree).includes('java -jar /verified/dicom-parser.jar'))
  fixtures.system = new Error('测试：监控连接失败')
  await tickPolling()
  assert(textOf(selfCard()).includes('连接失败'))
  assert(!textOf(selfCard()).includes('运行中'), 'Cached HTML is not proof the service is still alive')
  fixtures.system = system
  await tickPolling()
  // 主机开机时长缺测（20261008 外审 R3）：mock 缺测＝演示标注照旧；
  // live 缺测＝采集缺测，标成演示会误导排障
  assert(textOf(tree).includes('未知（演示）'), 'Mock missing host uptime keeps the demo label')
  fixtures.system = {
    ...system,
    mode: 'live',
    host: { os: 'Linux', cpuCores: 2, cpuPercent: null, memPercent: null },
    service: { state: 'running', pid: 123, cpuPercent: null, rssGb: null, threads: null },
  }
  await tickPolling()
  assert(textOf(tree).includes('采集不可用'))
  assert(!textOf(tree).includes('资源余量充足'))
  assert(textOf(tree).includes('主机已开机'), 'Host uptime caption present')
  assert(textOf(tree).includes('未知'), 'Live missing host uptime shows unknown')
  assert(!textOf(tree).includes('未知（演示）'), 'Live missing uptime must not carry the demo label')
  assert.deepEqual(errors, [], 'Partial host metrics must render without null.toFixed errors')
  fixtures.system = system
  await tickPolling()
  console.log(
    'PASS: provenance labels, no invented command, actual command disclosure and honest self health',
  )
  const hiddenHospitalCharts = hospitalCharts.map((node) => node.props.instance)
  const cachedCount = hospitals.xxx1.categoryCounts.find((row) => row.name === '成功')
  cachedCount.value += 1
  await tickPolling()
  await router.push('/hospital/xxx1')
  await settle()
  assert.deepEqual(
    flatten(tree)
      .filter((node) => node.type === 'chart-stub')
      .map((node) => node.props.instance),
    hiddenHospitalCharts,
  )
  assert(
    flatten(tree).some((node) => node.props['data-value'] === fmtNum(cachedCount.value)),
    'The inactive page must receive current data',
  )
  assert(
    !flatten(tree).some((node) => node.props.class?.includes('number-enter')),
    'Cached background updates must not replay on activation',
  )
  assert(!textOf(tree).includes('刷新数据'))
  console.log(
    'PASS: five pages, search, theme switch, hospital switching, deep links, filters and pagination',
  )

  fixtures.overview = {
    ...overview,
    mode: 'live',
    warnings: ['测试：采集不可用'],
    hospitals: [],
    alerts: [],
    mainServiceState: 'unknown',
    kpi: { ...overview.kpi, failedFiles: null, storagePercent: -1, filesToday: null, bytesTodayGb: null },
  }
  meta.mode = 'live'
  await tickPolling()
  await router.push('/')
  await settle()
  assert(textOf(tree).includes('运行状态待确认'))
  assert(textOf(tree).includes('当日数据尚未建立'))
  fixtures.overview = new Error('测试连接失败')
  await tickPolling()
  assert(textOf(tree).includes('数据更新失败'))
  assert(textOf(tree).includes('当前保留上次成功获取的数据'))
  fixtures.storage = { filesystems: [], shares: [], warnings: ['测试：存储不可用'] }
  await tickPolling()
  await router.push('/storage')
  await settle()
  assert(textOf(tree).includes('暂未获得文件系统容量'))
  fixtures.system = { mode: 'live', deps: [{ name: '360_db', state: 'down' }], warnings: [] }
  await tickPolling()
  await router.push('/service')
  await settle()
  assert(textOf(tree).includes('探测未启用'))
  assert(textOf(tree).includes('主机资源暂不可用'))
  assert.deepEqual(errors, [], 'No Vue render errors')
  assert.deepEqual(warnings, [], 'No Vue template warnings')
  console.log('PASS: degraded/unknown states, request failures and disabled probes')
} finally {
  mountedApp?.unmount()
  globalThis.setTimeout = nativeSetTimeout
  globalThis.clearTimeout = nativeClearTimeout
  await vite.close()
  globalThis.fetch = nativeFetch
}
