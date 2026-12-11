<template>
  <div class="skills">
    <div class="page-header">
      <h2>团队技能库</h2>
      <el-button size="small" type="primary" @click="openCreate">新建技能</el-button>
    </div>
    <el-alert type="info" :closable="false" show-icon class="mb"
      title="技能经「智能体」页绑定到 agent 后随链上下文生效；内容更新版本自动 +1。写操作仅管理员。" />

    <el-table :data="rows" v-loading="loading">
      <el-table-column prop="name" label="名称" min-width="150" />
      <el-table-column prop="description" label="描述" min-width="200" show-overflow-tooltip />
      <el-table-column label="版本" width="80">
        <template #default="{ row }">v{{ row.version }}</template>
      </el-table-column>
      <el-table-column prop="createdBy" label="创建者" width="110" />
      <el-table-column label="操作" width="200">
        <template #default="{ row }">
          <el-button size="small" @click="openEdit(row)">编辑内容</el-button>
          <el-button size="small" type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="editing ? '编辑技能' : '新建技能'" width="560px">
      <el-form label-width="70px">
        <el-form-item label="名称"><el-input v-model="form.name" :disabled="!!editing" /></el-form-item>
        <el-form-item label="描述"><el-input v-model="form.description" /></el-form-item>
        <el-form-item label="内容">
          <el-input v-model="form.content" type="textarea" :rows="6" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">{{ editing ? '保存（版本+1）' : '创建' }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, reactive } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type SkillRow } from '@/api/team-ops'

const rows = ref<SkillRow[]>([])
const loading = ref(false)
const dialogVisible = ref(false)
const saving = ref(false)
const editing = ref<SkillRow | null>(null)
const form = reactive({ name: '', description: '', content: '' })

async function load() {
  loading.value = true
  try {
    rows.value = await teamOpsApi.listSkills()
  } catch {
    ElMessage.error('加载失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editing.value = null
  form.name = ''
  form.description = ''
  form.content = ''
  dialogVisible.value = true
}

function openEdit(row: SkillRow) {
  editing.value = row
  form.name = row.name
  form.description = row.description ?? ''
  form.content = row.content ?? ''
  dialogVisible.value = true
}

async function save() {
  saving.value = true
  try {
    if (editing.value) {
      await teamOpsApi.updateSkill(editing.value.id, { description: form.description, content: form.content })
    } else {
      await teamOpsApi.createSkill({ name: form.name, description: form.description, content: form.content })
    }
    ElMessage.success('已保存')
    dialogVisible.value = false
    await load()
  } catch {
    ElMessage.error('保存失败（仅管理员可操作）')
  } finally {
    saving.value = false
  }
}

async function remove(row: SkillRow) {
  try {
    await ElMessageBox.confirm(`删除技能「${row.name}」？`, '删除', { type: 'warning' })
    await teamOpsApi.deleteSkill(row.id)
    await load()
  } catch { /* 取消 */ }
}

onMounted(load)
</script>

<style scoped>
.mb { margin-bottom: 12px; }
</style>
