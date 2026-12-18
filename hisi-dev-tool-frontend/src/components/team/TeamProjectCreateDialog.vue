<script setup lang="ts">
import { reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { teamApi, type TeamProject, type TeamProjectPayload } from '@/api/team'
import { notifyApiError } from '@/api/apiError'

/**
 * 新建团队项目的快捷对话框（侧栏切换器 / 无项目引导页 / 首页上手清单共用）。
 * 用法：ref 拿到组件后调 open()；创建成功后抛出 created（带新项目）。
 * 代码仓库 / 代码目录 / 默认分支可以先不填，之后在「团队项目」页编辑（P28）。
 */
const emit = defineEmits<{ (e: 'created', project: TeamProject): void }>()

const visible = ref(false)
const creating = ref(false)
const form = reactive<TeamProjectPayload>({
  name: '', visibility: 'PRIVATE', codehubUrl: '', canonicalRoot: '', gitBranchDefault: '',
})

/** 代码目录先收起来：第一次建项目的人只需要填名字 */
const showCode = ref(false)

function open() {
  Object.assign(form, { name: '', visibility: 'PRIVATE', codehubUrl: '', canonicalRoot: '', gitBranchDefault: '' })
  showCode.value = false
  visible.value = true
}

async function handleCreate() {
  const name = form.name.trim()
  if (!name) {
    ElMessage.warning('请输入项目名称')
    return
  }
  creating.value = true
  try {
    const created = await teamApi.createProject({
      name,
      visibility: form.visibility,
      codehubUrl: (form.codehubUrl ?? '').trim() || undefined,
      canonicalRoot: (form.canonicalRoot ?? '').trim() || undefined,
      gitBranchDefault: (form.gitBranchDefault ?? '').trim() || undefined,
    })
    visible.value = false
    emit('created', created)
  } catch (err: unknown) {
    notifyApiError(err, '创建失败')
  } finally {
    creating.value = false
  }
}

defineExpose({ open })
</script>

<template>
  <el-dialog v-model="visible" title="新建团队项目" width="min(440px, 100vw - 32px)" append-to-body :close-on-click-modal="false">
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
      <el-form-item>
        <el-button text size="small" type="primary" @click="showCode = !showCode">
          {{ showCode ? '收起代码位置' : '现在就登记代码目录（可选）' }}
        </el-button>
      </el-form-item>
      <template v-if="showCode">
        <el-form-item label="代码仓库地址">
          <el-input v-model="form.codehubUrl" placeholder="如：https://codehub.xxx.com/group/repo.git" />
        </el-form-item>
        <el-form-item label="代码目录（服务器上的本机路径）">
          <el-input v-model="form.canonicalRoot" placeholder="如：/data/repos/trade-system" />
          <p class="form-hint">智能体在这里干活，需要是 git 仓库。不登记的话智能体接不了活。</p>
        </el-form-item>
        <el-form-item label="默认分支">
          <el-input v-model="form.gitBranchDefault" placeholder="留空 = master" />
        </el-form-item>
      </template>
    </el-form>
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="creating" @click="handleCreate">创建</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.form-hint {
  margin: 6px 0 0;
  font-size: var(--fs-12);
  line-height: 1.6;
  color: var(--color-text-muted);
}
</style>
