<template>
  <div class="issue-list">
    <TeamPageHeader title="Issues" description="团队的任务与技术债都在这里：建单、指派、流转、评论。">
      <template #context>
        <TeamProjectSelect />
      </template>
      <el-button type="primary" :disabled="!canCreate" :title="createTitle" @click="openCreate">新建 Issue</el-button>
      <el-button :disabled="!projectId || !isPrivileged" @click="openColumns">自定义列</el-button>
    </TeamPageHeader>

    <div v-if="!ready" v-loading="true" class="loading-block" />

    <NoTeamProject v-else-if="!projectId" />

    <template v-else>
      <el-alert v-if="!isMember" type="info" :closable="false" show-icon class="mb"
        :title="`你还不是「${project?.name}」的成员：可以查看，建单和评论要先加入项目。`">
        <router-link to="/admin/projects" class="link">去「团队项目」申请加入</router-link>
      </el-alert>

      <!-- 快速筛选：全部 / 我负责的 / 未指派 -->
      <div class="quick-tabs" role="tablist" aria-label="快速筛选">
        <button
          v-for="tab in quickTabs"
          :key="tab.key"
          type="button"
          class="quick-tab"
          role="tab"
          :aria-selected="quick === tab.key"
          :class="{ on: quick === tab.key }"
          @click="quick = tab.key"
        >
          {{ tab.label }}<span class="qt-n">{{ tab.count }}</span>
        </button>
      </div>

      <div class="filter-bar">
        <el-select v-model="filters.status" style="width: 130px" clearable placeholder="状态" @change="loadIssues">
          <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
        </el-select>
        <el-select v-model="filters.priority" style="width: 110px" clearable placeholder="优先级" @change="loadIssues">
          <el-option v-for="p in PRIORITY" :key="p.value" :label="p.label" :value="p.value" />
        </el-select>
        <el-select v-model="filters.labelId" style="width: 130px" clearable placeholder="标签" @change="loadIssues">
          <el-option v-for="l in projectLabels" :key="String(l.id)" :label="l.name" :value="String(l.id)" />
        </el-select>
        <el-select v-model="filters.source" style="width: 140px" clearable placeholder="来源" @change="loadIssues">
          <el-option v-for="s in SOURCES" :key="s.value" :label="s.label" :value="s.value" />
        </el-select>
        <UserPicker v-model="assigneeFilter" placeholder="按负责人筛选" width="170px" @change="loadIssues" />
        <el-input v-model="keyword" placeholder="搜索 #序号 或标题" clearable style="width: 200px" @input="onKeyword" @clear="loadIssues">
          <template #prefix><el-icon><Search /></el-icon></template>
        </el-input>
        <el-button size="small" @click="openSaveView">保存视图</el-button>
        <el-dropdown v-if="savedViews.length" @command="applySavedView">
          <el-button size="small">我的视图 ▾</el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item v-for="v in savedViews" :key="String(v.id)" :command="v">
                {{ v.name }}
                <el-button size="small" text type="danger" @click.stop="handleDeleteView(v)">删</el-button>
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <span class="spring" />
        <el-radio-group v-model="viewMode" size="small">
          <el-radio-button value="list">列表</el-radio-button>
          <el-radio-button value="board">看板</el-radio-button>
          <el-radio-button value="table">表格</el-radio-button>
        </el-radio-group>
      </div>

      <!-- 列表 / 表格 -->
      <el-table v-if="viewMode !== 'board'" :data="visibleIssues" v-loading="loading" border stripe>
        <el-table-column prop="identifier" label="#" width="70" />
        <el-table-column prop="title" label="标题" min-width="240">
          <template #default="{ row }">
            <el-link type="primary" @click="openDetail(row)">{{ row.title }}</el-link>
          </template>
        </el-table-column>
        <el-table-column v-if="viewMode === 'table'" prop="description" label="描述" min-width="180" show-overflow-tooltip />
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="优先级" width="90">
          <template #default="{ row }">
            <el-tag :type="priorityTagType(row.priority)" size="small">{{ priorityLabel(row.priority) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="负责人" width="150">
          <template #default="{ row }">
            <span v-if="row.assigneeName" class="assignee">
              <UserAvatar :name="row.assigneeName" :size="20" />{{ row.assigneeName }}
            </span>
            <el-button v-else-if="canAssign" text type="primary" size="small" @click="openAssign(row)">指派</el-button>
            <span v-else class="muted">未指派</span>
          </template>
        </el-table-column>
        <el-table-column label="标签" min-width="140">
          <template #default="{ row }">
            <el-tag v-for="l in row.labels" :key="l" size="small" style="margin-right: 4px">{{ l }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="reporter" label="创建人" width="110" />
        <el-table-column v-if="viewMode === 'table'" label="创建时间" width="160">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <template #empty>
          <el-empty :image-size="80" :description="hasAnyFilter ? '没有符合条件的 issue' : '这个项目还没有 issue'">
            <el-button v-if="!hasAnyFilter" type="primary" :disabled="!canCreate" @click="openCreate">新建第一个 Issue</el-button>
            <el-button v-else @click="resetFilters">清空筛选</el-button>
          </el-empty>
        </template>
      </el-table>

      <!-- 看板 -->
      <div v-else class="board" v-loading="loading">
        <div v-for="s in statuses" :key="s.value" class="board-col">
          <div class="board-col-head">
            {{ s.label }}
            <el-tag size="small" type="info">{{ issuesOf(s.value).length }}</el-tag>
          </div>
          <div v-for="row in issuesOf(s.value)" :key="row.id" class="board-card" @click="openDetail(row)">
            <div class="board-card-title">#{{ row.identifier }} {{ row.title }}</div>
            <div class="board-card-meta">
              <el-tag :type="priorityTagType(row.priority)" size="small">{{ priorityLabel(row.priority) }}</el-tag>
              <span v-if="row.assigneeName" class="assignee">
                <UserAvatar :name="row.assigneeName" :size="16" />{{ row.assigneeName }}
              </span>
              <span v-else class="muted">未指派</span>
            </div>
          </div>
          <div v-if="!issuesOf(s.value).length" class="board-empty">暂无</div>
        </div>
      </div>

      <!-- 保存视图 -->
      <el-dialog v-model="saveViewVisible" title="保存视图" width="420px" :close-on-click-modal="false">
        <el-form label-position="top">
          <el-form-item label="视图名">
            <el-input v-model="saveViewName" placeholder="如：我的待办" />
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="saveViewVisible = false">取消</el-button>
          <el-button type="primary" :loading="savingView" @click="handleSaveView">保存</el-button>
        </template>
      </el-dialog>

      <!-- 新建 Issue -->
      <el-dialog v-model="createVisible" title="新建 Issue" width="520px" :close-on-click-modal="false">
        <el-form label-position="top">
          <el-form-item label="标题">
            <el-input v-model="createForm.title" placeholder="issue 标题" />
          </el-form-item>
          <el-form-item label="描述">
            <el-input v-model="createForm.description" type="textarea" :rows="3" placeholder="可选：背景、复现步骤、验收标准" />
          </el-form-item>
          <div class="field-grid">
            <el-form-item label="优先级">
              <el-select v-model="createForm.priority" style="width: 100%">
                <el-option v-for="p in PRIORITY" :key="p.value" :label="p.label" :value="p.value" />
              </el-select>
            </el-form-item>
            <el-form-item v-if="canAssign" label="负责人">
              <UserPicker v-model="createForm.assigneeId" placeholder="留空 = 暂不指派" />
            </el-form-item>
          </div>
        </el-form>
        <template #footer>
          <el-button @click="createVisible = false">取消</el-button>
          <el-button type="primary" :loading="creating" @click="handleCreate">创建</el-button>
        </template>
      </el-dialog>

      <!-- 详情抽屉 -->
      <el-drawer v-model="detailVisible" size="560px" :title="`#${detail?.issue?.identifier} ${detail?.issue?.title ?? ''}`">
        <template v-if="detail">
          <el-form label-position="top">
            <div class="field-grid">
              <el-form-item label="状态">
                <el-select v-model="statusDraft" style="width: 100%" @change="handleStatus">
                  <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
                </el-select>
              </el-form-item>
              <el-form-item label="优先级">
                <el-select v-model="priorityDraft" style="width: 100%" :disabled="!isPrivileged" @change="handlePriority">
                  <el-option v-for="p in PRIORITY" :key="p.value" :label="p.label" :value="p.value" />
                </el-select>
              </el-form-item>
            </div>
            <el-form-item label="负责人">
              <div class="assign-row" :class="{ pulse: assignPulse }">
                <UserPicker
                  v-model="assigneeDraft"
                  :disabled="!canAssign"
                  :placeholder="canAssign ? '点击选择负责人' : '未指派'"
                  width="240px"
                  @change="handleAssign"
                />
                <span class="muted">{{ canAssign ? (detail.issue.assigneeId ? '修改后立即生效' : '指派后对方会收到通知') : '仅项目负责人/管理员可指派' }}</span>
              </div>
            </el-form-item>
            <el-form-item label="描述">
              <el-input v-model="descDraft" type="textarea" :rows="4" />
              <el-button size="small" style="margin-top: 8px" @click="handleSaveDesc">保存描述</el-button>
            </el-form-item>
          </el-form>

          <el-divider>子任务</el-divider>
          <div v-for="c in children" :key="c.id" class="sub-row">
            <el-link type="primary" @click="openDetail(c)">#{{ c.identifier }} {{ c.title }}</el-link>
            <el-tag :type="statusTagType(c.status)" size="small">{{ statusLabel(c.status) }}</el-tag>
          </div>
          <div class="inline-add">
            <el-input v-model="newSubtaskTitle" placeholder="子任务标题" @keyup.enter="handleAddSubtask" />
            <el-button type="primary" plain :loading="addingSubtask" @click="handleAddSubtask">添加</el-button>
          </div>

          <el-divider>依赖关系</el-divider>
          <div v-for="r in relations" :key="r.id" class="sub-row">
            <el-tag :type="relationTagType(r.kind)" size="small">{{ relationLabel(r.kind) }}</el-tag>
            <el-link type="primary" @click="openRelationTarget(r)">#{{ r.toIdentifier ?? r.toId }} {{ r.toTitle }}</el-link>
            <el-tag :type="statusTagType(r.toStatus)" size="small">{{ statusLabel(r.toStatus) }}</el-tag>
            <el-button size="small" type="danger" plain @click="handleRemoveRelation(r)">移除</el-button>
          </div>
          <div class="inline-add">
            <IssuePicker v-model="newRelationToId" :project-id="detail.issue.projectId" :exclude-id="detail.issue.id" />
            <el-select v-model="newRelationKind" style="width: 110px">
              <el-option label="阻塞于" value="blocked_by" />
              <el-option label="重复" value="duplicates" />
              <el-option label="相关" value="related" />
            </el-select>
            <el-button type="primary" plain :loading="addingRelation" :disabled="!newRelationToId" @click="handleAddRelation">添加</el-button>
          </div>

          <el-divider>评论</el-divider>
          <div v-for="c in comments" :key="c.id" class="comment-row">
            <div class="comment-head">
              <UserAvatar :name="c.author" :size="22" />
              <b>{{ c.author }}</b>
              <span class="muted">{{ formatTime(c.createdAt) }}<template v-if="c.editedAt"> · 已编辑</template></span>
              <!-- 与后端口径一致：仅评论作者、项目负责人/管理员能删；别人看到的按钮点了也是 403，不如不显示 -->
              <el-button v-if="isPrivileged || c.author === authStore.username" size="small" text type="danger" @click="handleDeleteComment(c)">删除</el-button>
            </div>
            <div class="comment-body">{{ c.body }}</div>
          </div>
          <div class="inline-add">
            <el-input v-model="newCommentBody" placeholder="评论（Markdown，@用户名 提及）" @keyup.enter="handleAddComment" />
            <el-button type="primary" plain :loading="addingComment" @click="handleAddComment">发表</el-button>
          </div>

          <el-divider>附件</el-divider>
          <div v-for="a in attachments" :key="a.id" class="sub-row">
            <a :href="attachmentDownloadUrl(a)" target="_blank">{{ a.name }}</a>
            <span class="muted">{{ formatSize(a.size) }}</span>
            <el-button v-if="isPrivileged || a.uploader === authStore.username" size="small" type="danger" text @click="handleDeleteAttachment(a)">删除</el-button>
          </div>
          <div class="inline-add">
            <input ref="fileInput" type="file" style="display: none" @change="handleFileChosen" />
            <el-button type="primary" plain :loading="uploading" @click="pickFile">上传附件</el-button>
          </div>

          <el-divider>唤醒规则</el-divider>
          <p class="section-hint">满足条件时让智能体接手这个 issue：例如「明早 9 点检查进度」「有人评论就继续推进」。</p>
          <div v-for="w in wakeups" :key="String(w.id)" class="sub-row">
            <el-tag size="small">{{ wakeupKindLabel(w.kind) }}</el-tag>
            <span class="wakeup-cond">{{ wakeupConditionText(w) }}</span>
            <span v-if="w.instruction" class="muted ellipsis" :title="w.instruction">{{ w.instruction }}</span>
            <el-tag v-if="!w.active" size="small" type="info">已关闭</el-tag>
            <el-button size="small" type="danger" text @click="handleDeleteWakeup(w)">删除</el-button>
          </div>
          <div class="wakeup-form">
            <div class="wakeup-line">
              <el-select v-model="newWakeup.kind" style="width: 170px">
                <el-option v-for="k in WAKEUP_KINDS" :key="k.value" :value="k.value" :label="k.label" />
              </el-select>
              <el-select v-model="newWakeup.agentId" clearable placeholder="交给哪个智能体（留空 = 默认）" style="width: 250px">
                <el-option v-for="a in agents" :key="String(a.id)" :value="String(a.id)" :label="a.name" />
              </el-select>
            </div>
            <div class="wakeup-line">
              <el-date-picker
                v-if="newWakeup.kind === 'time_once'"
                v-model="newWakeup.at"
                type="datetime"
                value-format="X"
                placeholder="选择触发时间"
                style="width: 210px"
              />
              <el-select v-else-if="newWakeup.kind === 'time_periodic'" v-model="newWakeup.intervalSeconds" style="width: 210px">
                <el-option v-for="o in INTERVALS" :key="o.value" :label="o.label" :value="o.value" />
              </el-select>
              <template v-else-if="newWakeup.kind === 'other_issue_status'">
                <IssuePicker v-model="newWakeup.refIssueId" :project-id="detail.issue.projectId" :exclude-id="detail.issue.id" width="250px" placeholder="哪一个 issue" />
                <el-select v-model="newWakeup.refStatus" style="width: 130px">
                  <el-option v-for="s in statuses" :key="s.value" :label="`变为${s.label}`" :value="s.value" />
                </el-select>
              </template>
              <el-select v-else-if="newWakeup.kind === 'field_change'" v-model="newWakeup.refStatus" style="width: 210px">
                <el-option v-for="s in statuses" :key="s.value" :label="`状态变为${s.label}`" :value="s.value" />
              </el-select>
              <span v-else class="muted">{{ WAKEUP_KINDS.find(k => k.value === newWakeup.kind)?.hint }}</span>
            </div>
            <el-input
              v-model="newWakeup.instruction"
              type="textarea"
              :rows="2"
              placeholder="唤醒后让智能体做什么（建议写清楚，例如：检查依赖的 issue 是否已完成，完成了就开始开发）"
            />
            <div class="inline-add" style="margin-top: 8px">
              <el-button type="primary" plain :loading="addingWakeup" :disabled="!wakeupReady" @click="handleAddWakeup">添加</el-button>
            </div>
          </div>

          <el-divider>时间线</el-divider>
          <el-timeline>
            <el-timeline-item v-for="e in detail.events" :key="e.id" :timestamp="formatTime(e.createdAt)">
              {{ eventLabel(e) }}
            </el-timeline-item>
          </el-timeline>
        </template>
      </el-drawer>

      <!-- 自定义列管理 -->
      <el-dialog v-model="columnsVisible" title="自定义列" width="560px" :close-on-click-modal="false">
        <el-table :data="columnDefs" border size="small">
          <el-table-column prop="name" label="列名" min-width="120" />
          <el-table-column label="类型" width="90">
            <template #default="{ row }">{{ { text: '文本', select: '下拉', number: '数字' }[row.type as string] ?? row.type }}</template>
          </el-table-column>
          <el-table-column prop="options" label="选项" min-width="140" />
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button size="small" type="danger" plain @click="handleDeleteColumn(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="inline-add" style="margin-top: 12px">
          <el-input v-model="newColumn.name" placeholder="列名" style="width: 140px" />
          <el-select v-model="newColumn.type" style="width: 110px">
            <el-option label="文本" value="text" />
            <el-option label="下拉" value="select" />
            <el-option label="数字" value="number" />
          </el-select>
          <el-input v-model="newColumn.options" placeholder="选项，逗号分隔（下拉类型用）" style="width: 220px" />
          <el-button type="primary" plain @click="handleCreateColumn">添加</el-button>
        </div>
      </el-dialog>
    </template>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onActivated } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Search } from '@element-plus/icons-vue'
import { issueApi, viewApi, type TeamIssue, type ColumnDef, type IssueRelation, type IssueComment, type IssueAttachment, type TeamLabel, type SavedView } from '@/api/issue'
import { agentApi, type AgentItem } from '@/api/agent'
import { peopleApi } from '@/api/people'
import { teamOpsApi } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'
import { useTeamProject } from '@/composables/useTeamProject'
import { useCreateHandoff } from '@/composables/useShell'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'
import TeamProjectSelect from '@/components/team/TeamProjectSelect.vue'
import NoTeamProject from '@/components/team/NoTeamProject.vue'
import UserPicker from '@/components/team/UserPicker.vue'
import IssuePicker from '@/components/team/IssuePicker.vue'
import UserAvatar from '@/components/team/UserAvatar.vue'

/**
 * Issues（v7.0 体验补全）：
 * - 团队项目来自全站共享的 stores/team（页头下拉与侧栏切换器是同一份状态）
 * - 负责人筛选 / 建单指派 / 详情改指派 / 依赖目标 全部用选择器，不再手输 id
 * - 快速筛选（全部 / 我负责的 / 未指派）+ 关键字搜索；空态给出下一步
 * - 唤醒规则按类型给出对应输入 + 「唤醒后做什么」指令，不再手写 condition JSON
 */
const route = useRoute()
const authStore = useAuthStore()

const { store: teamStore, projectId, project, ready } = useTeamProject(onProjectChange, { manual: true })
// 命令面板 / 首页的「新建 Issue」：项目清单就绪后再弹新建对话框（当前不能建单时说明原因）
useCreateHandoff('/team/issues', openCreate, {
  when: ready,
  allowed: () => canCreate.value,
  denied: () => ElMessage.info(createTitle.value),
})


const statuses = [
  { value: 'backlog', label: '待规划' },
  { value: 'todo', label: '待办' },
  { value: 'in_progress', label: '进行中' },
  { value: 'in_review', label: '评审中' },
  { value: 'done', label: '已完成' },
]
const PRIORITY = [
  { value: 'low', label: '低' }, { value: 'medium', label: '中' }, { value: 'high', label: '高' }, { value: 'urgent', label: '紧急' },
]
/** 证据来源（技术债迁移时的三类出处） */
const SOURCES = [
  { value: 'log', label: '日志' }, { value: 'arch_rule', label: '架构规则' }, { value: 'arch_ai', label: '架构 AI' },
]
const INTERVALS = [
  { value: 3600, label: '每小时' }, { value: 21600, label: '每 6 小时' }, { value: 86400, label: '每天' }, { value: 604800, label: '每周' },
]

/** 能管理当前项目的人 = 管理员或项目负责人（与后端对指派/优先级/小队的口径一致） */
const isPrivileged = computed(() => teamStore.canManage)
/** 建单、评论要求是已批准的项目成员（管理员不算自动成员） */
const isMember = computed(() => teamStore.isMember)
const canAssign = computed(() => isPrivileged.value && !!projectId.value)
const canCreate = computed(() => !!projectId.value && isMember.value)
const createTitle = computed(() => {
  if (!projectId.value) return '请先选择团队项目'
  if (!isMember.value) return '仅项目成员可建单——到「团队项目」页申请加入'
  return '新建一个 issue'
})

const viewMode = ref<'list' | 'board' | 'table'>('list')
const quick = ref<'all' | 'mine' | 'unassigned'>('all')
const filters = reactive({ status: '', priority: '', labelId: '', source: '' })
const assigneeFilter = ref<string | null>(null)
const keyword = ref('')
const issues = ref<TeamIssue[]>([])
const loading = ref(false)
const projectLabels = ref<TeamLabel[]>([])
const savedViews = ref<SavedView[]>([])
const saveViewVisible = ref(false)
const saveViewName = ref('')
const savingView = ref(false)

function isMine(i: TeamIssue) {
  if (i.assigneeName) return i.assigneeName === authStore.username
  return !i.assigneeId && i.reporter === authStore.username
}

const quickTabs = computed(() => [
  { key: 'all' as const, label: '全部', count: issues.value.length },
  { key: 'mine' as const, label: '我负责的', count: issues.value.filter(isMine).length },
  { key: 'unassigned' as const, label: '未指派', count: issues.value.filter(i => i.assigneeId == null).length },
])

/** 快速筛选在已加载的列表上做（接口按项目整表返回） */
const visibleIssues = computed(() => {
  if (quick.value === 'mine') return issues.value.filter(isMine)
  if (quick.value === 'unassigned') return issues.value.filter(i => i.assigneeId == null)
  return issues.value
})

const hasAnyFilter = computed(() => Boolean(
  filters.status || filters.priority || filters.labelId || filters.source || assigneeFilter.value || keyword.value.trim()))

const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({ title: '', description: '', priority: 'medium', assigneeId: null as string | null })

const detailVisible = ref(false)
const detail = ref<{ issue: TeamIssue; properties: unknown[]; events: { id: number | string; actor: string; kind: string; fromValue: string; toValue: string; createdAt: number | string }[] } | null>(null)
const statusDraft = ref('')
const priorityDraft = ref('')
const descDraft = ref('')
const assigneeDraft = ref<string | null>(null)
const assignPulse = ref(false)
let assignPulseTimer: ReturnType<typeof setTimeout> | null = null

const children = ref<TeamIssue[]>([])
const relations = ref<IssueRelation[]>([])
const newSubtaskTitle = ref('')
const addingSubtask = ref(false)
const newRelationToId = ref<string | null>(null)
const newRelationKind = ref('blocked_by')
const addingRelation = ref(false)

const comments = ref<IssueComment[]>([])
const newCommentBody = ref('')
const addingComment = ref(false)
const attachments = ref<IssueAttachment[]>([])

// ── 唤醒规则（M2.5，issue 详情内维护）──
interface WakeupRow {
  id: string; kind: string; condition: string; instruction: string | null
  agentId: string | null; active: boolean; lastFiredAt: string | null
}
const WAKEUP_KINDS: { value: string; label: string; hint: string }[] = [
  { value: 'comment', label: '有人评论时', hint: '任何人在这个 issue 下评论就唤醒（「确认/驳回/追问」这类门禁回复除外）' },
  { value: 'time_once', label: '到某个时间点', hint: '' },
  { value: 'time_periodic', label: '按周期反复', hint: '' },
  { value: 'field_change', label: '状态变为…时', hint: '' },
  { value: 'run_done', label: '上一次运行结束时', hint: '这个 issue 上的智能体运行一结束就唤醒' },
  { value: 'subtasks_done', label: '子任务全部完成时', hint: '所有子任务都已完成时唤醒' },
  { value: 'mr_ci', label: '关联 MR 被合并时', hint: 'CodeHub Webhook 送来关联合并请求的合并事件时唤醒' },
  { value: 'other_issue_status', label: '另一个 issue 变状态时', hint: '' },
  { value: 'raw_event', label: '收到原始事件时', hint: '按事件模式匹配（高级用法，暂只支持规则 {}）' },
]
const wakeups = ref<WakeupRow[]>([])
const agents = ref<AgentItem[]>([])
const addingWakeup = ref(false)
const newWakeup = reactive({
  kind: 'comment', agentId: '' as string,
  at: '' as string, intervalSeconds: 86400,
  refIssueId: null as string | null, refStatus: 'done',
  instruction: '',
})

function wakeupKindLabel(kind: string) {
  return WAKEUP_KINDS.find(k => k.value === kind)?.label ?? kind
}

const wakeupReady = computed(() => {
  if (newWakeup.kind === 'time_once') return !!newWakeup.at
  if (newWakeup.kind === 'other_issue_status') return !!newWakeup.refIssueId
  return true
})

/** 把表单拼成后端的 condition JSON（各类型必填项不同，缺失的由 wakeupReady 拦住） */
function buildCondition(): string {
  switch (newWakeup.kind) {
    case 'time_once':
      return JSON.stringify({ at: Number(newWakeup.at) })
    case 'time_periodic':
      return JSON.stringify({ intervalSeconds: newWakeup.intervalSeconds })
    case 'field_change':
      return JSON.stringify({ value: newWakeup.refStatus })
    case 'other_issue_status':
      return JSON.stringify({ issueId: Number(newWakeup.refIssueId), status: newWakeup.refStatus })
    default:
      return '{}'
  }
}

function humanSeconds(sec: number) {
  const hit = INTERVALS.find(o => o.value === sec)
  if (hit) return hit.label
  return sec >= 86400 ? `每 ${Math.round(sec / 86400)} 天` : sec >= 3600 ? `每 ${Math.round(sec / 3600)} 小时` : `每 ${Math.round(sec / 60)} 分钟`
}

function wakeupConditionText(w: WakeupRow): string {
  try {
    const c = JSON.parse(w.condition || '{}') as Record<string, unknown>
    if (w.kind === 'time_once' && c.at) return `触发于 ${formatTime(c.at as string)}`
    if (w.kind === 'time_periodic' && c.intervalSeconds) return humanSeconds(Number(c.intervalSeconds))
    if (w.kind === 'field_change' && c.value) return `状态变为「${statusLabel(String(c.value))}」`
    if (w.kind === 'other_issue_status') {
      // 显示项目内序号 + 标题（用户看得懂的），不是数据库 id
      const ref = issues.value.find(i => String(i.id) === String(c.issueId))
      const target = ref ? `#${ref.identifier} ${ref.title}` : `issue #${c.issueId ?? '?'}`
      return `${target} 变为「${statusLabel(String(c.status ?? ''))}」`
    }
    if (w.kind === 'comment' && c.username) return `仅 ${c.username} 的评论`
    return wakeupKindLabel(w.kind)
  } catch {
    return w.condition
  }
}

async function handleAddWakeup() {
  if (!detail.value) return
  addingWakeup.value = true
  try {
    await teamOpsApi.createWakeup(detail.value.issue.projectId, detail.value.issue.id, {
      kind: newWakeup.kind, condition: buildCondition(),
      instruction: newWakeup.instruction.trim() || undefined,
      agentId: newWakeup.agentId || undefined,
    })
    newWakeup.instruction = ''
    newWakeup.at = ''
    await reloadChildrenAndRelations()
    ElMessage.success('唤醒规则已添加')
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '添加失败')
  } finally {
    addingWakeup.value = false
  }
}

