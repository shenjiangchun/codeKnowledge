import { createApp } from 'vue'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import '@/styles/element-overrides.css'
import * as ElementPlusIconsVue from '@element-plus/icons-vue'

import App from './App.vue'
import router from './router'
import pinia from './stores'
import { createWriteDirective } from '@/directives/write'
import '@/styles/global.css'

// 开发环境 Mock WebSocket 已禁用
// MockWebSocket 仅用于 Dialog 组件的独立测试
// 全局启用会拦截所有 WebSocket，导致实时通道无法连接后端
// 如需测试 Dialog，请在 Dialog 组件内手动启用 Mock

const app = createApp(App)

// 注册 Element Plus 图标
for (const [key, component] of Object.entries(ElementPlusIconsVue)) {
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