<template>
  <div class="plugins">
    <TeamPageHeader title="插件管理"
      description="给智能体扩展能力的插件：在这里安装、启停；到「智能体」页把它绑定到某个智能体后生效，禁用的插件不会被加载。">
      <el-button v-if="isAdmin" size="small" type="primary" @click="openInstall">上传/安装</el-button>
    </TeamPageHeader>

    <el-alert v-if="!isAdmin" type="info" :closable="false" show-icon class="mb"
      title="你可以查看插件清单；安装、启停、删除仅管理员可操作。" />

    <el-table :data="rows" v-loading="loading" border stripe>
      <el-table-column prop="name" label="名称" min-width="160" />
      <el-table-column label="版本" width="80">
        <template #default="{ row }">v{{ row.version }}</template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag size="small" :type="row.enabled ? 'success' : 'danger'">{{ row.enabled ? '启用' : '禁用' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="createdBy" label="创建者" width="120" />
      <el-table-column v-if="isAdmin" label="操作" width="180">
        <template #default="{ row }">
          <el-button size="small" @click="toggle(row)">{{ row.enabled ? '禁用' : '启用' }}</el-button>
          <el-button size="small" type="danger" plain @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty :image-size="90" description="还没有插件">
          <el-button v-if="isAdmin" type="primary" @click="openInstall">安装第一个插件</el-button>
        </el-empty>
      </template>
    </el-table>

    <el-dialog v-model="installVisible" title="安装插件（同名 = 上传新版本）" width="min(520px, 100vw - 32px)">
      <el-form label-position="top">
        <el-form-item label="名称">
          <el-input v-model="form.name" placeholder="插件名" autofocus />
        </el-form-item>
        <el-form-item label="内容">
          <el-input v-model="form.content" type="textarea" :rows="6" placeholder="插件定义内容" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="installVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="!form.name.trim()" @click="save">安装</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type PluginRow } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

const authStore = useAuthStore()
const isAdmin = computed(() => authStore.isAdmin)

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
    await teamOpsApi.installPlugin({ name: form.name.trim(), content: form.content })
    ElMessage.success('已安装。到「智能体」页把它绑定到智能体后生效')
    installVisible.value = false
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '安装失败（仅管理员可操作）')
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
    await ElMessageBox.confirm(`删除插件「${row.name}」？已绑定它的智能体将不再加载。`, '删除', { type: 'warning' })
    await teamOpsApi.deletePlugin(row.id)
    await load()
  } catch { /* 取消 */ }
}

onMounted(load)
</script>

<style scoped>
.mb { margin-bottom: 12px; }
</style>
