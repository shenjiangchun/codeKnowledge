/**
 * 2026-12-30 PERF-3：echarts 按需注册（只打包用到的 5 种图表 + 5 个组件 + Canvas 渲染器）。
 * 之前 4 个组件都是 `import * as echarts from 'echarts'` 全量引入（单 chunk ~1MB）；
 * 这里集中注册一次，组件改为 `import * as echarts from 'echarts/core'` + `import '@/utils/echartsSetup'`。
 */
import * as echarts from 'echarts/core'
import { BarChart, GraphChart, HeatmapChart, SankeyChart, TreemapChart } from 'echarts/charts'
import {
  GraphicComponent,
  GridComponent,
  LegendComponent,
  TooltipComponent,
  VisualMapComponent,
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

echarts.use([
  BarChart,
  GraphChart,
  HeatmapChart,
  SankeyChart,
  TreemapChart,
  GraphicComponent,
  GridComponent,
  LegendComponent,
  TooltipComponent,
  VisualMapComponent,
  CanvasRenderer,
])

export default echarts
