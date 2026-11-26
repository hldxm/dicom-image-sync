// 医院展示名仅作界面标识；代码（code）才是接口与台账的唯一键。
// xxx6/xxx7/xxx8 = 医院11 系三家院的台账 code，页面上归并为"医院11"一张卡。
export const HOSPITAL_NAMES = {
  xxx1: '医院1',
  xxx2: '医院2',
  xxx3: '医院3',
  xxx4: '医院4',
  xxx5: '医院5',
  xxx11: '医院11',
  xxx6: '医院11',
  xxx7: '医院11',
  xxx8: '医院11',
  xxx10: '医院10',
}

export function hospitalName(code, configuredName) {
  if (configuredName && /[\u3400-\u9fff]/.test(configuredName)) return configuredName
  return HOSPITAL_NAMES[String(code || configuredName || '').toLowerCase()] || '未命名医院'
}

export function normalizeHospitalNames(path, data) {
  if (!data || typeof data !== 'object') return data
  if (data.hospitals)
    data.hospitals = data.hospitals.map((h) => ({ ...h, name: hospitalName(h.code, h.name) }))
  if (path.startsWith('/api/hospitals/')) data.name = hospitalName(data.code, data.name)
  if (path.startsWith('/api/storage') && data.shares) {
    data.shares = data.shares.map((row) => ({ ...row, name: hospitalName(row.name, row.name) }))
  }
  if (data.alerts)
    data.alerts = data.alerts.map((alert) => ({
      ...alert,
      text: alert.text.replace(
        /\b(xxx6|xxx7|xxx8|xxx1|xxx2|xxx3|xxx4|xxx5|xxx11|xxx10)\b/gi,
        (code) => hospitalName(code),
      ),
    }))
  return data
}