async function handleDeleteWakeup(w: WakeupRow) {
  if (!detail.value) return
  try {
    await teamOpsApi.deleteWakeup(detail.value.issue.projectId, detail.value.issue.id, w.id)
    await reloadChildrenAndRelations()
  } catch {
    ElMessage.error('删除失败')
  }
}

const fileInput = ref<HTMLInputElement | null>(null)
const uploading = ref(false)

const columnsVisible = ref(false)
const columnDefs = ref<ColumnDef[]>([])
const newColumn = reactive({ name: '', type: 'text', options: '' })

/** 「a, b」→ JSON 数组字符串（下拉列的 options 后端存 JSON） */
function optionsToJson(raw: string) {
  const items = raw.split(/[,，]/).map(s => s.trim()).filter(Boolean)
  return items.length ? JSON.stringify(items) : undefined
}

let keywordTimer: ReturnType<typeof setTimeout> | null = null
function onKeyword() {
  if (keywordTimer) clearTimeout(keywordTimer)
  keywordTimer = setTimeout(() => loadIssues(), 250)
}

async function loadIssues() {
  if (!projectId.value) {
    issues.value = []
    return
  }
  loading.value = true
  const pid = projectId.value
  try {
    const rows = await issueApi.list(pid, {
      status: filters.status || undefined,
      priority: filters.priority || undefined,
      assigneeId: assigneeFilter.value ?? undefined,
      labelId: filters.labelId || undefined,
      source: filters.source || undefined,
      q: keyword.value.trim() || undefined,
    })
    // 切换项目后到达的过期响应直接丢弃
    if (pid !== projectId.value) return
    issues.value = rows
  } catch {
    if (pid === projectId.value) ElMessage.error('加载 issue 列表失败')
  } finally {
    loading.value = false
  }
}

