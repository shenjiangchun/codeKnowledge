<script setup lang="ts">
import { reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { teamApi, type TeamProject } from '@/api/team'

/**
 * 新建团队项目的快捷对话框（侧栏切换器 / 无项目引导页共用）。
 * 用法：ref 拿到组件后调 open()；创建成功后切到新项目并抛出 created。
 */
const emit = defineEmits<{ (e: 'created', project: TeamProject): void }>()

const visible = ref(false)
const creating = ref(false)
const form = reactive({ name: '', visibility: 'PRIVATE' as 'PRIVATE' | 'TEAM' })

function open() {
  form.name = ''
  form.visibility = 'PRIVATE'
  visible.value = true
}

async function handleCreate() {
  if (!form.name.trim()) {
    ElMessage.warning('请输入项目名称')
    return
  }
  creating.value = true
  try {
    const created = await teamApi.createProject({ name: form.name.trim(), visibility: form.visibility })
    visible.value = false
    emit('created', created)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建失败')
  } finally {
    creating.value = false
  }
}

defineExpose({ open })
</script>

<template>
  <el-dialog v-model="visible" title="新建团队项目" width="440px" append-to-body :close-on-click-modal="false">
    <el-form label-position="top" @submit.prevent="handleCreate">
      <el-form-item label="项目名称">
        <el-input v-model="form.name" placeholder="如：交易系统" autofocus @keyup.enter="handleCreate" />
      </el-form-item>
      <el-form-item label="谁能看到它">
        <el-radio-group v-model="form.visibility">
          <el-radio value="PRIVATE">仅成员（推荐）</el-radio>
          <el-radio value="TEAM">全体登录成员</el-radio>
        </el-radio-group>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="creating" @click="handleCreate">创建</el-button>
    </template>
  </el-dialog>
</template>
