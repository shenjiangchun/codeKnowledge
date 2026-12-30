import { createApp, type Component } from 'vue'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import '@/styles/element-overrides.css'
// 2026-12-30 PERF-3：按需注册 Element Plus 图标——原来 `import * as ElementPlusIconsVue` 全量注册 293 个图标，
// 全部打进 es chunk；这里只注册模板里实际用到的图标（其余图标由各组件自己 import 使用）
import {
  ArrowDown, ArrowLeft, ArrowRight, ArrowUp, Bell, Bottom, CaretRight, ChatDotRound, Check,
  CircleClose, CircleCloseFilled, Close, Collection, Connection, Cpu, DataAnalysis, Delete, Document,
  DocumentCopy, Download, Edit, EditPen, FolderAdd, FolderOpened, Grid, InfoFilled, Link, List, Loading,
  Menu, Minus, Monitor, Operation, Plus, Promotion, QuestionFilled, Refresh, RefreshRight, Right, Search,
  Select, Service, SetUp, Setting, Shop, StarFilled, SuccessFilled, SwitchButton, Timer, Tools, Top,
  Upload, User, VideoPlay, View, Warning, WarningFilled,
} from '@element-plus/icons-vue'

import App from './App.vue'
import router from './router'
import pinia from './stores'
import { createWriteDirective } from '@/directives/write'
import '@/styles/global.css'

// 开发环境 Mock WebSocket 已禁用
// MockWebSocket 仅用于 Dialog 组件的独立测试
// 全局启用会拦截所有 WebSocket，导致实时通道无法连接后端
// 如需测试 Dialog，请在组件内手动启用 Mock

const app = createApp(App)

// 注册用到的 Element Plus 图标（按需，见上方 PERF-3 说明）
const ElementPlusIcons: Record<string, Component> = {
  ArrowDown, ArrowLeft, ArrowRight, ArrowUp, Bell, Bottom, CaretRight, ChatDotRound, Check,
  CircleClose, CircleCloseFilled, Close, Collection, Connection, Cpu, DataAnalysis, Delete, Document,
  DocumentCopy, Download, Edit, EditPen, FolderAdd, FolderOpened, Grid, InfoFilled, Link, List, Loading,
  Menu, Minus, Monitor, Operation, Plus, Promotion, QuestionFilled, Refresh, RefreshRight, Right, Search,
  Select, Service, SetUp, Setting, Shop, StarFilled, SuccessFilled, SwitchButton, Timer, Tools, Top,
  Upload, User, VideoPlay, View, Warning, WarningFilled,
}
for (const [key, component] of Object.entries(ElementPlusIcons)) {
  app.component(key, component)
}

// Element Plus 全局装中文语言包：表格空状态「No Data」、分页「Total / Go to」、
// 弹框的 OK / Cancel、日期选择器等组件自带的英文文案，一次全部变成中文
app.use(ElementPlus, { locale: zhCn })
app.use(router)
app.use(pinia)
// v6.0 team-platform：写操作入口按角色隐藏（v-write）
app.directive('write', createWriteDirective(pinia))

app.mount('#app')