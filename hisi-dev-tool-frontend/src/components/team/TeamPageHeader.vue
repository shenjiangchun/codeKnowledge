<script setup lang="ts">
/**
 * 团队页统一页头：标题 + 一句话说明（这个页面是干什么的）+ 右侧操作区。
 * 具名插槽 context 放团队项目下拉，默认插槽放本页按钮。
 */
defineProps<{ title: string; description?: string }>()
</script>

<template>
  <div class="page-header tph">
    <div class="tph-main">
      <h2>{{ title }}</h2>
      <p class="tph-desc">{{ description }}</p>
    </div>
    <div class="header-actions tph-actions">
      <slot name="context" />
      <slot />
    </div>
  </div>
</template>

<style scoped>
.tph {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 16px;
}

.tph-main {
  min-width: 0;
}

.tph h2 {
  margin: 0;
  font-size: 20px;
  line-height: 28px;
}

.tph-desc {
  margin: 4px 0 0;
  font-size: var(--fs-14);
  line-height: 1.5;
  color: var(--color-text-muted);
}

.tph-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  justify-content: flex-end;
  flex-shrink: 0;
}

@media (max-width: 720px) {
  .tph {
    flex-direction: column;
  }

  .tph-actions {
    justify-content: flex-start;
    width: 100%;
  }
}
</style>
