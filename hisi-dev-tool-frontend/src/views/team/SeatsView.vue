<template>
  <div class="seats">
    <TeamPageHeader title="席位与配额"
      description="平台可建账号数量的上限与当前占用。达到上限时建号不会被拦住，但会通过收件箱提醒管理员。" />

    <div class="cards">
      <div class="stat-card">
        <div class="stat-num">{{ status?.used ?? '—' }}<span class="stat-unit">/ {{ status?.limit ?? '—' }}</span></div>
        <div class="stat-label">已用 / 限额</div>
      </div>
      <div class="stat-card" :class="{ warn: status?.atLimit }">
        <div class="stat-num">{{ status?.atLimit ? '已达上限' : '余量充足' }}</div>
        <div class="stat-label">{{ status?.atLimit ? '再建账号会给管理员发提醒，可点「调整限额」调高' : '按现在的节奏不用担心' }}</div>
      </div>
      <el-button v-if="isAdmin" class="adjust" type="primary" plain @click="openEdit">调整限额</el-button>
    </div>

    <el-dialog v-model="editVisible" title="调整席位限额" width="380px">
      <el-form label-position="top" @submit.prevent="save">
        <el-form-item label="最多可建多少个账号">
          <el-input-number v-model="newLimit" :min="1" :max="10000" style="width: 100%" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { teamOpsApi, type SeatStatus } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

const authStore = useAuthStore()
const isAdmin = computed(() => authStore.isAdmin)

const status = ref<SeatStatus | null>(null)
const editVisible = ref(false)
const newLimit = ref(100)

async function load() {
  try {
    status.value = await teamOpsApi.seatStatus()
    newLimit.value = Number(status.value.limit)
  } catch {
    ElMessage.error('加载席位失败（仅管理员）')
  }
}

function openEdit() {
  newLimit.value = Number(status.value?.limit ?? 100)
  editVisible.value = true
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
.cards {
  display: flex;
  align-items: stretch;
  gap: 16px;
  flex-wrap: wrap;
}

.stat-card {
  flex: 1;
  min-width: 220px;
  padding: 20px;
  border: 1px solid var(--color-border, #e5e7eb);
  border-radius: 8px;
  background: var(--color-surface);
}

.stat-card.warn {
  border-color: var(--el-color-warning);
}

.adjust {
  align-self: center;
}

.stat-num {
  font-size: 28px;
  font-weight: 600;
}

.stat-unit {
  font-size: 14px;
  color: var(--color-text-secondary, #8a8f98);
}

.stat-label {
  color: var(--color-text-secondary, #8a8f98);
  font-size: 13px;
  margin-top: 6px;
}
</style>
