<template>
  <div class="skills">
    <TeamPageHeader title="团队技能库"
      description="团队共享的技能（教智能体「怎么做某类事」的方法说明）。在「智能体」页绑定后生效；修改内容后版本自动 +1。">
      <el-button v-if="isAdmin" size="small" type="primary" @click="openCreate">新建技能</el-button>
    </TeamPageHeader>

    <el-alert v-if="!isAdmin" type="info" :closable="false" show-icon class="mb"
      title="你可以查看团队技能；新建、编辑、删除仅管理员可操作。" />

    <el-table :data="rows" v-loading="loading" border stripe>
      <el-table-column prop="name" label="名称" min-width="160" />
      <el-table-column prop="description" label="描述" min-width="220" show-overflow-tooltip />
      <el-table-column label="版本" width="80">
        <template #default="{ row }">v{{ row.version }}</template>
      </el-table-column>
      <el-table-column prop="createdBy" label="创建者" width="120" />
      <el-table-column v-if="isAdmin" label="操作" width="190">
        <template #default="{ row }">
          <el-button size="small" @click="openEdit(row)">编辑内容</el-button>
          <el-button size="small" type="danger" plain @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty :image-size="90" description="团队技能库还是空的">
          <el-button v-if="isAdmin" type="primary" @click="openCreate">新建第一个技能</el-button>
        </el-empty>
      </template>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="editing ? `编辑技能 — ${editing.name}` : '新建技能'" width="560px" :close-on-click-modal="false">
      <el-form label-position="top">
        <el-form-item label="名称">
          <el-input v-model="form.name" :disabled="!!editing" placeholder="如：代码评审清单" autofocus />
        </el-form-item>
        <el-form-item label="描述（一句话说明这个技能干什么）">
          <el-input v-model="form.description" placeholder="给挑技能的人看的说明" />
        </el-form-item>
        <el-form-item label="内容（智能体照着做的方法说明）">
          <el-input v-model="form.content" type="textarea" :rows="8" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="!form.name.trim()" @click="save">
          {{ editing ? '保存（版本 +1）' : '创建' }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type SkillRow } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

const authStore = useAuthStore()
const isAdmin = computed(() => authStore.isAdmin)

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
      await teamOpsApi.createSkill({ name: form.name.trim(), description: form.description, content: form.content })
    }
    ElMessage.success('已保存')
    dialogVisible.value = false
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '保存失败（仅管理员可操作）')
  } finally {
    saving.value = false
  }
}

async function remove(row: SkillRow) {
  try {
    await ElMessageBox.confirm(`删除技能「${row.name}」？绑定了它的智能体将不再带这个技能。`, '删除', { type: 'warning' })
    await teamOpsApi.deleteSkill(row.id)
    await load()
  } catch { /* 取消 */ }
}

onMounted(load)
</script>

<style scoped>
.mb { margin-bottom: 12px; }
</style>
