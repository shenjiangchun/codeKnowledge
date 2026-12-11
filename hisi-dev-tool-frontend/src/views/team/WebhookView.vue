<template>
  <div class="webhooks">
    <TeamPageHeader title="CodeHub Webhook"
      description="让 CodeHub（GitLab 协议）的合并请求事件联动 issue：MR 创建 → issue 进入评审并通知决策人；MR 合并 → issue 完成。">
      <template #context>
        <TeamProjectSelect />
      </template>
    </TeamPageHeader>

    <div v-if="!ready" v-loading="true" class="loading-block" />

    <NoTeamProject v-else-if="!projectId" />

    <template v-else>
      <el-alert v-if="!isAdmin" type="info" :closable="false" show-icon class="mb"
        title="只有管理员可以配置 Webhook 密钥；你可以查看当前配置。" />

      <div v-if="config" class="cfg-card" data-testid="webhook-config">
        <div class="cfg-row">
          <b>入站地址</b>
          <code class="cfg-code">POST {{ origin }}/api/team/webhook/codehub/{{ projectId }}</code>
          <el-button size="small" text type="primary" @click="copyUrl">复制</el-button>
        </div>
        <div class="cfg-row">
          <b>监听事件</b>
          <span>{{ config.events.split(',').map(eventLabel).join('、') || '—' }}</span>
        </div>
        <div class="cfg-row">
          <b>状态</b>
          <el-tag size="small" :type="config.active ? 'success' : 'info'">{{ config.active ? '启用中' : '已停用' }}</el-tag>
        </div>
        <div v-if="isAdmin" class="cfg-actions">
          <el-button size="small" @click="openRotate">轮换密钥</el-button>
          <el-button size="small" type="danger" plain @click="disable">停用</el-button>
        </div>
      </div>

      <div v-else class="cfg-card cfg-empty" data-testid="webhook-empty">
        <b>这个项目还没有配置 Webhook</b>
        <p class="muted">
          在 CodeHub 项目的 Webhook 设置里填入上面的入站地址（下方点「配置」后会显示），密钥两边保持一致。
          配好之后，MR 标题或分支名里写 <code>#12</code>，事件就会落到第 12 号 issue 上。
        </p>
        <el-button v-if="isAdmin" size="small" type="primary" @click="openRotate">配置</el-button>
      </div>
    </template>

    <el-dialog v-model="rotateVisible" title="配置 / 轮换密钥" width="440px">
      <el-form label-position="top" @submit.prevent="save">
        <el-form-item label="入站地址（填到 CodeHub 的 URL 栏）">
          <el-input :model-value="`${origin}/api/team/webhook/codehub/${projectId}`" readonly>
            <template #append><el-button @click="copyUrl">复制</el-button></template>
          </el-input>
        </el-form-item>
        <el-form-item label="密钥（Secret Token）">
          <el-input v-model="secret" placeholder="至少 8 位，与 CodeHub 侧填的一致" show-password />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="rotateVisible = false">取消</el-button>
        <el-button type="primary" :disabled="secret.length < 8" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type WebhookConfig } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'
import { useTeamProject } from '@/composables/useTeamProject'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'
import TeamProjectSelect from '@/components/team/TeamProjectSelect.vue'
import NoTeamProject from '@/components/team/NoTeamProject.vue'

/** CodeHub Webhook 配置（v7.0 体验补全）：团队项目全站共享；非管理员只读；入站地址可一键复制。 */
const authStore = useAuthStore()
const isAdmin = computed(() => authStore.isAdmin)
const { projectId, ready } = useTeamProject(load)

const config = ref<WebhookConfig | null>(null)
const rotateVisible = ref(false)
const secret = ref('')
const saving = ref(false)
const origin = window.location.origin

async function load() {
  config.value = null
  if (!projectId.value) return
  const pid = projectId.value
  try {
    const c = await teamOpsApi.webhookConfig(pid)
    if (pid === projectId.value) config.value = c
  } catch {
    if (pid === projectId.value) config.value = null
  }
}

function eventLabel(e: string) {
  return ({ 'merge_request': '合并请求', 'push': '推送', 'issue': '议题' } as Record<string, string>)[e] ?? e
}

async function copyUrl() {
  const url = `${window.location.origin}/api/team/webhook/codehub/${projectId.value}`
  try {
    await navigator.clipboard.writeText(url)
    ElMessage.success('入站地址已复制')
  } catch {
    ElMessage.warning('复制失败，请手动选择复制')
  }
}

function openRotate() {
  secret.value = ''
  rotateVisible.value = true
}

async function save() {
  saving.value = true
  try {
    config.value = await teamOpsApi.upsertWebhook(projectId.value, { secret: secret.value, events: 'merge_request' })
    rotateVisible.value = false
    ElMessage.success('已配置，去 CodeHub 侧填入入站地址和密钥即可生效')
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '配置失败（仅管理员）')
  } finally {
    saving.value = false
  }
}

async function disable() {
  try {
    await ElMessageBox.confirm('停用后入站 webhook 返回 404，MR 事件不再联动 issue。确认？', '停用 Webhook', { type: 'warning' })
    await teamOpsApi.disableWebhook(projectId.value)
    config.value = null
    ElMessage.success('已停用')
  } catch { /* 取消 */ }
}
</script>

<style scoped>
.loading-block {
  height: 160px;
}

.mb {
  margin-bottom: 12px;
}

.cfg-card {
  max-width: 680px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  padding: 14px 16px;
  background: var(--color-surface);
}

.cfg-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 0;
}

.cfg-row > b {
  flex: none;
  width: 76px;
  font-weight: 600;
}

.cfg-code {
  padding: 2px 8px;
  border-radius: 4px;
  background: var(--color-surface-2);
  font-family: var(--font-mono);
  font-size: var(--fs-12);
  word-break: break-all;
}

.cfg-actions {
  margin-top: 8px;
  padding-top: 10px;
  border-top: 1px solid var(--color-border);
}

.cfg-empty {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
}

.muted {
  margin: 0;
  color: var(--color-text-secondary, #8a8f98);
  font-size: 12px;
  line-height: 1.6;
}
</style>
