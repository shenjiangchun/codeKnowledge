<template>
  <div class="team-projects">
    <TeamPageHeader title="团队项目"
      description="团队项目管人、issue 和协作。在这里登记项目、管理成员；成员可以申请加入，由项目负责人批准。">
      <el-button v-if="isAdmin" type="primary" @click="openCreate">新建项目</el-button>
      <el-button v-else data-testid="project-request-open" @click="openRequest">申请建项目</el-button>
    </TeamPageHeader>

    <el-alert type="info" :closable="false" show-icon class="mb"
      title="团队项目 ≠ 顶栏的「分析项目」：前者管人和协作，后者是要分析的代码仓库（代码图谱、架构诊断的数据范围）。">
      <div class="alert-line">
        <span>第一次用：① 新建团队项目 → ②「成员管理」把同事加进来（没账号的先去「成员账号」页建号、发邀请链接）→ ③ 点「进入」切到这个项目，开始建 issue。</span>
        <el-button v-if="isAdmin" text type="primary" size="small" @click="router.push('/admin/users')">去建账号 / 邀请成员</el-button>
      </div>
    </el-alert>

    <el-table :data="projects" v-loading="loading" border stripe empty-text="还没有团队项目">
      <el-table-column label="项目" min-width="260">
        <template #default="{ row }">
          <div class="proj-name">
            <b>{{ row.name }}</b>
            <el-tag :type="row.visibility === 'TEAM' ? 'success' : 'info'" size="small" effect="plain">
              {{ row.visibility === 'TEAM' ? '全员可见' : '仅成员' }}
            </el-tag>
          </div>
          <!-- 代码仓库 / 代码目录：智能体在这里干活（P28） -->
          <div class="proj-code" :title="codeLocationTitle(row)">
            <template v-if="discoverOnly.has(row.id)">
              <span class="muted">仅成员可见的项目：申请加入后能看到代码位置</span>
            </template>
            <template v-else-if="row.canonicalRoot || row.codehubUrl">
              <span>代码目录</span>
              <code>{{ row.canonicalRoot || '未登记' }}</code>
              <span v-if="row.gitBranchDefault" class="muted"> · 分支 {{ row.gitBranchDefault }}</span>
              <span v-if="row.codehubUrl" class="muted"> · {{ row.codehubUrl }}</span>
            </template>
            <span v-else class="muted">还没有登记代码目录：智能体读不了代码、交付不了代码改动</span>
          </div>
          <div class="proj-repo-actions">
            <el-button size="small" text type="primary" @click.stop="openRepositories(row)">
              {{ repoCounts[row.id] != null && repoCounts[row.id] > 0 ? `仓库 ${repoCounts[row.id]}` : '仓库' }}
            </el-button>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="我的身份" width="110">
        <template #default="{ row }">
          <el-tag :type="myRoleTag(row)" size="small">{{ myRoleLabel(row) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="创建者" width="130">
        <template #default="{ row }">
          <PersonName v-if="row.createdBy" :username="row.createdBy" />
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="360">
        <template #default="{ row }">
          <el-button v-if="canEnter(row)" size="small" type="primary" plain @click="enter(row)">进入</el-button>
          <el-button v-if="!discoverOnly.has(row.id)" size="small" @click="openMembers(row)">成员管理</el-button>
          <el-button v-if="canEdit(row)" size="small" @click="openEdit(row)">编辑</el-button>
          <el-button v-if="!isMemberOf(row) && !isAdmin" size="small" @click="handleApply(row)">申请加入</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty :image-size="90" :description="isAdmin ? '还没有团队项目——建第一个，再把同事加进来' : '这个平台还没有团队项目'">
          <el-button v-if="isAdmin" type="primary" @click="openCreate">新建项目</el-button>
          <el-button v-else type="primary" plain @click="openRequest">申请建一个</el-button>
        </el-empty>
      </template>
    </el-table>

    <!-- 建项目申请（P15）：管理员在这里审批；普通成员看自己提的申请和结果 -->
    <section ref="requestsRef" class="requests" data-testid="project-requests">
      <div class="card-head">
        <div class="card-title">
          <h2>建项目申请</h2>
          <p class="muted">
            <template v-if="isAdmin">成员提的建项目申请会通知到你。通过时可以照着申请新建一个项目，也可以关联一个已有的项目——申请人会成为那个项目的负责人。</template>
            <template v-else>建团队项目要管理员审批。想带一个新项目的话在这里申请，结果会在收件箱通知你。</template>
          </p>
        </div>
        <el-radio-group v-model="requestFilter" size="small">
          <el-radio-button value="all">全部</el-radio-button>
          <el-radio-button value="PENDING">待审批</el-radio-button>
          <el-radio-button value="APPROVED">已通过</el-radio-button>
          <el-radio-button value="REJECTED">未通过</el-radio-button>
        </el-radio-group>
        <el-button v-if="!isAdmin" size="small" type="primary" plain data-testid="project-request-open-2" @click="openRequest">申请建项目</el-button>
        <el-button size="small" text @click="loadRequests">刷新</el-button>
      </div>

      <el-table :data="filteredRequests" v-loading="requestsLoading" size="small" :empty-text="requestEmptyText">
        <el-table-column prop="name" label="项目名称" min-width="160" />
        <el-table-column v-if="isAdmin" label="申请人" width="130">
          <template #default="{ row }"><PersonName :username="row.requesterName" /></template>
        </el-table-column>
        <el-table-column label="理由" min-width="220" show-overflow-tooltip>
          <template #default="{ row }">{{ row.reason || '（没有填理由）' }}</template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="projectRequestTagType(row.status)" size="small">{{ projectRequestStatusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="提交时间" width="160">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="审批意见 / 结果" min-width="220">
          <template #default="{ row }">
            <template v-if="row.status === 'PENDING'"><span class="muted">等管理员处理</span></template>
            <template v-else>
              <span v-if="row.comment">{{ row.comment }}</span>
              <span v-if="row.status === 'APPROVED' && !row.comment" class="muted">已通过</span>
              <el-link v-if="row.projectId" type="primary" style="margin-left: 8px" @click="enterById(row.projectId)">打开项目</el-link>
            </template>
          </template>
        </el-table-column>
        <el-table-column v-if="isAdmin" label="操作" width="300">
          <template #default="{ row }">
            <template v-if="row.status === 'PENDING'">
              <el-button size="small" type="success" plain @click="openApprove(row, 'create')">通过并新建</el-button>
              <el-button size="small" type="success" plain @click="openApprove(row, 'existing')">关联已有项目</el-button>
              <el-button size="small" type="danger" plain @click="openReject(row)">驳回</el-button>
            </template>
            <span v-else class="muted">已处理</span>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- 新建 / 编辑团队项目：可以登记代码仓库、代码目录、默认分支（P28） -->
    <el-dialog v-model="formVisible" :title="editing ? `编辑团队项目 — ${editing.name}` : '新建团队项目'" width="min(520px, 100vw - 32px)" :close-on-click-modal="false">
      <el-form label-position="top" @submit.prevent="handleSubmit">
        <el-form-item label="项目名称">
          <el-input v-model="form.name" placeholder="项目名称" autofocus @keyup.enter="handleSubmit" />
        </el-form-item>
        <el-form-item label="谁能看到它">
          <el-radio-group v-model="form.visibility">
            <el-radio value="PRIVATE">仅成员（推荐）</el-radio>
            <el-radio value="TEAM">全体登录成员</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="代码仓库地址">
          <el-input v-model="form.codehubUrl" placeholder="如：https://codehub.xxx.com/group/repo.git（可以稍后再填）" />
        </el-form-item>
        <el-form-item label="代码目录（服务器上的本机路径）">
          <el-input v-model="form.canonicalRoot" placeholder="如：/data/repos/trade-system" />
          <p class="form-hint">智能体在这里干活，需要是 git 仓库。不登记的话智能体接不了活，成员也选不到这个仓库。</p>
        </el-form-item>
        <el-form-item label="默认分支">
          <el-input v-model="form.gitBranchDefault" placeholder="留空 = master" />
        </el-form-item>
      </el-form>
      <p class="muted">{{ editing ? '修改立即生效。' : '建好后你自动成为这个项目的负责人，可以任命成员、建小队、指派 issue。' }}</p>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">{{ editing ? '保存' : '创建' }}</el-button>
      </template>
    </el-dialog>

    <!-- 成员：申请建项目 -->
    <el-dialog v-model="requestVisible" title="申请建项目" width="min(480px, 100vw - 32px)" :close-on-click-modal="false">
      <p class="muted">写下项目名称和理由，管理员会在收件箱收到通知；通过后你会成为项目负责人。</p>
      <el-form label-position="top" @submit.prevent="submitRequest">
        <el-form-item label="项目名称">
          <el-input v-model="requestForm.name" placeholder="如：交易系统" maxlength="100" />
        </el-form-item>
        <el-form-item label="理由">
          <el-input v-model="requestForm.reason" type="textarea" :rows="3" placeholder="为什么要建这个项目、谁来用" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="requestVisible = false">取消</el-button>
        <el-button type="primary" :loading="submittingRequest" :disabled="!requestForm.name.trim()" @click="submitRequest">提交申请</el-button>
      </template>
    </el-dialog>

    <!-- 管理员：通过申请 -->
    <el-dialog v-model="approveVisible" title="通过建项目申请" width="min(520px, 100vw - 32px)" :close-on-click-modal="false">
      <el-form label-position="top" @submit.prevent="confirmApprove">
        <el-form-item label="怎么通过">
          <el-radio-group v-model="approveMode">
            <el-radio value="create">新建一个项目</el-radio>
            <el-radio value="existing">关联已有项目</el-radio>
          </el-radio-group>
        </el-form-item>
        <template v-if="approveMode === 'create'">
          <el-form-item label="项目名称">
            <el-input v-model="approveForm.name" placeholder="项目名称" />
          </el-form-item>
          <el-form-item label="谁能看到它">
            <el-radio-group v-model="approveForm.visibility">
              <el-radio value="PRIVATE">仅成员（推荐）</el-radio>
              <el-radio value="TEAM">全体登录成员</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="代码目录（服务器上的本机路径，可以稍后再填）">
            <el-input v-model="approveForm.canonicalRoot" placeholder="智能体在这里干活，需要是 git 仓库" />
          </el-form-item>
        </template>
        <el-form-item v-else label="关联哪个项目">
          <el-select v-model="approveForm.projectId" placeholder="选择已有的团队项目" style="width: 100%">
            <el-option v-for="p in projects" :key="p.id" :label="p.name" :value="p.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="给申请人的说明（可选）">
          <el-input v-model="approveForm.comment" placeholder="如：已经建好，你是负责人" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="approveVisible = false">取消</el-button>
        <el-button type="primary" :loading="deciding" :disabled="!approveReady" @click="confirmApprove">通过</el-button>
      </template>
    </el-dialog>

    <!-- 管理员：驳回申请（理由必填） -->
    <el-dialog v-model="rejectVisible" title="驳回建项目申请" width="min(480px, 100vw - 32px)" :close-on-click-modal="false">
      <p class="muted">驳回的理由会发给申请人：<b>{{ rejectTarget?.name }}</b></p>
      <el-input v-model="rejectReason" type="textarea" :rows="3" placeholder="为什么不能建，申请人好知道怎么改（必填）" />
      <p v-if="rejectError" class="form-error">{{ rejectError }}</p>
      <template #footer>
        <el-button @click="rejectVisible = false">取消</el-button>
        <el-button type="danger" :loading="deciding" @click="confirmReject">驳回</el-button>
      </template>
    </el-dialog>

    <!-- 成员管理 -->
    <el-dialog v-model="membersVisible" :title="`成员管理 — ${currentProject?.name ?? ''}`" width="min(680px, 100vw - 32px)" @closed="clearMemberPicker">
      <div v-if="canManageCurrent" class="member-add">
        <UserPicker
          v-model="addUserId"
          class="member-picker"
          placeholder="输入姓名搜索要加的成员"
          :exclude-ids="members.map(m => String(m.userId))"
          exclude-label="已在项目"
        />
        <el-select v-model="addRole" style="width: 130px">
          <el-option label="成员" value="MEMBER" />
          <el-option label="负责人" value="LEAD" />
        </el-select>
        <el-button type="primary" plain :loading="adding" :disabled="!addUserId"
          :title="addUserId ? '把这位同事加进项目' : '先在搜索下拉里点选一位成员（输入名字后要点候选人）'"
          @click="handleAddMember">任命</el-button>
      </div>
      <p v-else class="muted">只有项目负责人和管理员可以任命成员；同事申请加入后会出现在下方待审批。</p>
      <el-table :data="members" v-loading="membersLoading" border stripe size="small" empty-text="这个项目还没有成员">
        <el-table-column label="成员" min-width="160">
          <template #default="{ row }">
            <span class="member-cell">
              <UserAvatar :name="memberDisplayName(row)" :size="20" />
              <PersonName :username="row.username" :fallback="'未知成员'" />
            </span>
          </template>
        </el-table-column>
        <el-table-column label="角色" width="110">
          <template #default="{ row }">
            <el-tag :type="row.role === 'LEAD' ? 'warning' : 'info'" size="small">
              {{ row.role === 'LEAD' ? '负责人' : '成员' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="row.status === 'APPROVED' ? 'success' : 'warning'" size="small">
              {{ row.status === 'APPROVED' ? '已加入' : '待审批' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" min-width="170">
          <template #default="{ row }">
            <template v-if="canManageCurrent">
              <template v-if="row.status === 'PENDING'">
                <el-button size="small" type="success" plain @click="handleApprove(row)">批准</el-button>
                <el-button size="small" type="danger" plain @click="handleDecline(row)">拒绝</el-button>
              </template>
              <template v-else>
                <el-button size="small" type="danger" plain :disabled="row.username === authStore.username" @click="handleRemove(row)">移除</el-button>
              </template>
            </template>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>

    <!-- 代码仓库管理（hiapm 多仓聚合项目组建团队方案 阶段二） -->
    <el-dialog v-model="repoVisible" :title="`代码仓库 · ${repoProjectName}`" width="760px">
      <div class="repo-toolbar">
        <el-input v-model="syncAppId" placeholder="聚合项目 appId（如 hiapm）" style="width: 220px" />
        <el-button type="primary" plain :loading="repoBusy" @click="syncRepos">从聚合项目同步</el-button>
        <el-checkbox v-model="syncRemoveMissing">同步时解除已从来源移除的仓库</el-checkbox>
      </div>
      <div v-if="syncOutcome" class="repo-sync-result">
        同步结果：新增 {{ syncOutcome.added }} · 更新 {{ syncOutcome.updated }} · 解除 {{ syncOutcome.removed }} · 未变 {{ syncOutcome.unchanged }}
        <span v-if="syncOutcome.warnings?.length" class="muted">（{{ syncOutcome.warnings.length }} 条警告）</span>
      </div>
      <el-table :data="repositories" size="small">
        <el-table-column label="主仓" width="70">
          <template #default="{ row }">
            <el-tag v-if="row.primary" type="success" size="small">主仓</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="repositoryName" label="名称" width="160" show-overflow-tooltip />
        <el-table-column prop="canonicalRoot" label="路径" min-width="240" show-overflow-tooltip />
        <el-table-column prop="gitBranchDefault" label="分支" width="110" />
        <el-table-column label="来源" width="120">
          <template #default="{ row }">
            <el-tag v-if="row.sourceGroupAppId" size="small" type="info" effect="plain">{{ row.sourceGroupAppId }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="170">
          <template #default="{ row }">
            <el-button v-if="!row.primary" size="small" :loading="repoBusy" @click="makePrimary(row)">设为主仓</el-button>
            <el-button size="small" type="danger" plain :loading="repoBusy"
                       data-test="repo-unbind" @click="unbindRepo(row)">解除关联</el-button>
          </template>
        </el-table-column>
      </el-table>
      <p class="form-hint">解除关联不会删除本地仓库；主仓变更会同步更新项目页的代码目录字段。</p>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamApi, listProjectRepositories, syncProjectRepositories, setPrimaryRepository, removeProjectRepository, type TeamProject, type TeamProjectRepository, type TeamMember, type TeamProjectPayload, type ProjectRequest } from '@/api/team'
import { notifyApiError } from '@/api/apiError'
import { useAuthStore } from '@/stores/auth'
import { useTeamStore } from '@/stores/team'
import { useCreateHandoff } from '@/composables/useShell'
import { projectRequestProblem, projectRequestStatusLabel, projectRequestTagType } from '@/views/team/projectRequests'
import { usePeopleNames } from '@/views/team/usePeopleNames'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'
import UserPicker from '@/components/team/UserPicker.vue'
import UserAvatar from '@/components/team/UserAvatar.vue'
import PersonName from '@/components/team/PersonName.vue'

/**
 * 团队项目（v7.0 体验补全 + 2026-12 试用修复）：
 * - 「进入」= 切到这个团队项目（全站共享的当前项目），再去 Issues/小队/文档就是在它下面操作
 * - 新建 / 编辑时可以登记代码仓库、代码目录、默认分支（P28：以前界面上没地方填）
 * - 「建项目申请」：管理员在这里通过（新建或关联已有项目）/ 驳回；成员在这里提申请、看结果（P15）
 * - 加成员用姓名搜索选择器，不再手输用户 id
 */
const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()
const teamStore = useTeamStore()
const names = usePeopleNames()
const isAdmin = computed(() => authStore.isAdmin)

const projects = ref<TeamProject[]>([])

// ── 代码仓库管理（hiapm 多仓聚合项目组建团队方案 阶段二）──
const repoVisible = ref(false)
const repoProjectId = ref('')
const repoProjectName = ref('')
const repositories = ref<TeamProjectRepository[]>([])
const repoCounts = reactive<Record<string, number>>({})
const repoBusy = ref(false)
const syncAppId = ref('')
const syncRemoveMissing = ref(false)
const syncOutcome = ref<{ added: number; updated: number; removed: number; unchanged: number; warnings?: string[] } | null>(null)

async function openRepositories(project: TeamProject): Promise<void> {
  repoProjectId.value = project.id
  repoProjectName.value = project.name
  syncOutcome.value = null
  repoVisible.value = true
  await loadRepositories()
}

async function loadRepositories(): Promise<void> {
  try {
    const resp = await listProjectRepositories(repoProjectId.value)
    repositories.value = resp.items ?? []
    repoCounts[repoProjectId.value] = repositories.value.length
  } catch (e) {
    notifyApiError(e, '加载代码仓库失败')
  }
}

async function syncRepos(): Promise<void> {
  if (!syncAppId.value.trim()) {
    ElMessage.warning('先填聚合项目 appId（如 hiapm）')
    return
  }
  repoBusy.value = true
  try {
    syncOutcome.value = await syncProjectRepositories(repoProjectId.value, syncAppId.value.trim(), syncRemoveMissing.value)
    if (syncOutcome.value.warnings?.length) {
      ElMessage.warning(`同步完成，${syncOutcome.value.warnings.length} 条警告（见后端日志）`)
    } else {
      ElMessage.success('同步完成')
    }
  } catch (e) {
    notifyApiError(e, '同步失败')
  } finally {
    repoBusy.value = false
  }
  await loadRepositories()
}

async function makePrimary(row: TeamProjectRepository): Promise<void> {
  repoBusy.value = true
  try {
    await setPrimaryRepository(repoProjectId.value, row.repositoryKey)
    ElMessage.success('已设为主仓（项目页的代码目录已同步更新）')
  } catch (e) {
    notifyApiError(e, '设主仓失败')
  } finally {
    repoBusy.value = false
  }
  await loadRepositories()
}

async function unbindRepo(row: TeamProjectRepository): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `解除与仓库「${row.repositoryName}」的关联？不会删除本地仓库，只是这个团队不再把它当代码范围。`,
      '解除关联', { confirmButtonText: '解除', cancelButtonText: '取消', type: 'warning' })
  } catch {
    return
  }
  repoBusy.value = true
  try {
    await removeProjectRepository(repoProjectId.value, row.repositoryKey)
    ElMessage.success('已解除关联')
  } catch (e) {
    notifyApiError(e, '解除失败（主仓需先另设主仓）')
  } finally {
    repoBusy.value = false
  }
  await loadRepositories()
}
const loading = ref(false)
/** 只在项目目录里出现、我看不到内容（私密且非成员）的行：只能申请加入 */
const discoverOnly = ref(new Set<string>())

// ── 新建 / 编辑 ──
const formVisible = ref(false)
const submitting = ref(false)
const editing = ref<TeamProject | null>(null)
const form = reactive<TeamProjectPayload>({
  name: '', visibility: 'PRIVATE', codehubUrl: '', canonicalRoot: '', gitBranchDefault: '',
})

/** 项目 id → 我的成员身份（null = 非成员，可申请）。 */
const myMembershipMap = ref<Record<string, TeamMember | null>>({})

useCreateHandoff('/admin/projects', openCreate, { allowed: () => isAdmin.value })

async function loadProjects() {
  loading.value = true
  try {
    // 「我的身份」一次查回：以前是每个项目查一次，项目一多几十个并发请求把浏览器连接占满，个别超时后那一行身份就是空的
    const [list, mine] = await Promise.all([
      teamApi.listProjects(),
      teamApi.listMyMemberships().catch(() => [] as TeamMember[]),
    ])
    const byProject = new Map(mine.map(m => [m.projectId, m]))
    const only = new Set<string>()
    let rows = [...list]
    if (!isAdmin.value) {
      // 项目目录：私密项目对非成员不可见，但新人需要能找到它去申请加入（2026-12-16 角色复测：申请入口成了死路）
      const discovered = await teamApi.discoverProjects().catch(() => [])
      const seen = new Set(list.map(p => p.id))
      for (const d of discovered) {
        if (seen.has(d.id)) continue
        only.add(d.id)
        rows.push({ id: d.id, name: d.name, visibility: d.visibility })
        if (d.myStatus) {
          byProject.set(d.id, {
            id: 0, projectId: d.id, userId: 0, username: authStore.username ?? '',
            role: d.myRole ?? 'MEMBER', status: d.myStatus, createdAt: 0,
          })
        }
      }
    }
    discoverOnly.value = only
    projects.value = rows
    const map: Record<string, TeamMember | null> = {}
    for (const p of rows) map[p.id] = byProject.get(p.id) ?? null
    myMembershipMap.value = map
  } catch {
    ElMessage.error('加载项目列表失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editing.value = null
  Object.assign(form, { name: '', visibility: 'PRIVATE', codehubUrl: '', canonicalRoot: '', gitBranchDefault: '' })
  formVisible.value = true
}

function openEdit(project: TeamProject) {
  editing.value = project
  Object.assign(form, {
    name: project.name,
    visibility: project.visibility,
    codehubUrl: project.codehubUrl ?? '',
    canonicalRoot: project.canonicalRoot ?? '',
    gitBranchDefault: project.gitBranchDefault ?? '',
  })
  formVisible.value = true
}

/** 管理员，或者这个项目的已批准负责人（与后端 update 的口径一致） */
function canEdit(project: TeamProject): boolean {
  if (isAdmin.value) return true
  const m = myMembershipMap.value[project.id]
  return m?.status === 'APPROVED' && m.role === 'LEAD'
}

function codeLocationTitle(p: TeamProject): string {
  const lines = []
  if (p.codehubUrl) lines.push(`代码仓库：${p.codehubUrl}`)
  if (p.canonicalRoot) lines.push(`代码目录：${p.canonicalRoot}`)
  if (p.gitBranchDefault) lines.push(`默认分支：${p.gitBranchDefault}`)
  return lines.join('\n') || '还没有登记代码位置'
}

async function handleSubmit() {
  const name = form.name.trim()
  if (!name) {
    ElMessage.warning('请输入项目名称')
    return
  }
  submitting.value = true
  try {
    const payload: TeamProjectPayload = {
      name,
      visibility: form.visibility,
      codehubUrl: (form.codehubUrl ?? '').trim() || undefined,
      canonicalRoot: (form.canonicalRoot ?? '').trim() || undefined,
      gitBranchDefault: (form.gitBranchDefault ?? '').trim() || undefined,
    }
    if (editing.value) {
      await teamApi.updateProject(editing.value.id, payload)
      ElMessage.success('项目已更新')
    } else {
      const created = await teamApi.createProject(payload)
      ElMessage.success(`项目「${created.name}」已创建，你是项目负责人。下一步：成员管理 → 加同事`)
    }
    formVisible.value = false
    await loadProjects()
    await teamStore.refresh()
  } catch (err: unknown) {
    notifyApiError(err, editing.value ? '保存失败' : '创建失败')
  } finally {
    submitting.value = false
  }
}

function isMemberOf(project: TeamProject) {
  return !!myMembershipMap.value[project.id]
}

/** 能「进入」= 已批准成员，或全员可见项目（非成员可以查看）；目录里的私密项目只能申请。
 *  待审批（PENDING）时不能进——详情接口还按「非成员」拒绝，进去只会看到 undefined 项目名的横幅（2026-12-16 复测） */
function canEnter(project: TeamProject) {
  const m = myMembershipMap.value[project.id]
  return (m != null && m.status === 'APPROVED') || project.visibility === 'TEAM'
}

function myRoleLabel(project: TeamProject) {
  const m = myMembershipMap.value[project.id]
  // 管理员不用「加入」也能管任何项目：写成「未加入」会让人以为他没权限
  if (!m) return isAdmin.value ? '管理员' : '未加入'
  if (m.status === 'PENDING') return '待审批'
  return m.role === 'LEAD' ? '负责人' : '成员'
}

function myRoleTag(project: TeamProject): 'warning' | 'info' | 'success' {
  const m = myMembershipMap.value[project.id]
  if (!m) return 'info'
  if (m.status === 'PENDING') return 'warning'
  return m.role === 'LEAD' ? 'warning' : 'success'
}

/** 进入 = 切到这个团队项目；登录成员直接去 Issues，非成员停在成员管理旁申请 */
function enter(project: TeamProject) {
  teamStore.setCurrent(project.id)
  router.push('/team/issues')
}

function enterById(id: string | number) {
  const hit = projects.value.find(p => p.id === String(id))
  if (hit) enter(hit)
  else ElMessage.warning('关联的项目已不存在')
}

async function handleApply(project: TeamProject) {
  try {
    await ElMessageBox.confirm(`申请加入「${project.name}」？负责人审批后生效。`, '申请加入', { type: 'info' })
  } catch {
    return
  }
  try {
    await teamApi.apply(project.id)
    ElMessage.success('申请已提交，等待负责人审批')
    myMembershipMap.value = { ...myMembershipMap.value, [project.id]: { id: 0, projectId: project.id, userId: 0, username: authStore.username ?? '', role: 'MEMBER', status: 'PENDING', createdAt: 0 } }
    // 申请后项目对我可见（PENDING 成员可读），不再算「仅目录可见」
    const next = new Set(discoverOnly.value)
    next.delete(project.id)
    discoverOnly.value = next
  } catch (err: unknown) {
    notifyApiError(err, '申请失败')
  }
}

/** 当前打开的项目我能不能管成员：管理员或该项目负责人（与后端同口径） */
const canManageCurrent = computed(() => {
  if (!currentProject.value) return false
  return canEdit(currentProject.value)
})

async function openMembers(project: TeamProject) {
  currentProject.value = project
  membersVisible.value = true
  membersLoading.value = true
  try {
    members.value = await teamApi.listMembers(project.id)
    names.ensure(members.value.map(m => m.username))
  } catch (err: unknown) {
    notifyApiError(err, '加载成员列表失败')
  } finally {
    membersLoading.value = false
  }
}

function memberDisplayName(m: TeamMember): string {
  return names.nameOf(m.username)
}

function clearMemberPicker() {
  addUserId.value = null
  addRole.value = 'MEMBER'
}

async function refreshMembers() {
  if (!currentProject.value) return
  members.value = await teamApi.listMembers(currentProject.value.id).catch(() => [])
  const me = await teamApi.myMembership(currentProject.value.id).catch(() => null)
  myMembershipMap.value = { ...myMembershipMap.value, [currentProject.value.id]: me }
  if (currentProject.value.id === teamStore.currentId) teamStore.fetchMembership()
}

async function handleAddMember() {
  if (!addUserId.value || !currentProject.value) {
    ElMessage.warning('请先选择要加的成员')
    return
  }
  adding.value = true
  try {
    await teamApi.addMember(currentProject.value.id, Number(addUserId.value), addRole.value)
    const who = names.nameById(addUserId.value, '该成员')
    ElMessage.success(`已任命 ${who}`)
    addUserId.value = null
    await refreshMembers()
  } catch (err: unknown) {
    notifyApiError(err, '任命失败')
  } finally {
    adding.value = false
  }
}

async function handleApprove(member: TeamMember) {
  if (!currentProject.value) return
  try {
    await teamApi.addMember(currentProject.value.id, Number(member.userId), 'MEMBER')
    ElMessage.success(`已批准 ${names.nameOf(member.username)}`)
    await refreshMembers()
  } catch (err: unknown) {
    notifyApiError(err, '批准失败')
  }
}

async function handleDecline(member: TeamMember) {
  if (!currentProject.value) return
  try {
    await teamApi.removeMember(currentProject.value.id, Number(member.userId))
    ElMessage.success(`已拒绝 ${names.nameOf(member.username)} 的申请`)
    await refreshMembers()
  } catch (err: unknown) {
    notifyApiError(err, '拒绝失败')
  }
}

async function handleRemove(member: TeamMember) {
  if (!currentProject.value) return
  try {
    await ElMessageBox.confirm(`确认将 ${names.nameOf(member.username)} 移出项目？`, '提示', { type: 'warning' })
  } catch {
    return
  }
  try {
    await teamApi.removeMember(currentProject.value.id, Number(member.userId))
    ElMessage.success('已移除')
    await refreshMembers()
  } catch (err: unknown) {
    notifyApiError(err, '移除失败')
  }
}

const membersVisible = ref(false)
const membersLoading = ref(false)
const currentProject = ref<TeamProject | null>(null)
const members = ref<TeamMember[]>([])
const addUserId = ref<string | null>(null)
const addRole = ref<'LEAD' | 'MEMBER'>('MEMBER')
const adding = ref(false)

// ── 建项目申请 ──
const requestsRef = ref<HTMLElement | null>(null)
const requests = ref<ProjectRequest[]>([])
const requestsLoading = ref(false)
const requestFilter = ref<'all' | 'PENDING' | 'APPROVED' | 'REJECTED'>('all')
const spotlightRequests = ref(false)

const filteredRequests = computed(() => requestFilter.value === 'all'
  ? requests.value
  : requests.value.filter(r => r.status === requestFilter.value))

const requestEmptyText = computed(() => {
  if (requestFilter.value === 'PENDING') return isAdmin.value ? '没有待审批的申请' : '你没有在等审批的申请'
  return isAdmin.value ? '还没有人申请建项目' : '你还没有提过建项目的申请'
})

async function loadRequests() {
  requestsLoading.value = true
  try {
    requests.value = await teamApi.listProjectRequests()
    names.ensure(requests.value.map(r => r.requesterName).filter((x): x is string => Boolean(x)))
  } catch (err: unknown) {
    requests.value = []
    notifyApiError(err, '加载建项目申请失败')
  } finally {
    requestsLoading.value = false
  }
}

// 成员：申请建项目
const requestVisible = ref(false)
const requestForm = reactive({ name: '', reason: '' })
const submittingRequest = ref(false)

function openRequest() {
  requestForm.name = ''
  requestForm.reason = ''
  requestVisible.value = true
}

async function submitRequest() {
  const problem = projectRequestProblem('create', requestForm)
  if (problem) {
    ElMessage.warning(problem)
    return
  }
  submittingRequest.value = true
  try {
    await teamApi.submitProjectRequest({ name: requestForm.name.trim(), reason: requestForm.reason.trim() })
    ElMessage.success('已提交，等待管理员审批')
    requestVisible.value = false
    requestFilter.value = 'PENDING'
    await loadRequests()
  } catch (err: unknown) {
    // 同名的申请还在等审批时后端返回 409：按它给的话提示
    notifyApiError(err, '提交失败')
  } finally {
    submittingRequest.value = false
  }
}

// 管理员：通过（新建项目或关联已有项目）
const approveVisible = ref(false)
const approveMode = ref<'create' | 'existing'>('create')
const approveTarget = ref<ProjectRequest | null>(null)
const approveForm = reactive({ name: '', visibility: 'PRIVATE' as 'PRIVATE' | 'TEAM', canonicalRoot: '', projectId: '', comment: '' })
const deciding = ref(false)

function openApprove(request: ProjectRequest, mode: 'create' | 'existing') {
  approveTarget.value = request
  approveMode.value = mode
  Object.assign(approveForm, { name: request.name, visibility: 'PRIVATE', canonicalRoot: '', projectId: '', comment: '' })
  approveVisible.value = true
}

const approveReady = computed(() => approveMode.value === 'create'
  ? Boolean(approveForm.name.trim())
  : Boolean(approveForm.projectId))

async function confirmApprove() {
  if (!approveTarget.value) return
  deciding.value = true
  try {
    let projectId = approveForm.projectId || undefined
    if (approveMode.value === 'create') {
      const created = await teamApi.createProject({
        name: approveForm.name.trim(),
        visibility: approveForm.visibility,
        canonicalRoot: approveForm.canonicalRoot.trim() || undefined,
      })
      projectId = created.id
    }
    await teamApi.decideProjectRequest(approveTarget.value.id, {
      action: 'approve', projectId, comment: approveForm.comment.trim() || undefined,
    })
    ElMessage.success(`已通过${projectId ? '，申请人已是项目负责人' : ''}`)
    approveVisible.value = false
    await Promise.all([loadRequests(), loadProjects()])
    teamStore.refresh()
  } catch (err: unknown) {
    notifyApiError(err, '审批失败')
  } finally {
    deciding.value = false
  }
}

// 管理员：驳回（理由必填）
const rejectVisible = ref(false)
const rejectTarget = ref<ProjectRequest | null>(null)
const rejectReason = ref('')
const rejectError = ref('')

function openReject(request: ProjectRequest) {
  rejectTarget.value = request
  rejectReason.value = ''
  rejectError.value = ''
  rejectVisible.value = true
}

async function confirmReject() {
  if (!rejectTarget.value) return
  const problem = projectRequestProblem('reject', { name: rejectTarget.value.name, reason: rejectReason.value })
  if (problem) {
    rejectError.value = problem
    return
  }
  deciding.value = true
  try {
    await teamApi.decideProjectRequest(rejectTarget.value.id, { action: 'reject', comment: rejectReason.value.trim() })
    ElMessage.success('已驳回，理由会通知申请人')
    rejectVisible.value = false
    await loadRequests()
  } catch (err: unknown) {
    notifyApiError(err, '驳回失败')
  } finally {
    deciding.value = false
  }
}

function formatTime(ts: number | string | null | undefined): string {
  if (!ts) return '—'
  const n = Number(ts)
  if (!Number.isFinite(n)) return '—'
  return new Date(n < 1e12 ? n * 1000 : n).toLocaleString()
}

onMounted(async () => {
  await Promise.all([loadProjects(), loadRequests()])
  // 收件箱里「建项目申请」的通知带 ?tab=requests 过来：定位到申请区，管理员默认看待审批
  if (route.query.tab === 'requests') {
    if (isAdmin.value) requestFilter.value = 'PENDING'
    spotlightRequests.value = true
    await nextTick()
    requestsRef.value?.scrollIntoView({ behavior: 'smooth', block: 'start' })
    setTimeout(() => { spotlightRequests.value = false }, 2400)
  }
})
</script>

<style scoped>
.mb {
  margin-bottom: 16px;
}

/* 提示里的「下一步」文字和按钮：窄的时候自动换行，按钮不再挤在句尾 */
.alert-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 8px;
}

.proj-name {
  display: flex;
  align-items: center;
  gap: 8px;
}

.proj-code {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
  margin-top: 2px;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.proj-code code {
  font-family: var(--font-mono);
  font-size: var(--fs-12);
}

.member-cell {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.member-add {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
}

.member-picker {
  flex: 1;
}

.requests {
  margin-top: 20px;
  padding: 14px 16px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  background: var(--color-surface);
  transition: border-color 0.3s, box-shadow 0.3s;
}

.requests.spotlight,
.requests:focus-within {
  border-color: var(--color-accent);
  box-shadow: 0 0 0 3px var(--color-accent-light);
}

.card-head {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.card-title {
  flex: 1;
  min-width: 240px;
}

.card-title h2 {
  margin: 0;
  font-size: var(--fs-17);
}

.card-title .muted {
  margin: 4px 0 0;
}

.form-hint {
  margin: 6px 0 0;
  font-size: var(--fs-12);
  line-height: 1.6;
  color: var(--color-text-muted);
}

.form-error {
  margin: 6px 0 0;
  font-size: var(--fs-12);
  color: var(--el-color-danger);
}

.muted {
  margin: 0 0 8px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