function resetFilters() {
  filters.status = ''
  filters.priority = ''
  filters.labelId = ''
  filters.source = ''
  assigneeFilter.value = null
  keyword.value = ''
  quick.value = 'all'
  loadIssues()
}

async function loadLabelsAndViews() {
  try {
    if (projectId.value) {
      projectLabels.value = await issueApi.labels(projectId.value)
    }
    savedViews.value = await viewApi.list()
  } catch {
    /* 非关键面板 */
  }
}

/** 换了团队项目：清空筛选重新加载（被缓存的实例回到前台时才会执行，见 useTeamProject） */
function onProjectChange() {
  quick.value = 'all'
  filters.status = ''
  filters.priority = ''
  filters.labelId = ''
  filters.source = ''
  assigneeFilter.value = null
  keyword.value = ''
  detailVisible.value = false
  loadIssues()
  loadLabelsAndViews()
}

/** 首页「我负责的 issue」点过来：落地打开那条的详情 */
function consumeOpenIssue() {
  const id = teamStore.consumeOpenIssue()
  if (id && projectId.value) openDetail({ id, projectId: projectId.value })
}

/** 从缓存回到前台（keep-alive）：接住首页带来的「打开某条 issue」 */
function onFront() {
  consumeOpenIssue()
}
onActivated(onFront)

