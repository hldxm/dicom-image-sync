import { store } from './store'

export const isDark = () => store.dark
export const SERIES = () =>
  isDark()
    ? ['#7a9eff', '#a798ec', '#4dc9ba', '#dba063', '#d58aae', '#859bb7']
    : ['#5279df', '#9274d1', '#33a99c', '#c88a45', '#bd7096', '#7189a7']

export const STATUS = { good: '#20a184', warning: '#d79828', critical: '#df6270', grey: '#8795a9' }
export const LIGHT_COLORS = {
  green: STATUS.good,
  yellow: STATUS.warning,
  red: STATUS.critical,
  grey: STATUS.grey,
}
export const LIGHT_LABELS = { green: '正常', yellow: '预警', red: '异常', grey: '未知' }
export const BAR_FILL = () => (isDark() ? '#7a9eff' : '#6c8ce0')
export const CATEGORY_COLORS = () => ({
  成功: STATUS.good,
  执行中: SERIES()[0],
  失败: STATUS.critical,
  无影像: STATUS.grey,
  隔离: STATUS.warning,
})
export const ink = () =>
  isDark()
    ? {
        primary: '#e6edf7',
        secondary: '#9faec3',
        muted: '#8595ae',
        grid: '#28364b',
        axis: '#34435a',
        surface: '#192538',
      }
    : {
        primary: '#25334b',
        secondary: '#718096',
        muted: '#8492a8',
        grid: '#edf0f6',
        axis: '#e2e8f1',
        surface: '#ffffff',
      }
export const hospitalColor = (index) => SERIES()[index % SERIES().length]
