<template>
  <div class="issue-list">
    <div class="page-header">
      <h2>Issues</h2>
      <div class="header-actions">
        <el-select v-model="projectId" style="width: 280px" filterable placeholder="选择项目" @change="reload">
          <el-option v-for="p in projects" :key="p.id" :label="`${p.name} (${p.id.slice(0, 8)}…)`" :value="p.id" />
        </el-select>
        <el-radio-group v-model="viewMode" size="small">
          <el-radio-button value="list">列表</el-radio-button>
          <el-radio-button value="board">看板</el-radio-button>
          <el-radio-button value="table">表格</el-radio-button>
        </el-radio-group>
        <el-button type="primary" :disabled="!projectId" @click="openCreate">新建 Issue</el-button>
        <el-button :disabled="!projectId || !isPrivileged" @click="openColumns">自定义列</el-button>
      </div>
    </div>

    <div class="filter-bar">
      <el-select v-model="filters.status" style="width: 130px" clearable placeholder="状态" @change="loadIssues">
        <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
      <el-select v-model="filters.priority" style="width: 110px" clearable placeholder="优先级" @change="loadIssues">
        <el-option v-for="p in priorities" :key="p" :label="p" :value="p" />
      </el-select>
      <el-select v-model="filters.labelId" style="width: 130px" clearable placeholder="标签" @change="loadIssues">
        <el-option v-for="l in projectLabels" :key="String(l.id)" :label="l.name" :value="String(l.id)" />
      </el-select>
      <el-input v-model="filters.assigneeId" placeholder="负责人 ID" style="width: 110px" clearable @change="loadIssues" />
      <el-input v-model="filters.source" placeholder="来源" style="width: 110px" clearable @change="loadIssues" />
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
    </div>

    <!-- 列表 / 表格 -->
    <el-table v-if="viewMode !== 'board'" :data="issues" v-loading="loading" border stripe>
      <el-table-column prop="identifier" label="#" width="70" />
      <el-table-column prop="title" label="标题" min-width="220">
        <template #default="{ row }">
          <el-link type="primary" @click="openDetail(row)">{{ row.title }}</el-link>
        </template>
      </el-table-column>
      <el-table-column v-if="viewMode === 'table'" prop="description" label="描述" min-width="180" show-overflow-tooltip />
      <el-table-column label="状态" width="130">
        <template #default="{ row }">
          <el-tag :type="statusTagType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="优先级" width="100">
        <template #default="{ row }">
          <el-tag :type="priorityTagType(row.priority)" size="small">{{ row.priority }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="assigneeName" label="负责人" width="110">
        <template #default="{ row }">{{ row.assigneeName ?? '未指派' }}</template>
      </el-table-column>
      <el-table-column label="标签" min-width="140">
        <template #default="{ row }">
          <el-tag v-for="l in row.labels" :key="l" size="small" style="margin-right: 4px">{{ l }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="reporter" label="创建人" width="100" />
      <el-table-column v-if="viewMode === 'table'" label="创建时间" width="160">
        <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
      </el-table-column>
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
            <el-tag :type="priorityTagType(row.priority)" size="small">{{ row.priority }}</el-tag>
            <span class="muted">{{ row.assigneeName ?? '未指派' }}</span>
          </div>
        </div>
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
          <el-input v-model="createForm.description" type="textarea" :rows="3" />
        </el-form-item>
        <el-form-item label="优先级">
          <el-select v-model="createForm.priority" style="width: 100%">
            <el-option v-for="p in priorities" :key="p" :label="p" :value="p" />
          </el-select>
        </el-form-item>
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
          <el-form-item label="状态">
            <el-select v-model="statusDraft" style="width: 200px" @change="handleStatus">
              <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
            </el-select>
          </el-form-item>
          <el-form-item label="优先级（负责人/管理员）">
            <el-select v-model="priorityDraft" style="width: 200px" :disabled="!isPrivileged" @change="handlePriority">
              <el-option v-for="p in priorities" :key="p" :label="p" :value="p" />
            </el-select>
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
        <div style="display: flex; gap: 8px; margin-top: 8px">
          <el-input v-model="newSubtaskTitle" placeholder="子任务标题" />
          <el-button type="primary" plain :loading="addingSubtask" @click="handleAddSubtask">添加</el-button>
        </div>

        <el-divider>依赖关系</el-divider>
        <div v-for="r in relations" :key="r.id" class="sub-row">
          <el-tag :type="relationTagType(r.kind)" size="small">{{ relationLabel(r.kind) }}</el-tag>
          <span>#{{ r.toId }} {{ r.toTitle }}</span>
          <el-tag :type="statusTagType(r.toStatus)" size="small">{{ statusLabel(r.toStatus) }}</el-tag>
          <el-button size="small" type="danger" plain @click="handleRemoveRelation(r)">移除</el-button>
        </div>
        <div style="display: flex; gap: 8px; margin-top: 8px">
          <el-input v-model="newRelationToId" placeholder="目标 issue ID" style="width: 130px" />
          <el-select v-model="newRelationKind" style="width: 120px">
            <el-option label="阻塞于" value="blocked_by" />
            <el-option label="重复" value="duplicates" />
            <el-option label="相关" value="related" />
          </el-select>
          <el-button type="primary" plain :loading="addingRelation" @click="handleAddRelation">添加</el-button>
        </div>

        <el-divider>评论</el-divider>
        <div v-for="c in comments" :key="c.id" class="comment-row">
          <div class="comment-head">
            <b>{{ c.author }}</b>
            <span class="muted">{{ formatTime(c.createdAt) }}<template v-if="c.editedAt"> · 已编辑</template></span>
            <el-button size="small" text type="danger" @click="handleDeleteComment(c)">删除</el-button>
          </div>
          <div class="comment-body">{{ c.body }}</div>
        </div>
        <div style="display: flex; gap: 8px; margin-top: 8px">
          <el-input v-model="newCommentBody" placeholder="评论（Markdown，@用户名 提及）" />
          <el-button type="primary" plain :loading="addingComment" @click="handleAddComment">发表</el-button>
        </div>

        <el-divider>附件</el-divider>
        <div v-for="a in attachments" :key="a.id" class="sub-row">
          <a :href="attachmentDownloadUrl(a)" target="_blank">{{ a.name }}</a>
          <span class="muted">{{ formatSize(a.size) }}</span>
          <el-button size="small" type="danger" text @click="handleDeleteAttachment(a)">删除</el-button>
        </div>
        <div style="display: flex; gap: 8px; margin-top: 8px">
          <input ref="fileInput" type="file" style="display: none" @change="handleFileChosen" />
          <el-button type="primary" plain :loading="uploading" @click="pickFile">上传附件</el-button>
        </div>

        <el-divider>唤醒规则</el-divider>
        <div v-for="w in wakeups" :key="String(w.id)" class="sub-row">
          <el-tag size="small">{{ wakeupKindLabel(w.kind) }}</el-tag>
          <span class="muted">{{ w.condition }} {{ w.active ? '' : '（已关闭）' }}</span>
          <el-button size="small" type="danger" text @click="handleDeleteWakeup(w)">删除</el-button>
        </div>
        <div style="display: flex; gap: 8px; margin-top: 8px">
          <el-select v-model="newWakeup.kind" size="small" style="width: 150px">
            <el-option v-for="k in WAKEUP_KINDS" :key="k.value" :value="k.value" :label="k.label" />
          </el-select>
          <el-input v-model="newWakeup.condition" placeholder="condition JSON（comment 可为 {}）" />
          <el-button type="primary" plain :loading="addingWakeup" @click="handleAddWakeup">添加</el-button>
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
        <el-table-column prop="type" label="类型" width="90" />
        <el-table-column prop="options" label="选项" min-width="140" />
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button size="small" type="danger" plain @click="handleDeleteColumn(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div style="display: flex; gap: 8px; margin-top: 12px">
        <el-input v-model="newColumn.name" placeholder="列名" style="width: 140px" />
        <el-select v-model="newColumn.type" style="width: 110px">
          <el-option label="文本" value="text" />
          <el-option label="下拉" value="select" />
          <el-option label="数字" value="number" />
        </el-select>
        <el-input v-model="newColumn.options" placeholder="选项 JSON（下拉）" style="width: 180px" />
        <el-button type="primary" plain @click="handleCreateColumn">添加</el-button>
      </div>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { issueApi, viewApi, type TeamIssue, type ColumnDef, type IssueRelation, type IssueComment, type IssueAttachment, type TeamLabel, type SavedView } from '@/api/issue'
import { teamApi, type TeamProject } from '@/api/team'
import { teamOpsApi } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()

const authStore = useAuthStore()
const isPrivileged = computed(() => authStore.isAdmin)

const statuses = [
  { value: 'backlog', label: '待规划' },
  { value: 'todo', label: '待办' },
  { value: 'in_progress', label: '进行中' },
  { value: 'in_review', label: '评审中' },
  { value: 'done', label: '已完成' },
]
const priorities = ['low', 'medium', 'high', 'urgent']

const projects = ref<TeamProject[]>([])
const projectId = ref('')
const viewMode = ref<'list' | 'board' | 'table'>('list')
const filters = reactive({ status: '', priority: '', assigneeId: '', labelId: '', source: '' })
const issues = ref<TeamIssue[]>([])
const loading = ref(false)
const projectLabels = ref<TeamLabel[]>([])
const savedViews = ref<SavedView[]>([])
const saveViewVisible = ref(false)
const saveViewName = ref('')
const savingView = ref(false)

const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({ title: '', description: '', priority: 'medium' })

const detailVisible = ref(false)
const detail = ref<{ issue: TeamIssue; properties: unknown[]; events: { id: number | string; actor: string; kind: string; fromValue: string; toValue: string; createdAt: number | string }[] } | null>(null)
const statusDraft = ref('')
const priorityDraft = ref('')
const descDraft = ref('')

const children = ref<TeamIssue[]>([])
const relations = ref<IssueRelation[]>([])
const newSubtaskTitle = ref('')
const addingSubtask = ref(false)
const newRelationToId = ref('')
const newRelationKind = ref('blocked_by')
const addingRelation = ref(false)

const comments = ref<IssueComment[]>([])
const newCommentBody = ref('')
const addingComment = ref(false)
const attachments = ref<IssueAttachment[]>([])

// 唤醒规则（M2.5，issue 详情内维护）
const WAKEUP_KINDS = [
  { value: 'comment', label: '评论' },
  { value: 'time_once', label: '时间·一次性' },
  { value: 'time_periodic', label: '时间·周期' },
  { value: 'field_change', label: '字段变化' },
  { value: 'run_done', label: '运行结束' },
  { value: 'subtasks_done', label: '子任务收齐' },
  { value: 'mr_ci', label: 'MR CI/合并' },
  { value: 'other_issue_status', label: '其它 issue 状态' },
  { value: 'raw_event', label: '原始事件' },
]
const wakeups = ref<{ id: string; kind: string; condition: string; active: boolean; agentId: string | null }[]>([])
const newWakeup = reactive({ kind: 'comment', condition: '{}' })
const addingWakeup = ref(false)

function wakeupKindLabel(kind: string) {
  return WAKEUP_KINDS.find(k => k.value === kind)?.label ?? kind
}

async function handleAddWakeup() {
  if (!detail.value) return
  addingWakeup.value = true
  try {
    await teamOpsApi.createWakeup(detail.value.issue.projectId, detail.value.issue.id, {
      kind: newWakeup.kind, condition: newWakeup.condition,
    })
    newWakeup.condition = '{}'
    await reloadChildrenAndRelations()
    ElMessage.success('唤醒规则已添加')
  } catch {
    ElMessage.error('添加失败（如时间类需 at/intervalSeconds）')
  } finally {
    addingWakeup.value = false
  }
}

async function handleDeleteWakeup(w: { id: string }) {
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

async function loadProjects() {
  projects.value = await teamApi.listProjects()
  const fromQuery = typeof route.query.project === 'string' ? route.query.project : ''
  if (fromQuery && projects.value.some(p => p.id === fromQuery)) {
    projectId.value = fromQuery
  }
  if (!projectId.value && projects.value.length) {
    projectId.value = projects.value[0].id
  }
}

async function reload() {
  await loadProjects()
  await loadIssues()
}

async function loadIssues() {
  if (!projectId.value) return
  loading.value = true
  try {
    issues.value = await issueApi.list(projectId.value, {
      status: filters.status || undefined,
      priority: filters.priority || undefined,
      assigneeId: filters.assigneeId || undefined,
      labelId: filters.labelId || undefined,
      source: filters.source || undefined
    })
  } catch {
    ElMessage.error('加载 issue 列表失败')
  } finally {
    loading.value = false
  }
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

function issuesOf(status: string) {
  return issues.value.filter(i => i.status === status)
}

function openSaveView() {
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
      assigneeId: filters.assigneeId || null,
      labelId: filters.labelId || null,
      source: filters.source || null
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
    const f = JSON.parse(view.filters || '{}')
    if (f.projectId && f.projectId !== projectId.value) {
      projectId.value = f.projectId
      await loadProjects()
    }
    filters.status = f.status ?? ''
    filters.priority = f.priority ?? ''
    filters.assigneeId = f.assigneeId ?? ''
    filters.labelId = f.labelId ?? ''
    filters.source = f.source ?? ''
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
      priority: createForm.priority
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

async function openDetail(issue: TeamIssue) {
  try {
    detail.value = await issueApi.detail(issue.projectId, Number(issue.id))
    statusDraft.value = detail.value.issue.status
    priorityDraft.value = detail.value.issue.priority
    descDraft.value = detail.value.issue.description
    detailVisible.value = true
    await reloadChildrenAndRelations()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载详情失败')
  }
}

async function reloadChildrenAndRelations() {
  if (!detail.value) return
  const pid = detail.value.issue.projectId
  const iid = detail.value.issue.id
  try {
    children.value = await issueApi.children(pid, iid)
    relations.value = await issueApi.relations(pid, iid)
    comments.value = await issueApi.comments(pid, iid)
    attachments.value = await issueApi.attachments(pid, iid)
    wakeups.value = await teamOpsApi.listWakeups(pid, iid)
  } catch {
    /* 面板加载失败不阻塞主详情 */
  }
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
      parentId: detail.value.issue.id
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
  if (!detail.value || !newRelationToId.value.trim()) {
    ElMessage.warning('请输入目标 issue ID')
    return
  }
  addingRelation.value = true
  try {
    await issueApi.addRelation(detail.value.issue.projectId, detail.value.issue.id,
      newRelationToId.value.trim(), newRelationKind.value)
    newRelationToId.value = ''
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
      revision: detail.value.issue.revision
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
      options: newColumn.options || undefined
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
  const detail = e.fromValue && e.toValue ? `：${e.fromValue} → ${e.toValue}` : ''
  return `${e.actor ?? '系统'} ${kind}${detail}`
}

function formatTime(ts: number | string) {
  if (!ts) return '-'
  return new Date(Number(ts) * 1000).toLocaleString()
}

onMounted(async () => {
  await loadProjects()
  await loadIssues()
  await loadLabelsAndViews()
})
</script>

<style scoped>
.issue-list {
  padding: 20px;
}

.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 20px;
}

.page-header h2 {
  margin: 0;
  font-size: 18px;
}

.header-actions {
  display: flex;
  gap: 8px;
  align-items: center;
}

.sub-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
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
  gap: 8px;
  margin-bottom: 16px;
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

.board-card-title {
  font-size: 13px;
  margin-bottom: 6px;
}

.board-card-meta {
  display: flex;
  align-items: center;
  gap: 8px;
}
</style>
