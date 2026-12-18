<template>
  <div class="squads">
    <TeamPageHeader title="小队" description="把项目成员编成小队，按小队认领和过滤 issue。">
      <template #context>
        <TeamProjectSelect />
      </template>
      <el-button
        v-if="canManage"
        size="small"
        type="primary"
        data-testid="squad-create"
        @click="openCreate"
      >新建小队</el-button>
    </TeamPageHeader>

    <div v-if="!ready" v-loading="true" class="loading-block" />

    <NoTeamProject v-else-if="!projectId" />

    <template v-else>
      <el-alert
        v-if="!canManage"
        type="info"
        :closable="false"
        show-icon
        class="mb"
        :title="`只有「${project?.name}」的项目负责人和管理员能建小队、加成员、归属 issue；你可以查看。`"
      />

      <div v-if="rows.length" class="squad-list">
        <div v-for="s in rows" :key="String(s.id)" class="squad-card" :data-squad="s.name">
          <div class="squad-head">
            <b class="squad-name">{{ s.name }}</b>
            <span class="muted">
              成员 {{ memberListOf(s).length }} 人<template v-if="s.leadName"> · 负责人 <span :title="'@' + s.leadName">{{ s.leadDisplayName || s.leadName }}</span></template>
            </span>
            <span class="spring" />
            <template v-if="canManage">
              <el-button size="small" data-testid="squad-add-member" @click="openAddMember(s)">加成员</el-button>
              <el-button size="small" data-testid="squad-assign-issue" @click="openAssignIssue(s)">归属 issue</el-button>
              <el-button size="small" type="danger" plain @click="dissolve(s)">解散</el-button>
            </template>
          </div>

          <div v-if="memberListOf(s).length" class="squad-members">
            <el-tag
              v-for="m in memberListOf(s)"
              :key="m.id"
              size="large"
              :closable="canManage"
              effect="plain"
              class="member-chip"
              :title="'@' + m.username"
              :disable-transitions="true"
              @close="removeMember(s, m)"
            >
              <span class="member-chip-inner">
                <UserAvatar :name="m.displayName || m.username" :size="18" />
                {{ m.displayName || m.username }}
              </span>
            </el-tag>
          </div>
          <p v-else class="muted squad-empty">{{ canManage ? '还没有成员——点「加成员」，按姓名搜索后选择即可。' : '还没有成员' }}</p>

          <div class="squad-foot">
            <el-link type="primary" :underline="false" @click="openIssues(s)">小队名下的 issue</el-link>
          </div>
        </div>
      </div>

      <el-empty v-else :image-size="90" description="还没有小队">
        <el-button v-if="canManage" type="primary" data-testid="squad-create-empty" @click="openCreate">新建第一个小队</el-button>
      </el-empty>
    </template>

    <el-dialog v-model="createVisible" title="新建小队" width="min(420px, 100vw - 32px)">
      <el-form label-position="top" @submit.prevent="create">
        <el-form-item label="小队名称">
          <el-input v-model="form.name" placeholder="如：后端组、网关小组" autofocus @keyup.enter="create" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="create">创建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="memberVisible" :title="`加成员 — ${activeSquad?.name ?? ''}`" width="min(480px, 100vw - 32px)">
      <el-form label-position="top">
        <el-form-item label="选择成员">
          <UserPicker
            v-model="memberForm.userIds"
            multiple
            :prefer-ids="projectMemberIds"
            :known-people="projectMembers"
            prefer-label="项目成员"
            :exclude-ids="activeSquad ? memberListOf(activeSquad).map(m => m.id) : []"
            exclude-label="已在小队"
            placeholder="输入姓名搜索，可多选"
          />
        </el-form-item>
      </el-form>
      <p class="muted">列表里带「项目成员」的是当前项目里的人；不是项目成员的同事也能加，但他要先加入项目才能处理 issue。</p>
      <template #footer>
        <el-button @click="memberVisible = false">取消</el-button>
        <el-button type="primary" :loading="adding" :disabled="!memberForm.userIds.length" @click="addMember">添加</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="issueVisible" :title="`归属 issue 到小队 — ${activeSquad?.name ?? ''}`" width="min(520px, 100vw - 32px)">
      <el-form label-position="top">
        <el-form-item label="选择 issue">
          <IssuePicker v-model="issueForm.issueId" :project-id="projectId" />
        </el-form-item>
      </el-form>
      <p class="muted">输入 #序号 或标题关键字搜索；归属后这个 issue 就算在小队名下。</p>
      <template #footer>
        <el-button @click="issueVisible = false">取消</el-button>
        <el-button type="primary" :loading="assigning" :disabled="!issueForm.issueId" @click="assignIssue">归属</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="issuesVisible" :title="`小队名下的 issue — ${activeSquad?.name ?? ''}`" size="min(480px, 100vw - 32px)">
      <div v-for="i in squadIssues" :key="String(i.id)" class="sub-row">
        <span class="muted">#{{ i.identifier }}</span>
        <span class="grow">{{ i.title }}</span>
        <el-tag size="small" :type="STATUS_TAG[i.status] ?? 'info'">{{ STATUS_LABEL[i.status] ?? i.status }}</el-tag>
      </div>
      <el-empty v-if="!squadIssues.length" :image-size="80" description="这个小队还没有 issue" />
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamApi, type TeamMember } from '@/api/team'
import type { TeamIssue } from '@/api/issue'
import { teamOpsApi, type SquadRow } from '@/api/team-ops'
import { useTeamProject } from '@/composables/useTeamProject'
import { useCreateHandoff } from '@/composables/useShell'
import { usePeopleNames } from '@/views/team/usePeopleNames'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'
import TeamProjectSelect from '@/components/team/TeamProjectSelect.vue'
import NoTeamProject from '@/components/team/NoTeamProject.vue'
import UserPicker from '@/components/team/UserPicker.vue'
import IssuePicker from '@/components/team/IssuePicker.vue'
import UserAvatar from '@/components/team/UserAvatar.vue'