function issuesOf(status: string) {
  return visibleIssues.value.filter(i => i.status === status)
}

async function openSaveView() {
  saveViewName.value = ''
  saveViewVisible.value = true
}

async function handleSaveView() {
  if (!saveViewName.value.trim()) {
    ElMessage.warning('请输入视图名')
    return
  }
  savingView.value = true
  try {
    await viewApi.create(saveViewName.value.trim(), {
      projectId: projectId.value,
      status: filters.status || null,
      priority: filters.priority || null,
      assigneeId: assigneeFilter.value || null,
      labelId: filters.labelId || null,
      source: filters.source || null,
      q: keyword.value.trim() || null,
    })
    ElMessage.success('视图已保存')
    saveViewVisible.value = false
    await loadLabelsAndViews()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '保存失败')
  } finally {
    savingView.value = false
  }
}

async function applySavedView(view: SavedView) {
  try {
    const f = JSON.parse(view.filters || '{}') as Record<string, string | null>
    if (f.projectId && f.projectId !== projectId.value) {
      if (!teamStore.projects.some(p => p.id === f.projectId)) {
        ElMessage.warning('这个视图对应的项目你已不可见')
        return
      }
      teamStore.setCurrent(f.projectId)
    }
    filters.status = f.status ?? ''
    filters.priority = f.priority ?? ''
    filters.labelId = f.labelId ?? ''
    filters.source = f.source ?? ''
    assigneeFilter.value = f.assigneeId ? String(f.assigneeId) : null
    keyword.value = f.q ?? ''
    await loadIssues()
    ElMessage.success(`已应用视图「${view.name}」`)
  } catch {
    ElMessage.error('视图数据非法')
  }
}

