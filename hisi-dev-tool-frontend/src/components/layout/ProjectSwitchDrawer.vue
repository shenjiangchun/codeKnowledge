<script setup lang="ts">
import { ref, watch } from 'vue'
import { useAppStore } from '@/stores/app'
import { projectApi } from '@/api/project'

/**
 * 项目切换抽屉（V3「在看」）：列出可用项目路径（/api/projects/list），
 * 勾选后写入已选项目（localStorage hisi-selected-projects，路由守卫与各页共用）。
 */
const props = defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>()

const appStore = useAppStore()
const paths = ref<string[]>([])
const loading = ref(false)
const failed = ref(false)

const selectedSet = () => new Set(appStore.selectedProjects.map(p => p.path.replace(/\\/g, '/')))

function basename(path: string): string {
  const parts = path.replace(/\\/g, '/').split('/').filter(Boolean)
  return parts[parts.length - 1] || path
}

watch(
  () => props.modelValue,
  async (open) => {
    if (!open) return
    loading.value = true
    failed.value = false
    try {
      const list = (await projectApi.getProjects()) as unknown
      paths.value = Array.isArray(list) ? (list as string[]).map(p => p.replace(/\\/g, '/')) : []
    } catch {
      failed.value = true
      paths.value = []
    } finally {
      loading.value = false
    }
  },
)

function toggle(path: string) {
  const set = selectedSet()
  if (set.has(path)) {
    appStore.selectProjects(appStore.selectedProjects.filter(p => p.path.replace(/\\/g, '/') !== path))
  } else {
    appStore.selectProjects([...appStore.selectedProjects, { name: basename(path), path }])
  }
}

function isSelected(path: string): boolean {
  return selectedSet().has(path)
}
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    title="在看项目"
    :size="440"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <div v-loading="loading" class="proj-body">
      <p class="proj-hint muted">
        勾选要分析的项目。已选项目是知识图谱、架构诊断等页面的数据范围，也是顶栏「在看」的来源。
      </p>
      <template v-if="!loading && !failed">
        <label v-for="path in paths" :key="path" class="proj-item" :class="{ on: isSelected(path) }">
          <input type="checkbox" :checked="isSelected(path)" @change="toggle(path)" />
          <span class="proj-name">{{ basename(path) }}</span>
          <span class="proj-path muted mono">{{ path }}</span>
        </label>
        <div v-if="paths.length === 0" class="proj-empty">没有可用项目，请先在「项目管理」接入或克隆项目</div>
      </template>
      <div v-else-if="failed" class="proj-empty">加载失败，请稍后重试</div>
    </div>
  </el-drawer>
</template>

<style scoped>
.proj-body {
  min-height: 120px;
}

.proj-hint {
  font-size: var(--fs-12);
  line-height: 1.6;
  margin-bottom: 12px;
}

.proj-item {
  display: grid;
  grid-template-columns: 18px minmax(0, 1fr);
  gap: 2px 10px;
  align-items: center;
  padding: 10px 12px;
  border: 1px solid var(--color-border-strong);
  border-radius: var(--radius-sm);
  margin-bottom: 8px;
  cursor: pointer;
  background: var(--color-surface);
}

.proj-item:hover {
  background: var(--color-surface-2);
}

.proj-item.on {
  border-color: var(--color-text-primary);
  box-shadow: inset 0 0 0 1px var(--color-text-primary);
}

.proj-item input {
  margin-top: 3px;
  accent-color: var(--color-ink);
}

.proj-name {
  font-weight: 500;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.proj-path {
  grid-column: 2;
  font-size: var(--fs-12);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.proj-empty {
  padding: 40px 0;
  text-align: center;
  color: var(--color-text-muted);
  font-size: var(--fs-12);
}

.muted {
  color: var(--color-text-muted);
}

.mono {
  font-family: var(--font-mono);
}
</style>