/**
 * 小队（v7.0 体验补全）：
 * - 团队项目来自全站共享的 stores/team；建小队不再卡在「忘了先选项目」
 * - 加成员 / 归属 issue 用选择器（姓名、#序号 模糊搜索），不再手输 id
 * - 负责人和成员显示姓名（接口带 displayName），悬停看用户名；非项目负责人/管理员只读，并写明原因
 */
const STATUS_LABEL: Record<string, string> = {
  backlog: '待规划', todo: '待办', in_progress: '进行中', in_review: '评审中', done: '已完成',
}
const STATUS_TAG: Record<string, 'success' | 'warning' | 'danger' | 'info' | 'primary'> = {
  done: 'success', in_progress: 'primary', in_review: 'warning', backlog: 'info', todo: 'danger',
}

const { store: teamStore, projectId, project, ready } = useTeamProject(load)
const names = usePeopleNames()
/** 建小队/加成员/归属 issue：管理员或项目负责人（与后端同口径） */
const canManage = computed(() => teamStore.canManage)

const rows = ref<SquadRow[]>([])
const members = ref<TeamMember[]>([])

const createVisible = ref(false)
const creating = ref(false)
const form = reactive({ name: '' })

const memberVisible = ref(false)
const memberForm = reactive({ userIds: [] as string[] })
const adding = ref(false)

const issueVisible = ref(false)
const issueForm = reactive({ issueId: null as string | null })
const assigning = ref(false)

const issuesVisible = ref(false)
const squadIssues = ref<TeamIssue[]>([])
const activeSquad = ref<SquadRow | null>(null)

useCreateHandoff('/team/squads', openCreate, {
  when: ready,
  allowed: () => canManage.value,
  denied: () => ElMessage.info('只有项目负责人/管理员可以建小队'),
})

/** 接口回填了成员就用它（带姓名）；旧数据没有时回落到 id 列表 */
function memberListOf(s: SquadRow): { id: string; username: string; displayName?: string }[] {
  return s.members ?? s.memberIds.map(id => ({ id: String(id), username: `用户${id}` }))
}

/** 项目成员（已批准）排在加成员下拉的最前面 */
const projectMembers = computed(() =>
  members.value.filter(m => m.status === 'APPROVED').map(m => ({ id: String(m.userId), username: m.username })))
const projectMemberIds = computed(() => projectMembers.value.map(m => m.id))