async function handleDeleteView(view: SavedView) {
  try {
    await viewApi.remove(view.id)
    savedViews.value = await viewApi.list()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '删除失败')
  }
}

function openCreate() {
  createForm.title = ''
  createForm.description = ''
  createForm.priority = 'medium'
  createForm.assigneeId = null
  createVisible.value = true
}

async function handleCreate() {
  if (!createForm.title.trim()) {
    ElMessage.warning('请输入标题')
    return
  }
  creating.value = true
  try {
    await issueApi.create(projectId.value, {
      title: createForm.title.trim(),
      description: createForm.description,
      priority: createForm.priority,
      assigneeId: createForm.assigneeId ? Number(createForm.assigneeId) : undefined,
    })
    ElMessage.success('已创建')
    createVisible.value = false
    await loadIssues()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建失败')
  } finally {
    creating.value = false
  }
}

async function openDetail(issue: { id: number | string; projectId: string }) {
  try {
    const d = await issueApi.detail(issue.projectId, Number(issue.id))
    detail.value = d
    statusDraft.value = d.issue.status
    priorityDraft.value = d.issue.priority
    descDraft.value = d.issue.description
    assigneeDraft.value = d.issue.assigneeId != null ? String(d.issue.assigneeId) : null
    detailVisible.value = true
    if (!agents.value.length) agents.value = await agentApi.list().catch(() => [])
    await Promise.all([reloadChildrenAndRelations(), resolveEventNames(d.events)])
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载详情失败')
  }
}

