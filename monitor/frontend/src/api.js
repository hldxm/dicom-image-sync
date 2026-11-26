import { ref, onUnmounted, toValue } from 'vue'
import { normalizeHospitalNames } from './lib/hospitals'

export async function api(path, timeoutMs = 15000) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeoutMs)
  try {
    const res = await fetch(path, { signal: controller.signal })
    if (!res.ok) {
      let message = res.statusText
      try {
        const body = await res.json()
        if (body && body.error) message = body.error
      } catch (e) {
        if (controller.signal.aborted) throw e
        /* 忽略非 JSON 响应 */
      }
      throw new Error(message)
    }
    return normalizeHospitalNames(path, await res.json())
  } catch (e) {
    if (controller.signal.aborted) throw new Error('请求超时，将自动重试')
    throw e
  } finally {
    clearTimeout(timer)
  }
}

/**
 * 页面轮询间隔：服务端每 snapshot-minutes 分钟整点发布新快照，前端只以短周期
 * 取现成数据（命中缓存亚秒返回）。不能与服务端周期对齐成同长轮询——浏览器与
 * 服务端时钟漂移会让轮询恰好落在发布前一秒，多看一整轮旧数据；60 秒取一次，
 * 换新最迟 1 分钟内可见，其余轮询拿到相同载荷零动画。
 */
export const PAGE_POLL_MS = 60_000

/**
 * 轮询：立即执行一次 + 定时刷新。
 * 保留已获取数据；只接收最新请求，避免快速切换筛选时旧响应覆盖新结果。
 */
export function usePoll(fn, intervalMs) {
  const data = ref(null)
  const error = ref(null)
  const lastUpdated = ref(null)
  const loading = ref(false)
  let timer = null
  let requestId = 0
  let disposed = false

  const run = async () => {
    if (disposed) return
    const current = ++requestId
    clearTimeout(timer)
    loading.value = true
    try {
      const result = await fn()
      if (disposed || current !== requestId) return
      data.value = result
      error.value = null
      lastUpdated.value = new Date()
    } catch (e) {
      if (disposed || current !== requestId) return
      error.value = e.message
    } finally {
      if (!disposed && current === requestId) {
        loading.value = false
        timer = setTimeout(run, toValue(intervalMs))
      }
    }
  }

  run()
  onUnmounted(() => {
    disposed = true
    ++requestId
    clearTimeout(timer)
  })
  return { data, error, lastUpdated, loading, refresh: run }
}

export function fmtBytes(bytes) {
  if (!Number.isFinite(bytes) || bytes < 0) return '—'
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  if (bytes < 1024 * 1024 * 1024) return (bytes / 1024 / 1024).toFixed(1) + ' MB'
  if (bytes < 1024 ** 4) return (bytes / 1024 ** 3).toFixed(2) + ' GB'
  if (bytes < 1024 ** 5) return (bytes / 1024 ** 4).toFixed(2) + ' TB'
  return (bytes / 1024 ** 5).toFixed(2) + ' PB'
}

export function fmtNum(n) {
  return n == null ? '—' : Number(n).toLocaleString('zh-CN')
}
