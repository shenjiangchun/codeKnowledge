<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useAppStore } from '@/stores/app'
import { projectApi } from '@/api/project'
import { listRemoteProjects } from '@/api/remote-project'
import { projectNameGroupApi, type ProjectNameGroup } from '@/api/projectNameGroup'
import type { RemoteProject } from '@/types/remote-project'

/**
 * 项目切换抽屉（V3「在看」）：与知识图谱页同源的项目清单 + 项目名称分组。
 * - 项目 = 本地 git 仓库（/api/projects/scan-git-repos）+ 已克隆远端项目，按 name 去重
 * - 分组 = /api/project-name-group（分组聚合项目，勾选分组即全选成员）
 * 勾选写入已选项目（localStorage hisi-selected-projects，路由守卫与各页共用）。
 */
const props = defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>()

interface Proj { name: string; path: string }

const appStore = useAppStore()
const projects = ref<Proj[]>([])
const groups = ref<ProjectNameGroup[]>([])
const loading = ref(false)
const failed = ref(false)
const expanded = ref<Set<string>>(new Set())

const selectedSet = computed(() => new Set(appStore.selectedProjects.map(p => p.path.replace(/\\/g, '/'))))

function isSelected(path: string): boolean {
  return selectedSet.value.has(path.replace(/\\/g, '/'))
}

/** 分组成员中已在选的数量 / 总数 */
function groupSel(group: ProjectNameGroup): { n: number; total: number } {
  let n = 0
  let total = 0
  for (const name of group.projectNames) {
    const proj = projects.value.find(p => p.name === name)
    if (!proj) continue
    total++
    if (isSelected(proj.path)) n++
  }
  return { n, total }
}

/** 全选=成员全部已选；半选=部分已选 */
function groupState(group: ProjectNameGroup): 'all' | 'part' | 'none' {
  const { n, total } = groupSel(group)
  if (total === 0) return 'none'
  if (n === total) return 'all'
  if (n > 0) return 'part'
  return 'none'
}

function toggleProject(proj: Proj) {
  const path = proj.path.replace(/\\/g, '/')
  if (isSelected(path)) {
    appStore.selectProjects(appStore.selectedProjects.filter(p => p.path.replace(/\\/g, '/') !== path))
  } else {
    appStore.selectProjects([...appStore.selectedProjects, { name: proj.name, path }])
  }
}

function toggleGroup(group: ProjectNameGroup) {
  const all = groupState(group) === 'all'
  const keep = appStore.selectedProjects.filter(p => !group.projectNames.includes(p.name))
  if (all) {
    // 全选态 → 整体移除该组所有成员
    appStore.selectProjects(keep)
  } else {
    // 半选/未选态 → 组内成员全部加入
    const add = group.projectNames
      .map(name => projects.value.find(p => p.name === name))
      .filter((p): p is Proj => Boolean(p))
      .filter(p => !isSelected(p.path))
      .map(p => ({ name: p.name, path: p.path.replace(/\\/g, '/') }))
    appStore.selectProjects([...keep, ...add])
  }
}

const ungrouped = computed(() => {
  const grouped = new Set(groups.value.flatMap(g => g.projectNames))
  return projects.value.filter(p => !grouped.has(p.name))
})

watch(
  () => props.modelValue,
  async (open) => {
    if (!open) return
    loading.value = true
    failed.value = false
    try {
      const [scanned, remote] = await Promise.all([
        projectApi.scanGitRepos(),
        listRemoteProjects().catch(() => [] as RemoteProject[]),
      ])
      const nameMap = new Map<string, Proj>()
      for (const repo of (Array.isArray(scanned) ? scanned : [])) {
        nameMap.set(repo.name, { name: repo.name, path: repo.path })
      }
      for (const rp of remote) {
        if (rp.cloneStatus === 'CLONED' && rp.localPath && !nameMap.has(rp.name)) {
          nameMap.set(rp.name, { name: rp.name, path: rp.localPath })
        }
      }
      projects.value = [...nameMap.values()].sort((a, b) => a.name.localeCompare(b.name))
      groups.value = await projectNameGroupApi.getGroups().catch(() => [] as ProjectNameGroup[])
      expanded.value = new Set(groups.value.map(g => g.groupName))
    } catch {
      failed.value = true
      projects.value = []
      groups.value = []
    } finally {
      loading.value = false
    }
  },
)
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
        勾选要分析的项目。分组聚合项目可整组勾选，也可展开勾选单个成员；已选项目是知识图谱、架构诊断等页面的数据范围。
      </p>
      <template v-if="!loading && !failed">
        <!-- 分组聚合项目 -->
        <section v-for="group in groups" :key="group.groupName" class="proj-group">
          <label class="proj-group-head">
            <input
              type="checkbox"
              :checked="groupState(group) === 'all'"
              :indeterminate="groupState(group) === 'part'"
              @change="toggleGroup(group)"
            />
            <span class="proj-gname">{{ group.groupName }}</span>
            <span class="muted">{{ groupSel(group).n }}/{{ groupSel(group).total }}</span>
            <button
              type="button"
              class="proj-expand"
              :aria-expanded="expanded.has(group.groupName)"
              @click.prevent="expanded.has(group.groupName) ? expanded.delete(group.groupName) : expanded.add(group.groupName)"
            >
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" :class="{ rot: expanded.has(group.groupName) }">
                <path d="m7 10 5 5 5-5" />
              </svg>
            </button>
          </label>
          <div v-show="expanded.has(group.groupName)" class="proj-group-members">
            <label
              v-for="proj in group.projectNames.map(n => projects.find(p => p.name === n)).filter((p): p is Proj => Boolean(p))"
              :key="proj.name"
              class="proj-item"
              :class="{ on: isSelected(proj.path) }"
            >
              <input type="checkbox" :checked="isSelected(proj.path)" @change="toggleProject(proj)" />
              <span class="proj-name">{{ proj.name }}</span>
            </label>
          </div>
        </section>

        <!-- 未分组项目 -->
        <label v-for="proj in ungrouped" :key="proj.path" class="proj-item" :class="{ on: isSelected(proj.path) }">
          <input type="checkbox" :checked="isSelected(proj.path)" @change="toggleProject(proj)" />
          <span class="proj-name">{{ proj.name }}</span>
          <span class="proj-path muted mono">{{ proj.path }}</span>
        </label>

        <div v-if="projects.length === 0" class="proj-empty">没有可用项目，请先在「项目管理」接入或克隆项目</div>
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

/* ── 分组 ── */
.proj-group {
  margin-bottom: 8px;
}

.proj-group-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-sm);
  background: var(--color-surface-2);
  cursor: pointer;
  user-select: none;
}

.proj-group-head input {
  margin: 0;
  accent-color: var(--color-ink);
}

.proj-gname {
  flex: 1;
  min-width: 0;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.proj-expand {
  display: grid;
  place-items: center;
  width: 22px;
  height: 22px;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: var(--color-icon);
  cursor: pointer;
}

.proj-expand svg {
  width: 12px;
  height: 12px;
  transition: transform var(--dur);
}

.proj-expand svg.rot {
  transform: rotate(180deg);
}

.proj-group-members {
  padding: 4px 0 0 12px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.proj-group-members .proj-item {
  margin-bottom: 0;
}

/* ── 项目行 ── */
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
  font-size: var(--fs-12);
}

.mono {
  font-family: var(--font-mono);
}
</style>
