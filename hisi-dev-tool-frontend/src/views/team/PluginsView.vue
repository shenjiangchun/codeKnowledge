<template>
  <div class="plugins">
    <div class="page-header">
      <h2>插件管理</h2>
      <el-button size="small" type="primary" @click="openInstall">上传/安装</el-button>
    </div>
    <el-alert type="info" :closable="false" show-icon class="mb"
      title="插件经「智能体」页绑定到 agent 后随链加载；禁用即不加载。写操作仅管理员。" />

    <el-table :data="rows" v-loading="loading">
      <el-table-column prop="name" label="名称" min-width="140" />
      <el-table-column prop="version" label="版本" width="80">
        <template #default="{ row }">v{{ row.version }}</template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag size="small" :type="row.enabled ? 'success' : 'danger'">{{ row.enabled ? '启用' : '禁用' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="createdBy" label="创建者" width="110" />
      <el-table-column label="操作" width="240">
        <template #default="{ row }">
          <el-button size="small" @click="toggle(row)">{{ row.enabled ? '禁用' : '启用' }}</el-button>
          <el-button size="small" type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="installVisible" title="安装插件（同名 = 新版本）" width="520px">
      <el-form label-width="80px">
        <el-form-item label="名称"><el-input v-model="form.name" /></el-form-item>
        <el-form-item label="内容">
          <el-input v-model="form.content" type="textarea" :rows="5" placeholder="插件定义内容" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="installVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">安装</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, reactive } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type PluginRow } from '@/api/team-ops'

const rows = ref<PluginRow[]>([])
const loading = ref(false)
const installVisible = ref(false)
const saving = ref(false)
const form = reactive({ name: '', content: '' })

async function load() {
  loading.value = true
  try {
    rows.value = await teamOpsApi.listPlugins()
  } catch {
    ElMessage.error('加载失败')
  } finally {
    loading.value = false
  }
}

function openInstall() {
  form.name = ''
  form.content = ''
  installVisible.value = true
}

async function save() {
  saving.value = true
  try {
    await teamOpsApi.installPlugin({ name: form.name, content: form.content })
    ElMessage.success('已安装')
    installVisible.value = false
    await load()
  } catch {
    ElMessage.error('安装失败（仅管理员可操作）')
  } finally {
    saving.value = false
  }
}

async function toggle(row: PluginRow) {
  try {
    if (row.enabled) await teamOpsApi.disablePlugin(row.id)
    else await teamOpsApi.enablePlugin(row.id)
    await load()
  } catch {
    ElMessage.error('操作失败')
  }
}

async function remove(row: PluginRow) {
  try {
    await ElMessageBox.confirm(`删除插件「${row.name}」？`, '删除', { type: 'warning' })
    await teamOpsApi.deletePlugin(row.id)
    await load()
  } catch { /* 取消 */ }
}

onMounted(load)
</script>

<style scoped>
.mb { margin-bottom: 12px; }
</style>
