/**
 * 图表色板：echarts/mermaid 等 canvas/序列化场景不解析 CSS var()，
 * 统一从这里运行时读取一次 V3 设计令牌（global.css / element-overrides.css）。
 * 若 document 不可用（单测），回落到与令牌一致的默认值。
 */
function readVar(name: string, fallback: string): string {
  if (typeof document === 'undefined') return fallback
  const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim()
  return v || fallback
}

export const chartColors = {
  primary: readVar('--el-color-primary', '#2563eb'),
  accentHover: readVar('--color-accent-hover', '#1d4ed8'),
  accentSoft: readVar('--color-accent-light', '#eaf1fe'),
  success: readVar('--color-success', '#137333'),
  warn: readVar('--color-warn', '#9a5407'),
  danger: readVar('--color-danger', '#b42318'),
  ink: readVar('--color-ink', '#2b3340'),
  icon: readVar('--color-icon', '#6f7a89'),
  textPrimary: readVar('--color-text-primary', '#15191f'),
  textSecondary: readVar('--color-text-secondary', '#556070'),
  textMuted: readVar('--color-text-muted', '#556070'),
  border: readVar('--color-border', '#e3e7ec'),
  borderStrong: readVar('--color-border-strong', '#7d8796'),
  surface: readVar('--color-surface', '#ffffff'),
  surface2: readVar('--color-surface-2', '#f1f3f6'),
  surface3: readVar('--color-surface-3', '#e4e8ee'),
}
