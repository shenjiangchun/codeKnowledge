<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import AppHeader from './AppHeader.vue'
import AppSidebar from './AppSidebar.vue'
import { useAuthStore } from '@/stores/auth'

const authStore = useAuthStore()
onMounted(() => authStore.init())

const route = useRoute()
// 图谱类整宽页面由路由 meta.fullBleed 逃生，不走 1320px 内容上限
const fullBleed = computed(() => Boolean(route.meta.fullBleed))

// v7.0 M5.1：移动端侧栏抽屉（≤720px 覆盖式展开，路由切换自动收起）
const mobileOpen = ref(false)
watch(() => route.fullPath, () => {
  mobileOpen.value = false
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