/** 列表里「指派」：打开详情并高亮负责人一栏 */
function openAssign(row: TeamIssue) {
  openDetail(row)
  assignPulse.value = true
  if (assignPulseTimer) clearTimeout(assignPulseTimer)
  assignPulseTimer = setTimeout(() => { assignPulse.value = false }, 2600)
}

/** 详情里改负责人（仅项目负责人/管理员）。 */
async function handleAssign(raw: string | string[] | null) {
  if (!detail.value) return
  const value = Array.isArray(raw) ? raw[0] ?? null : raw
  const pid = detail.value.issue.projectId
  const iid = Number(detail.value.issue.id)
  const before = detail.value.issue.assigneeId != null ? String(detail.value.issue.assigneeId) : null
  if (value === before) return
  try {
    const updated = await issueApi.assign(pid, iid, value ? Number(value) : null)
    assigneeDraft.value = updated.assigneeId != null ? String(updated.assigneeId) : null
    ElMessage.success(value ? `已指派给 ${updated.assigneeName ?? '该成员'}，对方会收到通知` : '已取消指派')
    await openDetail(detail.value.issue)
    await loadIssues()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '指派失败')
    assigneeDraft.value = before
  }
}

async function reloadChildrenAndRelations() {
  if (!detail.value) return
  const pid = detail.value.issue.projectId
  const iid = detail.value.issue.id
  // 各面板互不拖累：一个接口失败不该让其它面板也空掉
  const [c, r, cm, at, wk] = await Promise.allSettled([
    issueApi.children(pid, iid),
    issueApi.relations(pid, iid),
    issueApi.comments(pid, iid),
    issueApi.attachments(pid, iid),
    teamOpsApi.listWakeups(pid, iid),
  ])
  const ok = <T,>(result: PromiseSettledResult<T[]>, fallback: T[]) =>
    result.status === 'fulfilled' ? result.value : fallback
  children.value = ok(c, [])
  relations.value = ok(r, [])
  comments.value = ok(cm, [])
  attachments.value = ok(at, [])
  wakeups.value = ok(wk, [])
}

