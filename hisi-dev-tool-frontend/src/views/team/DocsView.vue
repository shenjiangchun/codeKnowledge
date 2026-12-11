<template>
  <div class="docs">
    <div class="page-header">
      <h2>协作文档</h2>
      <el-select v-model="projectId" placeholder="选择项目" size="small" style="width: 280px" @change="load">
        <el-option v-for="p in projects" :key="p.id" :value="p.id" :label="p.name" />
      </el-select>
      <el-button size="small" type="primary" :disabled="!projectId"
        :title="projectId ? '在当前项目下新建文档' : '请先在左侧选择项目——文档属于某个项目'" @click="openCreate">
        新建文档
      </el-button>
    </div>

    <el-alert v-if="!projectId" type="info" :closable="false" show-icon class="mb"
      title="协作文档属于项目：请先在上方选择项目。" />

    <el-empty v-if="!projectId" description="先选择项目" />
    <template v-else>
      <div class="doc-layout">
        <div class="doc-list">
          <div v-for="d in rows" :key="String(d.id)" class="doc-item"
               :class="{ active: active?.id === d.id }" @click="openDetail(d)">
            <div class="doc-title">{{ d.title }}</div>
            <div class="muted">{{ d.author }} · r{{ d.revision }}</div>
          </div>
          <el-empty v-if="!rows.length" description="暂无文档" />
        </div>
        <div class="doc-detail">
          <template v-if="active">
            <div class="detail-head">
              <el-input v-model="editTitle" size="small" style="max-width: 400px" />
              <span class="muted">revision {{ active.revision }}</span>
              <span class="spring" />
              <el-button size="small" @click="saveEdit">保存</el-button>
              <el-button size="small" type="danger" @click="remove">删除</el-button>
            </div>
            <el-input v-model="editContent" type="textarea" :rows="14" placeholder="Markdown 内容；@#N 引用 issue" />
            <div v-if="refs.length" class="refs">
              <b>引用的 issue：</b>
              <el-tag v-for="r in refs" :key="r.identifier" size="small" class="ref-tag">
                #{{ r.identifier }} {{ r.title }}
              </el-tag>
            </div>
          </template>
          <el-empty v-else description="选择左侧文档" />
        </div>
      </div>
    </template>

    <el-dialog v-model="createVisible" title="新建文档" width="420px">
      <el-form label-width="60px">
        <el-form-item label="标题"><el-input v-model="form.title" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" @click="create">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, reactive } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type DocRow } from '@/api/team-ops'
import { teamApi, type TeamProject } from '@/api/team'

const projects = ref<TeamProject[]>([])
const projectId = ref('')
const rows = ref<DocRow[]>([])
const active = ref<DocRow | null>(null)
const refs = ref<{ identifier: number; issueId: string; title: string }[]>([])
const editTitle = ref('')
const editContent = ref('')
const createVisible = ref(false)
const form = reactive({ title: '' })

async function load() {
  try {
    rows.value = await teamOpsApi.listDocs(projectId.value)
    active.value = null
    refs.value = []
  } catch {
    ElMessage.error('加载文档失败')
  }
}

async function openDetail(d: DocRow) {
  try {
    const detail = await teamOpsApi.docDetail(projectId.value, d.id)
    active.value = detail.doc
    refs.value = detail.references ?? []
    editTitle.value = detail.doc.title
    editContent.value = detail.doc.content
  } catch {
    ElMessage.error('详情加载失败')
  }
}

function openCreate() {
  form.title = ''
  createVisible.value = true
}

async function create() {
  try {
    await teamOpsApi.createDoc(projectId.value, { title: form.title, content: '' })
    createVisible.value = false
    await load()
  } catch {
    ElMessage.error('创建失败')
  }
}

async function saveEdit() {
  if (!active.value) return
  try {
    const updated = await teamOpsApi.updateDoc(projectId.value, String(active.value.id), {
      title: editTitle.value, content: editContent.value, revision: active.value.revision,
    })
    active.value = updated
    await load()
    ElMessage.success('已保存')
  } catch {
    ElMessage.error('保存失败（内容可能已被他人修改，请刷新）')
  }
}

async function remove() {
  if (!active.value) return
  try {
    await ElMessageBox.confirm(`删除文档「${active.value.title}」？`, '删除', { type: 'warning' })
    await teamOpsApi.deleteDoc(projectId.value, String(active.value.id))
    await load()
  } catch { /* 取消 */ }
}

onMounted(async () => {
  try {
    projects.value = await teamApi.listProjects()
  } catch { /* 静默 */ }
})
</script>

<style scoped>
.mb { margin-bottom: 12px; }
.doc-layout { display: flex; gap: 16px; min-height: 420px; }
.doc-list { width: 300px; flex-shrink: 0; border-right: 1px solid var(--color-border, #e5e7eb); padding-right: 12px; }
.doc-item { padding: 10px 8px; border-radius: 6px; cursor: pointer; }
.doc-item:hover { background: var(--color-bg-hover, #f3f4f6); }
.doc-item.active { background: var(--color-bg-active, #eef2ff); }
.doc-title { font-size: 14px; }
.doc-detail { flex: 1; }
.detail-head { display: flex; align-items: center; gap: 10px; margin-bottom: 10px; }
.spring { flex: 1; }
.refs { margin-top: 10px; }
.ref-tag { margin-right: 6px; }
.muted { color: var(--color-text-secondary, #8a8f98); font-size: 12px; }
</style>
