<template>
  <div class="runtimes">
    <div class="page-header">
      <h2>运行时管理</h2>
      <el-button size="small" @click="guideVisible = true">注册指引</el-button>
    </div>

    <el-alert v-if="!isAdmin" type="info" :closable="false" show-icon
      title="仅管理员可轮换/吊销运行时令牌；成员运行时由本机启动器自行注册" class="mb" />

    <el-table :data="rows" v-loading="loading" size="default">
      <el-table-column prop="name" label="名称" min-width="150" />
      <el-table-column prop="owner" label="归属" width="120" />
      <el-table-column label="位置" width="100">
        <template #default="{ row }">
          <el-tag size="small" :type="row.location === 'platform' ? 'warning' : row.location === 'remote' ? 'success' : 'info'">
            {{ locationLabel(row.location) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag size="small" :type="row.status === 'ONLINE' ? 'success' : 'danger'">{{ row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="version" label="版本" width="90" />
      <el-table-column label="心跳" width="160">
        <template #default="{ row }">{{ row.lastSeenAt ? formatTime(row.lastSeenAt) : '—' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="180" v-if="isAdmin">
        <template #default="{ row }">
          <el-button size="small" @click="rotate(row)" :loading="busyId === String(row.id)">轮换令牌</el-button>
          <el-button size="small" type="danger" @click="revoke(row)">吊销</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="guideVisible" title="成员机运行时注册指引" width="640px">
      <p>远端成员把下面的启动器脚本复制到本机运行即可注册（15s 心跳常驻，协议复用本地运行时）：</p>
      <pre class="guide-pre">{{ guideText }}</pre>
      <p class="muted">脚本中的 SERVER 换成平台地址（反代需透传 X-Forwarded-For）、TOKEN 换成邀请链接激活后个人令牌；注册后在此列表出现，即可在「智能体」页把 agent 的执行位置绑定到它。</p>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, computed } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type RuntimeRow } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'

const authStore = useAuthStore()
const isAdmin = computed(() => authStore.isAdmin)
const rows = ref<RuntimeRow[]>([])
const loading = ref(false)
const busyId = ref('')
const guideVisible = ref(false)

const guideText = `# 成员机运行时启动器（node 18+）
const SERVER = 'http://<平台地址>:8080'
const TOKEN = '<个人令牌>'
setInterval(() => fetch(SERVER + '/api/v1/runtime/register', {
  method: 'POST',
  headers: { 'Content-Type': 'application/json', 'protocol-version': '1', 'X-Scope-Token': TOKEN },
  body: JSON.stringify({ owner: '<账号名>', name: 'my-runtime', version: '1.0', location: 'local' }),
}).then(r => r.json()).then(j => console.log('registered', j.data?.runtimeId)), 15000)`

function locationLabel(loc: string) {
  return { platform: '平台内置', remote: '远程', local: '本机' }[loc] ?? loc
}

function formatTime(ts: string | number) {
  return new Date(Number(ts) * 1000).toLocaleString('zh-CN')
}

async function load() {
  loading.value = true
  try {
    rows.value = await teamOpsApi.listRuntimes()
  } catch {
    ElMessage.error('加载运行时失败')
  } finally {
    loading.value = false
  }
}

async function rotate(row: RuntimeRow) {
  busyId.value = String(row.id)
  try {
    const res = await teamOpsApi.rotateRuntimeToken(row.id)
    ElMessageBox.alert('新令牌（仅此一次可见，请复制给该运行时）：\n' + res.token, '令牌已轮换')
    await load()
  } catch {
    ElMessage.error('轮换失败')
  } finally {
    busyId.value = ''
  }
}

async function revoke(row: RuntimeRow) {
  try {
    await ElMessageBox.confirm(`吊销后「${row.name}」所有请求 401，需重新注册。确认？`, '吊销令牌', { type: 'warning' })
    await teamOpsApi.revokeRuntimeToken(row.id)
    ElMessage.success('已吊销')
    await load()
  } catch { /* 取消或失败 */ }
}

onMounted(load)
</script>

<style scoped>
.mb { margin-bottom: 12px; }
.guide-pre {
  background: var(--color-code-bg, #f6f8fa);
  padding: 12px;
  border-radius: 6px;
  font-size: 12px;
  overflow-x: auto;
  white-space: pre;
}
.muted { color: var(--color-text-secondary, #8a8f98); font-size: 12px; }
</style>
