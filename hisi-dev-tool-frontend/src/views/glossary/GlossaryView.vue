<template>
  <div class="glossary-page">
    <div class="page-header">
      <div>
        <h2>术语库</h2>
        <p>配置项目术语对照表，LLM 生成语义描述时将自动遵守术语规范</p>
      </div>
      <el-button v-write type="primary" @click="openCreateDialog">
        <el-icon><Plus /></el-icon>
        新增术语
      </el-button>
    </div>

    <el-card shadow="never">
      <!-- 空状态别对看不到按钮的成员喊「点击新增」（2026-12-16 角色复测） -->
      <el-table :data="terms" v-loading="loading" :empty-text="isAdmin ? '暂无术语，点击「新增术语」添加' : '暂无术语——术语库汇总项目里的领域词汇，由管理员维护，AI 分析会按统一叫法理解项目'" stripe>
        <el-table-column prop="term" label="术语" width="180">
          <template #default="{ row }">
            <el-tag type="success" effect="plain">{{ row.term }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="" width="60" align="center">
          <template #default>
            <el-icon><Right /></el-icon>
          </template>
        </el-table-column>
        <el-table-column prop="synonym" label="同义词" width="180">
          <template #default="{ row }">
            <el-tag type="info" effect="plain">{{ row.synonym }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="context" label="说明" min-width="200" show-overflow-tooltip />
        <el-table-column label="更新时间" width="180">
          <template #default="{ row }">
            {{ formatTime(row.updatedAt || row.createdAt) }}
          </template>
        </el-table-column>
        <el-table-column label="操作" width="140" fixed="right">
          <template #default="{ row }">
            <el-button v-write link type="primary" @click="openEditDialog(row)">编辑</el-button>
            <el-button v-write link type="danger" @click="handleDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog
      v-model="dialogVisible"
      :title="isEdit ? '编辑术语' : '新增术语'"
      width="480px"
      destroy-on-close
    >
      <el-form :model="form" label-width="80px" @submit.prevent="handleSubmit">
        <el-form-item label="术语" required>
          <el-input v-model="form.term" placeholder="标准术语，如：知识图谱" />
        </el-form-item>
        <el-form-item label="同义词" required>
          <el-input v-model="form.synonym" placeholder="LLM 可能使用的同义词，如：KG" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="form.context" placeholder="可选，如适用场景说明" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button v-write type="primary" @click="handleSubmit" :loading="submitting">
          {{ isEdit ? '保存' : '创建' }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Right } from '@element-plus/icons-vue'
import { glossaryApi } from '@/api/glossary'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'
import type { GlossaryTerm } from '@/types/glossary'
import { scopeKeysForPaths } from '@/utils/identityCatalog'

const appStore = useAppStore()
const authStore = useAuthStore()
const isAdmin = computed(() => authStore.isAdmin)
const terms = ref<GlossaryTerm[]>([])
const loading = ref(false)
const dialogVisible = ref(false)
const submitting = ref(false)
const isEdit = ref(false)
const editingId = ref<number | null>(null)

const form = ref({
  term: '',
  synonym: '',
  context: ''
})

function formatTime(epoch?: number): string {
  if (!epoch) return '-'
  return new Date(epoch * 1000).toLocaleString('zh-CN')
}

/** v8：优先用顶栏「在看项目」选中的仓库作用域；未选择时回退到旧的项目目录 */
function activeScopes(): string[] {
  const selected = scopeKeysForPaths(appStore.getSelectedProjectPaths())
  if (selected.length > 0) return selected
  const root = (appStore.projectDir || '').trim()
  return root ? [root] : []
}

async function loadTerms() {
  const scopes = activeScopes()
  if (scopes.length === 0) return

  loading.value = true
  try {
    terms.value = await glossaryApi.list(scopes) as unknown as GlossaryTerm[]
  } catch {
    ElMessage.error('加载术语列表失败')
  } finally {
    loading.value = false
  }
}

function openCreateDialog() {
  isEdit.value = false
  editingId.value = null
  form.value = { term: '', synonym: '', context: '' }
  dialogVisible.value = true
}

function openEditDialog(term: GlossaryTerm) {
  isEdit.value = true
  editingId.value = term.id!
  form.value = {
    term: term.term,
    synonym: term.synonym,
    context: term.context || ''
  }
  dialogVisible.value = true
}

async function handleSubmit() {
  if (!form.value.term.trim() || !form.value.synonym.trim()) {
    ElMessage.warning('术语和同义词不能为空')
    return
  }

  const projectPath = activeScopes()[0]
  if (!projectPath) {
    ElMessage.warning('请先选择项目')
    return
  }

  submitting.value = true
  try {
    const payload: GlossaryTerm = {
      projectPath,
      term: form.value.term.trim(),
      synonym: form.value.synonym.trim(),
      context: form.value.context.trim() || undefined
    }

    if (isEdit.value && editingId.value != null) {
      await glossaryApi.update(editingId.value, payload)
      ElMessage.success('术语已更新')
    } else {
      await glossaryApi.create(payload)
      ElMessage.success('术语已创建')
    }

    dialogVisible.value = false
    await loadTerms()
  } catch {
    ElMessage.error(isEdit.value ? '更新失败' : '创建失败')
  } finally {
    submitting.value = false
  }
}

async function handleDelete(term: GlossaryTerm) {
  try {
    await ElMessageBox.confirm(
      `确定删除术语「${term.term}（${term.synonym}）」？`,
      '删除确认',
      { type: 'warning' }
    )
    await glossaryApi.delete(term.id!)
    ElMessage.success('已删除')
    await loadTerms()
  } catch {
    // user cancelled
  }
}

onMounted(() => {
  loadTerms()
})
</script>

<style scoped>
.glossary-page {
  padding: 24px;
}

.page-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  margin-bottom: 24px;
}

.page-header h2 {
  margin: 0 0 8px 0;
}

.page-header p {
  margin: 0;
  color: var(--el-text-color-regular);
  font-size: 14px;
}
</style>
