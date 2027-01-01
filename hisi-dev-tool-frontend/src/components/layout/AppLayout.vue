<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import AppHeader from './AppHeader.vue'
import AppSidebar from './AppSidebar.vue'
import { useAuthStore } from '@/stores/auth'
import { useTeamStore } from '@/stores/team'
import { useShell } from '@/composables/useShell'
import { useSelectEscape } from '@/composables/useSelectEscape'
import { loadIdentity } from '@/utils/identityCatalog'

const authStore = useAuthStore()
onMounted(() => {
  authStore.init()
  // v8：提前拉一次身份目录（物理路径 → repoId、团队多仓库清单），失败时各页按路径透传
  void loadIdentity()
})
// 「登录后拉团队项目清单」的监听在 stores/team 里，布局根先把这个 store 建好：
// 不管落在哪个页面、侧栏是展开还是折叠成图标轨，登录态一出现清单就会去拉（P18）
useTeamStore()
// 对话框/抽屉里用过下拉之后，Esc 仍然关得掉（Element Plus 的 el-select 会吞掉 Esc）
useSelectEscape()

const route = useRoute()
// 图谱类整宽页面由路由 meta.fullBleed 逃生，不走 1320px 内容上限
const fullBleed = computed(() => Boolean(route.meta.fullBleed))

// v7.0 M5.1：移动端侧栏抽屉（≤720px 覆盖式展开，路由切换自动收起）
const mobileOpen = ref(false)
const { pendingCreate } = useShell()
watch(() => route.fullPath, () => {
  mobileOpen.value = false
  // 「落地即新建」只对目标页有效：用户改去了别的页面就把请求清掉，免得日后误弹新建对话框
  if (pendingCreate.value && route.path !== pendingCreate.value) {
    pendingCreate.value = null
  }
})
</script>

<template>
  <el-container class="app-layout">
    <AppSidebar :mobile-open="mobileOpen" @close="mobileOpen = false" />
    <el-container class="main-container">
      <AppHeader @toggle-menu="mobileOpen = !mobileOpen" />
      <el-main class="app-main">
        <div :class="fullBleed ? 'page-bleed' : 'page-in'">
          <router-view v-slot="{ Component, route: r }">
            <keep-alive>
              <component :is="Component" :key="r.fullPath" />
            </keep-alive>
          </router-view>
        </div>
      </el-main>
    </el-container>
  </el-container>
</template>

<style scoped>
.app-layout {
  height: 100vh;
  width: 100%;
}

.main-container {
  flex-direction: column;
  flex: 1;
  overflow: hidden;
}

.app-main {
  background-color: var(--color-bg);
  padding: 20px 24px 48px;
  overflow-y: auto;
  flex: 1;
}

/* 整宽逃生口（图谱画布等） */
.page-bleed {
  max-width: none;
}

@media (max-width: 720px) {
  .app-main {
    padding: 14px 12px 64px;
  }
}
</style>
