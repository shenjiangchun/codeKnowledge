<template>
  <div class="webhooks">
    <div class="page-header">
      <h2>CodeHub Webhook</h2>
    </div>
    <el-alert type="info" :closable="false" show-icon class="mb"
      title="MR 创建 → issue 置 in_review（通知决策人）；MR 合并 → issue 置 done（技术债清零）。入站地址：POST /api/team/webhook/codehub/{projectId}，密钥双方一致。" />

    <el-select v-model="projectId" placeholder="选择项目" size="small" style="width: 280px" @change="load">
      <el-option v-for="p in projects" :key="p.id" :value="p.id" :label="p.name" />
    </el-select>
    <el-alert v-if="!projectId" type="info" :closable="false" show-icon class="mb"
      title="Webhook 属于项目：请先在上方选择项目，再配置密钥。" />

    <template v-if="projectId">
      <div class="cfg-card" v-if="config">
        <div><b>入站地址</b>：<code>/api/team/webhook/codehub/{{ projectId }}</code></div>
        <div class="muted">事件：{{ config.events }} · 状态：{{ config.active ? '启用' : '停用' }}</div>
        <div class="cfg-actions">
          <el-button size="small" @click="rotateVisible = true">轮换密钥</el-button>
          <el-button size="small" type="danger" @click="disable">停用</el-button>
        </div>
      </div>
      <div v-else>
        <el-empty description="该项目未配置 webhook" />
        <el-button size="small" type="primary" @click="rotateVisible = true">配置</el-button>
      </div>
    </template>

    <el-dialog v-model="rotateVisible" title="配置 / 轮换密钥" width="420px">
      <el-form label-width="80px">
        <el-form-item label="密钥">
          <el-input v-model="secret" placeholder="至少 8 位，与 CodeHub 侧一致" show-password />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="rotateVisible = false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type WebhookConfig } from '@/api/team-ops'
import { teamApi, type TeamProject } from '@/api/team'

const projects = ref<TeamProject[]>([])
const projectId = ref('')
const config = ref<WebhookConfig | null>(null)
const rotateVisible = ref(false)
const secret = ref('')

async function load() {
  config.value = null
  if (!projectId.value) return
  try {
    const c = await teamOpsApi.webhookConfig(projectId.value)
    config.value = c
  } catch {
    config.value = null
  }
}

async function save() {
  try {
    config.value = await teamOpsApi.upsertWebhook(projectId.value, { secret: secret.value, events: 'merge_request' })
    rotateVisible.value = false
    ElMessage.success('已配置')
  } catch {
    ElMessage.error('配置失败（仅管理员）')
  }
}

async function disable() {
  try {
    await ElMessageBox.confirm('停用后入站 webhook 返回 404，确认？', '停用', { type: 'warning' })
    await teamOpsApi.disableWebhook(projectId.value)
    config.value = null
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
.cfg-card { border: 1px solid var(--color-border, #e5e7eb); border-radius: 8px; padding: 14px 16px; margin-top: 12px; max-width: 640px; }
.cfg-actions { margin-top: 10px; }
.muted { color: var(--color-text-secondary, #8a8f98); font-size: 12px; margin-top: 4px; }
</style>
