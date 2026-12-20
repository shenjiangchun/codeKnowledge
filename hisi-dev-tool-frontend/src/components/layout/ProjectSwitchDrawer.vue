<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Loading, Refresh } from '@element-plus/icons-vue'
import { useAppStore } from '@/stores/app'
import { formatEpoch } from '@/utils/formatEpoch'
import type { ProjectNameGroup } from '@/api/projectNameGroup'
import { projectScanCache as scan, type Proj } from './projectScanCache'
import { noProjectMatchText, pickableList } from './projectPicker'

/**
 * 项目切换抽屉（V3「在看」）：与知识图谱页同源的项目清单 + 项目名称分组。
 * - 项目 = 本地 git 仓库（/api/projects/scan-git-repos）+ 已克隆远端项目，按 name 去重
 * - 分组 = /api/project-name-group（分组聚合项目，勾选分组即全选成员）
 * 勾选写入已选项目（localStorage hisi-selected-projects，路由守卫与各页共用）。
 *
 * 扫描结果带缓存（见 ./projectScanCache.ts）：打开抽屉立刻显示上一次的清单；
 * 清单超过 5 分钟才在后台重扫，重扫期间清单照常可点；「重新扫描」随时可以强制重扫。
 */
const props = defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>()

const appStore = useAppStore()
const { projects, scannedAt, initialLoading, refreshing, initialFailed, refreshFailed, invalidated } = scan

const groups = computed(() => scan.snapshot.value?.groups ?? [])
const expanded = ref<Set<string>>(new Set())

/** 上次扫描完成的时间：让使用者知道眼前这份清单是什么时候扫出来的 */
const scannedAtText = computed(() => (scannedAt.value === null
  ? ''
  : formatEpoch(scannedAt.value, { localeOptions: { hour: '2-digit', minute: '2-digit' } })))

// 打开抽屉：清单直接读缓存，不用等；要不要重扫由缓存按新旧判断
watch(() => props.modelValue, (open) => {
  if (open) scan.open()
}, { immediate: true })

// 抽屉正开着的时候配置被改了（缓存作废）：不用等下次打开，直接在后台重扫
watch(invalidated, (stale) => {
  if (stale && props.modelValue) scan.rescan()
})

/** 见过的分组：新出现的分组默认展开；之后用户手动收起 / 展开的状态不被后台刷新打断 */
const knownGroups = new Set<string>()
watch(groups, (list) => {
  const next = new Set(expanded.value)
  for (const g of list) {
    if (!knownGroups.has(g.groupName)) {
      knownGroups.add(g.groupName)
      next.add(g.groupName)
    }
  }
  expanded.value = next
}, { immediate: true })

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

// ── 找项目（最终轮 #20）：候选几十行，没有搜索只能一行行翻；已选的散在中间，看不出当前分析范围是哪几个 ──
/** 搜索关键字：按项目名 / 路径筛，空格分开的几个词都要命中 */
const query = ref('')
const searching = computed(() => query.value.trim().length > 0)

/** 分组里能看到的成员：按关键字筛、已选的排前面 */
function visibleMembers(group: ProjectNameGroup): Proj[] {
  const members = group.projectNames
    .map(n => projects.value.find(p => p.name === n))
    .filter((p): p is Proj => Boolean(p))
  return pickableList(members, query.value, p => isSelected(p))
}

/** 搜索时没有命中成员的分组整组不显示 */
function groupVisible(group: ProjectNameGroup): boolean {
  return !searching.value || visibleMembers(group).length > 0
}

