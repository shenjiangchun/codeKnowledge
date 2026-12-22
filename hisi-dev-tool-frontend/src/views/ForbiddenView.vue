<template>
  <div class="forbidden-page">
    <el-result
      class="forbidden"
      icon="warning"
      title="无权访问"
      sub-title="这个页面仅管理员可用。你当前登录的是普通成员账号——需要调整权限请联系管理员。"
    >
      <template #extra>
        <el-button type="primary" data-testid="forbidden-home" @click="goHome">回到首页</el-button>
        <el-button v-if="from" data-testid="forbidden-back" @click="goBack">返回上一页</el-button>
      </template>
    </el-result>
    <p v-if="from" class="forbidden-path" data-testid="forbidden-path">
      被拦下的地址：<code>{{ from }}</code>
    </p>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'

/**
 * 403 兜底页（P8 修复 2026-12-22）：成员访问仅管理员的页面，以前是静默跳回首页 + 3 秒 toast，
 * 错过就不知道发生了什么（m1/m2 体验轮）。现在落到这里，说清楚原因和原地址。
 */
const route = useRoute()
const router = useRouter()

const from = computed(() => (typeof route.query.from === 'string' ? route.query.from : ''))

function goHome() {
  router.push('/')
}

function goBack() {
  if (window.history.length > 1) {
    router.back()
  } else {
    router.push('/')
  }
}
</script>

<style scoped>
.forbidden-page {
  min-height: 60vh;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 24px 16px;
}

.forbidden-path {
  margin: 8px 0 0;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
  text-align: center;
  overflow-wrap: anywhere;
}

.forbidden-path code {
  font-family: var(--font-mono);
}

@media (max-width: 720px) {
  .forbidden :deep(.el-result__title) {
    font-size: var(--fs-20);
  }
}
</style>
