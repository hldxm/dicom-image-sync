// 新鲜度窗口 = 3 个轮询周期（PAGE_POLL_MS 60 秒）：正常轮询必在窗口内命中，
// 超窗说明接口响应停了——状态灯不保留绿色
export const responseIsFresh = (updatedAt, now, windowSeconds = 180) =>
  updatedAt instanceof Date &&
  Number.isFinite(updatedAt.getTime()) &&
  now >= updatedAt.getTime() &&
  now - updatedAt.getTime() <= windowSeconds * 1000
// 正常 = 失败明细（默认全量口径）无失败项，并且主程序进程在运行。
// 心跳、积压、存储等指标不参与；核心事实未知不能当成零失败或进程正常。
export const runtimeState = (failedFiles, mainServiceState) => {
  if (mainServiceState === 'missing') return 'red'
  if (Number.isFinite(failedFiles) && failedFiles > 0) return failedFiles >= 100 ? 'red' : 'yellow'
  if (mainServiceState !== 'running' || failedFiles !== 0) return 'grey'
  return 'green'
}
export const hospitalState = (hospital, mainServiceState) =>
  hospital.onboarded === false ? 'grey' : runtimeState(hospital.failedFiles, mainServiceState)

export const hospitalBadge = (hospital, mainServiceState) => {
  const state = hospitalState(hospital, mainServiceState)
  if (hospital.onboarded === false) return { state, label: '未接入' }
  if (mainServiceState === 'missing') return { state, label: '主程序未运行' }
  if (hospital.failedFiles > 0) return { state, label: '存在失败' }
  return { state, label: state === 'green' ? '正常' : '状态待确认' }
}

// Only sum timestamps reported by every hospital. Missing samples are not zeros.
export function aggregateBacklog(hospitals = []) {
  if (!hospitals.length) return []
  const byTime = new Map()
  for (const hospital of hospitals) {
    const points = new Map(
      (hospital.backlogSpark || []).filter((point) => Number.isFinite(point[0]) && Number.isFinite(point[1])),
    )
    for (const [time, value] of points) {
      const current = byTime.get(time) || { total: 0, count: 0 }
      current.total += value
      current.count++
      byTime.set(time, current)
    }
  }
  return [...byTime]
    .sort((a, b) => a[0] - b[0])
    .map(([time, sample]) => [time, sample.count === hospitals.length ? sample.total : null])
}

export const percentText = (value) => (Number.isFinite(value) && value >= 0 ? value.toFixed(1) + '%' : '未知')
export const storageState = (value, warnline = 85, redline = 95) =>
  !Number.isFinite(value) || value < 0
    ? 'grey'
    : value >= redline
      ? 'red'
      : value >= warnline
        ? 'yellow'
        : 'green'
export const durationHours = (value) =>
  value == null || value < 0
    ? '—'
    : value >= 24
      ? (value / 24).toFixed(1) + ' 天'
      : Math.round(value) + ' 小时'

export function daysToRedline(filesystem, growth) {
  if (
    !filesystem ||
    !Number.isFinite(filesystem.percent) ||
    filesystem.percent < 0 ||
    !(filesystem.totalGb > 0)
  )
    return null
  if (filesystem.percent >= filesystem.redline) return 0
  if (!(growth > 0)) return null
  return Math.max(0, ((filesystem.totalGb * filesystem.redline) / 100 - filesystem.usedGb) / growth)
}