/** 时间线里指派事件记的是用户 id：按 id 查一次姓名，页面显示「root 指派：未指派 → alice」 */
const peopleNames = reactive(new Map<string, string>())
async function resolveEventNames(events: { kind: string; fromValue: string; toValue: string }[]) {
  const ids = new Set<string>()
  for (const e of events) {
    if (e.kind !== 'assigned') continue
    for (const v of [e.fromValue, e.toValue]) {
      if (v && /^\d+$/.test(v) && !peopleNames.has(v)) ids.add(v)
    }
  }
  await Promise.all([...ids].map(async id => {
    try {
      const hit = (await peopleApi.search(id, 5)).find(p => String(p.id) === id)
      if (hit) peopleNames.set(id, hit.username)
    } catch { /* 查不到就保留 id */ }
  }))
}

/** 点依赖关系里的目标：列表里有就直接打开，没有就用关系里带的标题信息 */
function openRelationTarget(r: IssueRelation) {
  if (!detail.value) return
  const target = issues.value.find(i => String(i.id) === String(r.toId))
  openDetail(target ?? { id: r.toId, projectId: detail.value.issue.projectId })
}

async function handleAddComment() {
  if (!detail.value || !newCommentBody.value.trim()) {
    ElMessage.warning('请输入评论内容')
    return
  }
  addingComment.value = true
  try {
    await issueApi.addComment(detail.value.issue.projectId, detail.value.issue.id, newCommentBody.value.trim())
    newCommentBody.value = ''
    ElMessage.success('评论已发表')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '评论失败')
  } finally {
    addingComment.value = false
  }
}

async function handleDeleteComment(comment: IssueComment) {
  if (!detail.value) return
  try {
    await issueApi.deleteComment(detail.value.issue.projectId, detail.value.issue.id, comment.id)
    ElMessage.success('评论已删除')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '删除失败')
  }
}

function pickFile() {
  fileInput.value?.click()
}

async function handleFileChosen(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || !detail.value) return
  uploading.value = true
  try {
    await issueApi.uploadAttachment(detail.value.issue.projectId, detail.value.issue.id, file)
    ElMessage.success('附件已上传')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '上传失败')
  } finally {
    uploading.value = false
  }
}

function attachmentDownloadUrl(attachment: IssueAttachment) {
  if (!detail.value) return '#'
  return issueApi.attachmentDownloadUrl(detail.value.issue.projectId, detail.value.issue.id, attachment.id)
}

async function handleDeleteAttachment(attachment: IssueAttachment) {
  if (!detail.value) return
  try {
    await issueApi.deleteAttachment(detail.value.issue.projectId, detail.value.issue.id, attachment.id)
    ElMessage.success('附件已删除')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '删除失败')
  }
}

function formatSize(size: number | string) {
  const bytes = Number(size)
  if (!bytes) return '0 B'
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  return (bytes / 1024 / 1024).toFixed(1) + ' MB'
}

async function handleAddSubtask() {
  if (!detail.value || !newSubtaskTitle.value.trim()) {
    ElMessage.warning('请输入子任务标题')
    return
  }
  addingSubtask.value = true
  try {
    await issueApi.create(detail.value.issue.projectId, {
      title: newSubtaskTitle.value.trim(),
      parentId: detail.value.issue.id,
    })
    newSubtaskTitle.value = ''
    ElMessage.success('子任务已创建')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建失败')
  } finally {
    addingSubtask.value = false
  }
}

async function handleAddRelation() {
  if (!detail.value || !newRelationToId.value) {
    ElMessage.warning('请先选择目标 issue')
    return
  }
  addingRelation.value = true
  try {
    await issueApi.addRelation(detail.value.issue.projectId, detail.value.issue.id,
      newRelationToId.value, newRelationKind.value)
    newRelationToId.value = null
    ElMessage.success('依赖已添加')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '添加失败')
  } finally {
    addingRelation.value = false
  }
}

async function handleRemoveRelation(relation: IssueRelation) {
  if (!detail.value) return
  try {
    await issueApi.removeRelation(detail.value.issue.projectId, detail.value.issue.id, relation.id)
    ElMessage.success('依赖已移除')
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '移除失败')
  }
}

function relationLabel(kind: string) {
  return { blocked_by: '阻塞于', duplicates: '重复', related: '相关' }[kind] ?? kind
}

function relationTagType(kind: string): 'danger' | 'warning' | 'info' {
  const map: Record<string, 'danger' | 'warning' | 'info'> = {
    blocked_by: 'danger', duplicates: 'warning', related: 'info'
  }
  return map[kind] ?? 'info'
}

async function handleStatus(value: string) {
  if (!detail.value) return
  try {
    await issueApi.changeStatus(detail.value.issue.projectId, Number(detail.value.issue.id), value, detail.value.issue.revision)
    ElMessage.success('状态已更新')
    await openDetail(detail.value.issue)
    await loadIssues()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '状态更新失败')
  }
}

async function handlePriority(value: string) {
  if (!detail.value) return
  try {
    await issueApi.setPriority(detail.value.issue.projectId, Number(detail.value.issue.id), value)
    await openDetail(detail.value.issue)
    await loadIssues()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '优先级更新失败')
  }
}

async function handleSaveDesc() {
  if (!detail.value) return
  try {
    await issueApi.update(detail.value.issue.projectId, Number(detail.value.issue.id), {
      description: descDraft.value,
      revision: detail.value.issue.revision,
    })
    ElMessage.success('已保存')
    await openDetail(detail.value.issue)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '保存失败')
  }
}

async function openColumns() {
  columnsVisible.value = true
  try {
    columnDefs.value = await issueApi.columns(projectId.value)
  } catch {
    ElMessage.error('加载列定义失败')
  }
}

async function handleCreateColumn() {
  if (!newColumn.name.trim()) {
    ElMessage.warning('请输入列名')
    return
  }
  try {
    await issueApi.createColumn(projectId.value, {
      name: newColumn.name.trim(),
      type: newColumn.type,
      options: newColumn.type === 'select' ? optionsToJson(newColumn.options) : undefined,
    })
    newColumn.name = ''
    newColumn.options = ''
    columnDefs.value = await issueApi.columns(projectId.value)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '添加失败')
  }
}

