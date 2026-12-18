<template>
  <div class="not-found-page">
    <el-result
      class="not-found"
      icon="warning"
      title="页面不存在"
      sub-title="你打开的地址不存在，可能已经被移动或删除。请检查地址是否输入正确。"
    >
      <template #extra>
        <el-button type="primary" data-testid="not-found-home" @click="goHome">回到首页</el-button>
      </template>
    </el-result>
    <p class="not-found-tip">
      想找某个页面：按 <kbd>Ctrl K</kbd> 打开搜索，输入页面名就能跳过去。
    </p>
    <p class="not-found-path" data-testid="not-found-path">
      当前地址：<code>{{ route.fullPath }}</code>
    </p>
  </div>
</template>

<script setup lang="ts">
import { useRoute, useRouter } from 'vue-router'

/**
 * 404 兜底页：路由表里没登记的地址都落到这里（router/index.ts 最后一条）。
 * 以前不存在的地址是一片空白，用户不知道是自己输错了还是页面坏了。
 */
const route = useRoute()
const router = useRouter()

function goHome() {
  router.push('/')
}
</script>

<style scoped>
.not-found-page {
  min-height: 60vh;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 24px 16px;
}

.not-found-tip,
.not-found-path {
  margin: 0;
  font-size: var(--fs-14);
  color: var(--color-text-secondary);
  text-align: center;
  overflow-wrap: anywhere;
}

.not-found-tip kbd {
  font-family: var(--font-mono);
  font-size: var(--fs-12);
  color: var(--color-text-muted);
  padding: 1px 5px;
  border: 1px solid var(--color-border-strong);
  border-radius: 4px;
  background: var(--color-surface);
}

.not-found-path {
  margin-top: 8px;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.not-found-path code {
  font-family: var(--font-mono);
}

@media (max-width: 720px) {
  .not-found :deep(.el-result__title) {
    font-size: var(--fs-20);
  }
}
</style>
