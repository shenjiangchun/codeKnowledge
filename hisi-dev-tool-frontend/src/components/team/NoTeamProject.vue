<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { FolderOpened } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'
import { useTeamStore } from '@/stores/team'
import TeamProjectCreateDialog from './TeamProjectCreateDialog.vue'

/**
 * 「当前没有团队项目」的引导态（v7.0 体验补全）。
 * 过去团队页在没有项目时只是一个空白页 + 一个置灰按钮；这里把三件事说清楚：
 * 团队项目是什么、和顶栏的分析项目有什么区别、下一步点哪里。
 */
const router = useRouter()
const authStore = useAuthStore()
const teamStore = useTeamStore()

const createRef = ref<InstanceType<typeof TeamProjectCreateDialog> | null>(null)
const hasProjects = computed(() => teamStore.hasProjects)

function openCreate() {
  createRef.value?.open()
}

/** 新建成功：刷新清单（store 已在切换器逻辑之外，这里手动切到新项目）并提示下一步 */
async function onCreated(project: { id: string; name: string }) {
  await teamStore.refresh()
  teamStore.setCurrent(project.id)
  ElMessage.success(`团队项目「${project.name}」已创建，下一步：在「团队项目」页把成员加进来`)
}
</script>

<template>
  <div class="ngp" data-testid="no-team-project">
    <span class="ngp-ico" aria-hidden="true"><el-icon><FolderOpened /></el-icon></span>
    <h3>{{ hasProjects ? '先选择一个团队项目' : '先建一个团队项目' }}</h3>
    <p class="ngp-lead">
      团队项目用来管人、issue 和协作（小队、文档、Webhook 都挂在它下面）。
      它和顶栏的「分析项目」不是一回事——分析项目指要分析的代码仓库。
    </p>
    <div class="ngp-actions">
      <el-button v-if="authStore.isAdmin" type="primary" @click="openCreate">
        {{ hasProjects ? '新建团队项目' : '新建第一个团队项目' }}
      </el-button>
      <el-button @click="router.push('/admin/projects')">
        {{ hasProjects ? '去团队项目列表选择 / 申请加入' : '查看团队项目' }}
      </el-button>
      <el-button v-if="!authStore.isAdmin" @click="router.push('/team/inbox')">先看看收件箱</el-button>
    </div>
    <p v-if="!authStore.isAdmin" class="ngp-note">
      没有可加入的项目？请项目负责人或管理员在「团队项目 → 成员管理」把你加进项目，或把团队项目设为全员可见。
    </p>
    <p v-else class="ngp-note">建完项目后：到「团队项目」页把成员加进来，再到「智能体」配置干活的人手。</p>
  </div>
  <TeamProjectCreateDialog ref="createRef" @created="onCreated" />
</template>

<style scoped>
.ngp {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  max-width: 560px;
  margin: 56px auto 0;
  padding: 32px 24px;
  border: 1px dashed var(--color-border-strong);
  border-radius: var(--radius-md);
  background: var(--color-surface);
}

.ngp-ico {
  display: grid;
  place-items: center;
  width: 48px;
  height: 48px;
  border-radius: 12px;
  background: var(--color-accent-light);
  color: var(--color-accent-hover);
  font-size: 24px;
}

.ngp h3 {
  margin: 16px 0 0;
  font-size: var(--fs-17);
}

.ngp-lead {
  margin: 8px 0 0;
  font-size: var(--fs-14);
  line-height: 1.6;
  color: var(--color-text-secondary);
}

.ngp-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 8px;
  margin-top: 20px;
}

.ngp-actions .el-button + .el-button {
  margin-left: 0;
}

.ngp-note {
  margin: 16px 0 0;
  font-size: var(--fs-12);
  line-height: 1.6;
  color: var(--color-text-muted);
}
</style>
