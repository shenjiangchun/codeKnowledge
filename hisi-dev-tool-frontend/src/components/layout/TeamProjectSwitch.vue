<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowDown, Check, FolderOpened, Plus, Search } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'
import { useTeamStore } from '@/stores/team'
import TeamProjectCreateDialog from '@/components/team/TeamProjectCreateDialog.vue'

/**
 * 侧栏顶部的「团队项目」切换器（v7.0 体验补全）。
 * 全站唯一的当前团队项目：所有团队页共用，选一次处处生效——
 * 取代过去每个页面各带一个默认不选的下拉（用户因此误以为「没有权限」）。
 */
const router = useRouter()
const authStore = useAuthStore()
const teamStore = useTeamStore()

const open = ref(false)
const q = ref('')
const createRef = ref<InstanceType<typeof TeamProjectCreateDialog> | null>(null)

const current = computed(() => teamStore.current)
const hasProjects = computed(() => teamStore.hasProjects)
const isMemberOfCurrent = computed(() => teamStore.membership?.status === 'APPROVED')

// 切换器常驻侧栏：由它负责在登录后拉一次团队项目清单（各页面共用同一份）
watch(() => authStore.isLoggedIn, (loggedIn) => {
  if (loggedIn) teamStore.load()
}, { immediate: true })

const filtered = computed(() => {
  const needle = q.value.trim().toLowerCase()
  if (!needle) return teamStore.projects
  return teamStore.projects.filter(p => p.name.toLowerCase().includes(needle) || p.id.toLowerCase().startsWith(needle))
})

function pick(id: string) {
  if (id !== teamStore.currentId) {
    teamStore.setCurrent(id)
    ElMessage.success({ message: `已切换到团队项目「${teamStore.projects.find(p => p.id === id)?.name ?? id}」`, duration: 1500 })
  }
  open.value = false
}

function openCreate() {
  open.value = false
  createRef.value?.open()
}

/** 新建成功：刷新清单、切到新项目，并直接带到团队项目页去加成员 */
async function onCreated(project: { id: string; name: string }) {
  await teamStore.refresh()
  teamStore.setCurrent(project.id)
  ElMessage.success(`团队项目「${project.name}」已创建。下一步：把成员加进来`)
  router.push('/admin/projects')
}

function goManage() {
  open.value = false
  router.push('/admin/projects')
}
</script>

<template>
  <el-popover
    v-model:visible="open"
    placement="bottom-start"
    :width="300"
    trigger="click"
    :show-arrow="false"
    :offset="6"
    popper-class="tps-popper"
  >
    <template #reference>
      <button type="button" class="tps-btn" data-testid="team-project-switch" title="切换团队项目">
        <el-icon class="tps-ico"><FolderOpened /></el-icon>
        <span class="tps-text">
          <span class="tps-label">团队项目</span>
          <span class="tps-name" :class="{ placeholder: !current }">
            {{ current?.name ?? (hasProjects ? '选择一个项目' : '尚未加入项目') }}
          </span>
        </span>
        <el-icon class="tps-chev" :class="{ up: open }"><ArrowDown /></el-icon>
      </button>
    </template>

    <div class="tps-panel">
      <el-input v-model="q" size="small" placeholder="搜索项目" clearable :prefix-icon="Search" />
      <div class="tps-list">
        <button
          v-for="p in filtered"
          :key="p.id"
          type="button"
          class="tps-item"
          :class="{ active: p.id === teamStore.currentId }"
          data-testid="tps-item"
          @click="pick(p.id)"
        >
          <span class="tps-item-name" :title="p.name">{{ p.name }}</span>
          <el-tag size="small" effect="plain" :type="p.visibility === 'TEAM' ? 'success' : 'info'">
            {{ p.visibility === 'TEAM' ? '全员可见' : '仅成员' }}
          </el-tag>
          <el-icon v-if="p.id === teamStore.currentId" class="tps-check"><Check /></el-icon>
        </button>
        <p v-if="!filtered.length" class="tps-empty">
          {{ q ? '没有匹配的项目' : '还没有团队项目——团队项目用来管人、issue 和协作。' }}
        </p>
      </div>
      <p v-if="current && !isMemberOfCurrent" class="tps-note">
        你还不是「{{ current.name }}」的成员：到「团队项目」页申请加入后才能建单和编辑。
      </p>
      <div class="tps-foot">
        <el-button v-if="authStore.isAdmin" text type="primary" size="small" :icon="Plus" @click="openCreate">
          新建团队项目
        </el-button>
        <el-button text size="small" @click="goManage">管理项目与成员</el-button>
      </div>
      <p class="tps-hint">团队项目管人、issue 与协作；顶栏的「分析项目」指代码仓库，是另一回事。</p>
    </div>
  </el-popover>

  <TeamProjectCreateDialog ref="createRef" @created="onCreated" />
</template>

<style scoped>
.tps-btn {
  display: flex;
  align-items: center;
  gap: 8px;
  width: calc(100% - 16px);
  margin: 10px 8px 4px;
  padding: 7px 8px 7px 10px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-sm);
  background: var(--color-surface);
  color: var(--color-text-primary);
  font: inherit;
  text-align: left;
  cursor: pointer;
  min-width: 0;
  transition: border-color var(--dur), background-color var(--dur);
}

.tps-btn:hover,
.tps-btn:focus-visible {
  border-color: var(--color-border-strong);
  outline: none;
}

.tps-ico {
  flex: none;
  color: var(--color-icon);
  font-size: 16px;
}

.tps-text {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  line-height: 1.25;
}

.tps-label {
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.tps-name {
  font-size: var(--fs-14);
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tps-name.placeholder {
  font-weight: 500;
  color: var(--color-text-muted);
}

.tps-chev {
  flex: none;
  color: var(--color-icon);
  transition: transform var(--dur);
}

.tps-chev.up {
  transform: rotate(180deg);
}

.tps-panel {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.tps-list {
  max-height: 280px;
  overflow-y: auto;
  scrollbar-width: thin;
}

.tps-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 8px 10px;
  border: 0;
  border-radius: var(--radius-sm);
  background: transparent;
  font: inherit;
  font-size: var(--fs-14);
  color: var(--color-text-primary);
  text-align: left;
  cursor: pointer;
}

.tps-item:hover,
.tps-item:focus-visible {
  background: var(--color-surface-2);
  outline: none;
}

.tps-item.active {
  background: var(--color-accent-light);
  color: var(--color-accent-hover);
}

.tps-item-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tps-check {
  flex: none;
  color: var(--color-accent);
}

.tps-empty,
.tps-note,
.tps-hint {
  margin: 0;
  font-size: var(--fs-12);
  line-height: 1.5;
  color: var(--color-text-muted);
}

.tps-empty {
  padding: 12px 4px;
}

.tps-note {
  padding: 6px 8px;
  border-radius: var(--radius-sm);
  background: var(--color-warn-soft);
  color: var(--color-warn);
}

.tps-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 6px;
  border-top: 1px solid var(--color-border);
}

.tps-foot .el-button + .el-button {
  margin-left: 0;
}
</style>