async function load() {
  if (!projectId.value) {
    rows.value = []
    return
  }
  const pid = projectId.value
  const [s, m] = await Promise.allSettled([
    teamOpsApi.listSquads(pid),
    teamApi.listMembers(pid).catch(() => [] as TeamMember[]),
  ])
  if (pid !== projectId.value) return
  rows.value = s.status === 'fulfilled' ? s.value : []
  members.value = m.status === 'fulfilled' ? m.value : []
  // 小队成员的姓名顺手记进全站共用的缓存；没带姓名的按用户名查一次
  const withNames = rows.value.flatMap(x => x.members ?? [])
  names.prime(withNames.map(x => ({ id: x.id, username: x.username, displayName: x.displayName ?? '' })))
  names.ensure(rows.value.map(x => x.leadName).filter((x): x is string => Boolean(x)))
}

function openCreate() {
  form.name = ''
  createVisible.value = true
}

async function create() {
  if (!form.name.trim()) {
    ElMessage.warning('请输入小队名称')
    return
  }
  creating.value = true
  try {
    await teamOpsApi.createSquad(projectId.value, { name: form.name.trim() })
    ElMessage.success('已创建')
    createVisible.value = false
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建失败（重名或权限不足）')
  } finally {
    creating.value = false
  }
}

function openAddMember(s: SquadRow) {
  activeSquad.value = s
  memberForm.userIds = []
  memberVisible.value = true
}

async function addMember() {
  if (!activeSquad.value || !memberForm.userIds.length) return
  adding.value = true
  try {
    const pid = projectId.value
    const sid = String(activeSquad.value.id)
    const results = await Promise.allSettled(
      memberForm.userIds.map(id => teamOpsApi.addSquadMember(pid, sid, id)))
    const failed = results.filter(r => r.status === 'rejected').length
    if (failed) {
      ElMessage.warning(`${memberForm.userIds.length - failed} 人已添加，${failed} 人失败`)
    } else {
      ElMessage.success(`已添加 ${memberForm.userIds.length} 人`)
    }
    memberVisible.value = false
    await load()
  } finally {
    adding.value = false
  }
}

async function removeMember(s: SquadRow, m: { id: string; username: string; displayName?: string }) {
  try {
    await teamOpsApi.removeSquadMember(projectId.value, String(s.id), m.id)
    ElMessage.success(`已把 ${m.displayName || m.username} 移出小队`)
    await load()
  } catch {
    ElMessage.error('移除失败')
  }
}

function openAssignIssue(s: SquadRow) {
  activeSquad.value = s
  issueForm.issueId = null
  issueVisible.value = true
}

async function assignIssue() {
  if (!activeSquad.value || !issueForm.issueId) return
  assigning.value = true
  try {
    await teamOpsApi.assignIssueToSquad(projectId.value, String(activeSquad.value.id), issueForm.issueId)
    ElMessage.success('已归属')
    issueVisible.value = false
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '归属失败')
  } finally {
    assigning.value = false
  }
}

async function openIssues(s: SquadRow) {
  activeSquad.value = s
  squadIssues.value = []
  issuesVisible.value = true
  try {
    squadIssues.value = await teamOpsApi.squadIssues(projectId.value, String(s.id))
  } catch {
    ElMessage.error('加载小队 issue 失败')
  }
}

async function dissolve(s: SquadRow) {
  try {
    await ElMessageBox.confirm(`解散「${s.name}」？issue 归属将回落。`, '解散小队', { type: 'warning' })
  } catch {
    return // 用户取消
  }
  // 接口失败要单独报：以前和「取消」混在一个 catch 里，解散失败时页面毫无反应
  try {
    await teamOpsApi.dissolveSquad(projectId.value, String(s.id))
    ElMessage.success(`已解散「${s.name}」`)
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '解散失败')
  }
}
</script>

<style scoped>
.loading-block {
  height: 160px;
}

.mb {
  margin-bottom: 12px;
}

.squad-list {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: 12px;
}

.squad-card {
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  padding: 12px 14px;
  background: var(--color-surface);
}

.squad-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 10px;
}

.squad-name {
  font-size: var(--fs-14);
}

.spring {
  flex: 1;
}

.squad-members {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.member-chip {
  height: auto;
  padding: 3px 6px 3px 4px;
}

.member-chip-inner {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.squad-empty {
  margin: 0;
}

.squad-foot {
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px solid var(--color-border);
}

.sub-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 0;
  border-bottom: 1px solid var(--color-border);
}

.grow {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.muted {
  color: var(--color-text-secondary, #8a8f98);
  font-size: 12px;
}
</style>