async function handleDeleteColumn(row: ColumnDef) {
  try {
    await issueApi.deleteColumn(projectId.value, row.id)
    columnDefs.value = await issueApi.columns(projectId.value)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '删除失败')
  }
}

function statusLabel(status: string) {
  return statuses.find(s => s.value === status)?.label ?? status
}

function priorityLabel(priority: string) {
  return PRIORITY.find(p => p.value === priority)?.label ?? priority
}

function statusTagType(status: string): 'success' | 'warning' | 'danger' | 'info' | 'primary' {
  const map: Record<string, 'success' | 'warning' | 'danger' | 'info' | 'primary'> = {
    done: 'success', in_progress: 'primary', in_review: 'warning', backlog: 'info', todo: 'danger'
  }
  return map[status] ?? 'info'
}

function priorityTagType(priority: string): 'success' | 'warning' | 'danger' | 'info' {
  const map: Record<string, 'success' | 'warning' | 'danger' | 'info'> = {
    urgent: 'danger', high: 'warning', medium: 'info', low: 'success'
  }
  return map[priority] ?? 'info'
}

function eventLabel(e: { kind: string; actor: string; fromValue: string; toValue: string }) {
  const kinds: Record<string, string> = {
    created: '创建', status: '状态流转', assigned: '指派', priority: '优先级', labeled: '标签'
  }
  const kind = kinds[e.kind] ?? e.kind
  // 指派事件的值是用户 id（"null" = 未指派）→ 显示姓名；状态流转保留状态码（todo → in_progress）
  const pretty = (v: string) => {
    if (e.kind !== 'assigned') return v
    if (!v || v === 'null') return '未指派'
    return peopleNames.get(v) ?? `成员#${v}`
  }
  const from = e.fromValue ? pretty(e.fromValue) : ''
  const to = e.toValue ? pretty(e.toValue) : ''
  const detailText = from && to ? `：${from} → ${to}` : to ? ` → ${to}` : ''
  return `${e.actor ?? '系统'} ${kind}${detailText}`
}

function formatTime(ts: number | string) {
  if (!ts) return '-'
  return new Date(Number(ts) * 1000).toLocaleString()
}

onMounted(async () => {
  await teamStore.load()
  // 深链：?project= 指定团队项目（书签 / 外部链接；看板「去派发」等站内跳转已改走共享的当前项目，不带参数）
  const q = route.query
  if (typeof q.project === 'string' && teamStore.projects.some(p => p.id === q.project)) {
    teamStore.setCurrent(q.project)
  }
  await loadIssues()
  await loadLabelsAndViews()
  // 项目清单就绪后再接住首页带来的「打开某条 issue」请求
  onFront()
})
</script>

<style scoped>
.loading-block {
  height: 160px;
}

.mb {
  margin-bottom: 12px;
}

.link {
  margin-left: 8px;
}

/* 快速筛选 */
.quick-tabs {
  display: flex;
  gap: 4px;
  margin-bottom: 10px;
  border-bottom: 1px solid var(--color-border);
}

.quick-tab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px 8px;
  border: 0;
  border-bottom: 2px solid transparent;
  margin-bottom: -1px;
  background: transparent;
  font: inherit;
  font-size: var(--fs-14);
  color: var(--color-text-secondary);
  cursor: pointer;
  transition: color var(--dur), border-color var(--dur);
}

.quick-tab:hover {
  color: var(--color-text-primary);
}

.quick-tab.on {
  color: var(--color-accent-hover);
  border-bottom-color: var(--color-accent);
  font-weight: 600;
}

.qt-n {
  min-width: 20px;
  padding: 0 6px;
  border-radius: 9px;
  background: var(--color-surface-2);
  font-size: var(--fs-12);
  line-height: 18px;
  text-align: center;
  color: var(--color-text-muted);
}

.quick-tab.on .qt-n {
  background: var(--color-accent-light);
  color: var(--color-accent-hover);
}

.sub-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 6px;
}

.inline-add {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 8px;
}

.inline-add > .el-input,
.inline-add > .el-select,
.inline-add > .user-picker,
.inline-add > .issue-picker {
  flex: 1;
  min-width: 0;
}

/* 详情：状态/优先级并排 */
.field-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0 16px;
}

.assign-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 4px 6px;
  margin: -4px -6px;
  border-radius: var(--radius-sm);
  transition: background-color 0.3s;
}

.assign-row.pulse {
  background: var(--color-accent-light);
}

.section-hint {
  margin: -8px 0 10px;
  font-size: var(--fs-12);
  line-height: 1.6;
  color: var(--color-text-muted);
}

.wakeup-cond {
  font-size: var(--fs-14);
}

.ellipsis {
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wakeup-form {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 10px;
  padding: 12px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
}

.wakeup-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.assignee {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  vertical-align: middle;
}

.comment-row {
  margin-bottom: 10px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}

.comment-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 4px;
}

.comment-body {
  white-space: pre-wrap;
  word-break: break-word;
}

.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.filter-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 16px;
}

.spring {
  flex: 1;
}

.board {
  display: flex;
  gap: 12px;
  overflow-x: auto;
  padding-bottom: 8px;
}

.board-col {
  flex: 1;
  min-width: 220px;
  background: var(--el-fill-color-lighter, #f5f7fa);
  border-radius: 6px;
  padding: 8px;
}

.board-col-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-weight: 600;
  margin-bottom: 8px;
}

.board-card {
  background: #fff;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  padding: 8px;
  margin-bottom: 8px;
  cursor: pointer;
}

.board-empty {
  padding: 10px 4px;
  text-align: center;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.board-card-title {
  font-size: 13px;
  margin-bottom: 6px;
}

.board-card-meta {
  display: flex;
  align-items: center;
  gap: 8px;
}

@media (max-width: 720px) {
  .field-grid {
    grid-template-columns: 1fr;
  }
}
</style>