const visibleUngrouped = computed(() => pickableList(ungrouped.value, query.value, p => isSelected(p)))
/** 关键字一个项目都没命中 */
const nothingMatches = computed(() => searching.value
  && visibleUngrouped.value.length === 0
  && !groups.value.some(group => visibleMembers(group).length > 0))
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    title="在看项目"
    size="min(440px, 100vw - 32px)"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <div class="proj-body">
      <div class="proj-toolbar">
        <!-- 只是一行小字，不是整块遮罩：重扫期间下面的清单照常可以勾选 -->
        <span class="proj-status muted" data-testid="project-scan-status">
          <template v-if="initialLoading">正在扫描代码仓库，第一次约需十几秒…</template>
          <template v-else-if="refreshing"><el-icon class="is-loading"><Loading /></el-icon>正在刷新…</template>
          <template v-else-if="scannedAtText">上次扫描 {{ scannedAtText }}</template>
        </span>
        <el-button
          class="proj-rescan"
          size="small"
          text
          type="primary"
          data-testid="project-rescan"
          :disabled="initialLoading || refreshing"
          @click="scan.rescan()"
        >
          <el-icon><Refresh /></el-icon>
          重新扫描
        </el-button>
      </div>

      <p class="proj-hint muted">
        点每行前面的<b>勾选框</b>选择要分析的项目（勾选分组=整组全选，展开分组可勾单个成员）；已选项目是知识图谱、架构诊断等页面的数据范围。
        <template v-if="appStore.selectedProjects.length">当前已选 <b data-testid="project-selected-count">{{ appStore.selectedProjects.length }}</b> 个，排在每一段的最前面。</template>
      </p>

      <!-- 搜索（最终轮 #20）：按项目名或路径筛，已选的仍排在前面 -->
      <el-input
        v-model="query"
        class="proj-search"
        size="small"
        clearable
        placeholder="搜索项目名或路径（空格分开的几个词都要命中）"
        data-testid="project-search"
      />

      <p v-if="refreshFailed" class="proj-warn" data-testid="project-refresh-failed">
        这次重新扫描没有成功，下面显示的还是上次扫描的结果。可以稍后点「重新扫描」再试一次。
      </p>

      <template v-if="!initialLoading && !initialFailed">
        <!-- 分组聚合项目（搜索时没有命中成员的分组整组不显示） -->
        <section v-for="group in groups" v-show="groupVisible(group)" :key="group.groupName" class="proj-group">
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
          <!-- 搜索时分组一律展开，命中的成员才看得见 -->
          <div v-show="expanded.has(group.groupName) || searching" class="proj-group-members">
            <label
              v-for="proj in visibleMembers(group)"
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
        <label v-for="proj in visibleUngrouped" :key="proj.path" class="proj-item" :class="{ on: isSelected(proj.path) }">
          <input type="checkbox" :checked="isSelected(proj.path)" @change="toggleProject(proj)" />
          <span class="proj-name">{{ proj.name }}</span>
          <span class="proj-path muted mono">{{ proj.path }}</span>
        </label>

        <div v-if="projects.length === 0" class="proj-empty">没有可用项目，请先在「分析项目」接入或克隆项目</div>
        <div v-else-if="nothingMatches" class="proj-empty" data-testid="project-search-empty">{{ noProjectMatchText(query) }}</div>
      </template>
      <div v-else-if="initialFailed" class="proj-empty" data-testid="project-scan-failed">
        扫描代码仓库没有成功，请稍后点「重新扫描」再试一次
      </div>
    </div>
  </el-drawer>
</template>

<style scoped>
.proj-body {
  min-height: 120px;
}

.proj-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-height: 28px;
  margin-bottom: 4px;
}

.proj-status {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
}

.proj-rescan {
  flex: none;
}

/* 搜索框（最终轮 #20）：候选几十行时按名字 / 路径筛 */
.proj-search {
  margin-bottom: 10px;
}

.proj-warn {
  margin: 0 0 10px;
  padding: 6px 10px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--color-warn);
  color: var(--color-warn);
  font-size: var(--fs-12);
  line-height: 1.6;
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

.proj-group-members /* P4 轮：勾选框视觉强化——native checkbox 太小，体验者以为「没有复选框」 */
.proj-item input[type='checkbox'],
.proj-group-head input[type='checkbox'] {
  width: 16px;
  height: 16px;
  accent-color: var(--color-text-primary, #303133);
  cursor: pointer;
}

.proj-item {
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
