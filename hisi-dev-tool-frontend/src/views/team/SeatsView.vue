<template>
  <div class="seats">
    <div class="page-header">
      <h2>席位与配额</h2>
      <el-button size="small" type="primary" @click="editVisible = true">调整限额</el-button>
    </div>

    <div class="cards">
      <div class="stat-card">
        <div class="stat-num">{{ status?.used ?? '—' }}<span class="stat-unit">/ {{ status?.limit ?? '—' }}</span></div>
        <div class="stat-label">已用 / 限额</div>
      </div>
      <div class="stat-card" :class="{ warn: status?.atLimit }">
        <div class="stat-num">{{ status?.atLimit ? '已达上限' : '余量充足' }}</div>
        <div class="stat-label">达上限时建号不阻断，自动收件箱提醒 root</div>
      </div>
    </div>

    <el-dialog v-model="editVisible" title="调整席位限额" width="380px">
      <el-form label-width="80px">
        <el-form-item label="限额"><el-input-number v-model="newLimit" :min="1" :max="10000" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { teamOpsApi, type SeatStatus } from '@/api/team-ops'

const status = ref<SeatStatus | null>(null)
const editVisible = ref(false)
const newLimit = ref(100)

async function load() {
  try {
    status.value = await teamOpsApi.seatStatus()
    newLimit.value = status.value.limit
  } catch {
    ElMessage.error('加载席位失败（仅管理员）')
  }
}

async function save() {
  try {
    status.value = await teamOpsApi.setSeatLimit(newLimit.value)
    editVisible.value = false
    ElMessage.success('已调整')
  } catch {
    ElMessage.error('调整失败（仅管理员）')
  }
}

onMounted(load)
</script>

<style scoped>
.cards { display: flex; gap: 16px; }
.stat-card { flex: 1; min-width: 220px; padding: 20px; border: 1px solid var(--color-border, #e5e7eb); border-radius: 8px; }
.stat-card.warn { border-color: var(--el-color-warning); }
.stat-num { font-size: 28px; font-weight: 600; }
.stat-unit { font-size: 14px; color: var(--color-text-secondary, #8a8f98); }
.stat-label { color: var(--color-text-secondary, #8a8f98); font-size: 13px; margin-top: 6px; }
</style>
