<template>
  <div class="agents">
    <TeamPageHeader title="智能体"
      description="智能体 = 模型 + 指令 + 技能 + 执行位置。issue 被唤醒或派发时，由它（在绑定的运行时上）去干活。">
      <el-button type="primary" data-testid="agent-create" @click="openCreate">新建 Agent</el-button>
    </TeamPageHeader>

    <el-table :data="agents" v-loading="loading" border stripe>
      <el-table-column prop="name" label="名称" min-width="150" />
      <el-table-column prop="owner" label="所有者" width="120" />
      <el-table-column label="模型" width="140">
        <template #default="{ row }">{{ row.model || '默认' }}</template>
      </el-table-column>
      <el-table-column label="执行位置" width="150">
        <template #default="{ row }">
          <span class="rt">
            <el-icon><Monitor /></el-icon>{{ runtimeName(row.runtimeId) }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="技能" min-width="160">
        <template #default="{ row }">
          <template v-if="skillNamesOf(row).length">
            <el-tag v-for="s in skillNamesOf(row)" :key="s" size="small" effect="plain" class="tag">{{ s }}</el-tag>
          </template>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="可见性" width="100">
        <template #default="{ row }">
          <el-tag size="small" :type="accessTag(row.access)">{{ accessLabel(row.access) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="指令" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">{{ row.instructions || '—' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="170" fixed="right">
        <template #default="{ row }">
          <template v-if="canEdit(row)">
            <el-button size="small" @click="openEdit(row)">编辑</el-button>
            <el-button size="small" type="danger" plain @click="handleDelete(row)">删除</el-button>
          </template>
          <span v-else class="muted" title="只有所有者和管理员可以修改">只读</span>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty :image-size="90" description="还没有智能体">
          <el-button type="primary" @click="openCreate">新建第一个 Agent</el-button>
        </el-empty>
      </template>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="editing ? `编辑 Agent — ${editing.name}` : '新建 Agent'" width="560px" :close-on-click-modal="false">
      <el-form label-position="top">
        <div class="field-grid">
          <el-form-item label="名称">
            <el-input v-model="form.name" placeholder="agent 名称" autofocus />
          </el-form-item>
          <el-form-item label="模型">
            <el-input v-model="form.model" placeholder="留空用平台默认" />
          </el-form-item>
        </div>
        <el-form-item label="指令（告诉它是什么角色、怎么做事）">
          <el-input v-model="form.instructions" type="textarea" :rows="4" placeholder="系统指令" />
        </el-form-item>
        <el-form-item label="执行位置（运行时）">
          <el-select v-model="form.runtimeId" clearable placeholder="不选 = 平台内置运行时" style="width: 100%">
            <el-option v-for="r in runtimes" :key="String(r.id)" :value="String(r.id)"
              :label="`${r.name}（${r.owner} · ${r.status === 'ONLINE' ? '在线' : '离线'} · ${locationLabel(r.location)}）`" />
          </el-select>
        </el-form-item>
        <el-form-item label="技能绑定">
          <el-select ref="skillSelect" v-model="form.skillNames" multiple filterable :reserve-keyword="false"
            placeholder="可选多个团队技能（在「知识与技能 → 团队技能库」维护）" style="width: 100%"
            @change="collapseAfterPick(skillSelect)">
            <el-option v-for="s in skills" :key="String(s.id)" :value="s.name" :label="`${s.name} v${s.version}`" />
          </el-select>
        </el-form-item>
        <el-form-item label="插件绑定">
          <el-select ref="pluginSelect" v-model="form.pluginNames" multiple filterable :reserve-keyword="false"
            placeholder="可选多个插件（禁用的不加载）" style="width: 100%"
            @change="collapseAfterPick(pluginSelect)">
            <el-option v-for="p in plugins" :key="String(p.id)" :value="p.name"
              :label="`${p.name} v${p.version}${p.enabled ? '' : '（已禁用）'}`" :disabled="!p.enabled" />
          </el-select>
        </el-form-item>
        <div class="field-grid">
          <el-form-item label="可见性">
            <el-radio-group v-model="form.access">
              <el-radio value="OWNER">仅本人</el-radio>
              <el-radio value="PROJECT">项目内</el-radio>
              <el-radio value="TEAM">全团队</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="并发上限">
            <el-input-number v-model="form.maxConcurrent" :min="1" :max="16" />
          </el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="!form.name.trim()" @click="handleSave">
          {{ editing ? '保存' : '创建' }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { nextTick, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox, type SelectInstance } from 'element-plus'
import { Monitor } from '@element-plus/icons-vue'
import { agentApi, type AgentItem } from '@/api/agent'
import { teamOpsApi, type PluginRow, type RuntimeRow, type SkillRow } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'
import { collapseSelect } from '@/utils/select'
import { useCreateHandoff } from '@/composables/useShell'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'

/**
 * 智能体（v7.0 体验补全）：
 * - 原来只能新建不能改：补上「编辑」（指令/模型/执行位置/技能/插件都能改）
 * - 新建时选的插件此前被后端忽略：改为创建后立即绑定插件名单
 * - 列表显示执行位置与技能；非所有者只读并说明原因
 */
const authStore = useAuthStore()

const agents = ref<AgentItem[]>([])
const runtimes = ref<RuntimeRow[]>([])
const skills = ref<SkillRow[]>([])
const plugins = ref<PluginRow[]>([])
const loading = ref(false)
const dialogVisible = ref(false)
const saving = ref(false)
const editing = ref<AgentItem | null>(null)
const skillSelect = ref<SelectInstance>()
const pluginSelect = ref<SelectInstance>()
const form = reactive({
  name: '', instructions: '', model: '', access: 'OWNER', maxConcurrent: 1,
  runtimeId: '' as string, skillNames: [] as string[], pluginNames: [] as string[],
})

/** 技能 / 插件是多选：每选一项就收起下拉（和成员选择器一致），候选多时下拉层不会盖住底部的「创建」 */
function collapseAfterPick(select: SelectInstance | undefined) {
  nextTick(() => collapseSelect(select))
}

useCreateHandoff('/team/agents', openCreate)

async function load() {
  loading.value = true
  try {
    agents.value = await agentApi.list()
  } catch {
    ElMessage.error('加载 agent 列表失败')
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  try {
    const [r, s, p] = await Promise.all([
      teamOpsApi.listRuntimes(), teamOpsApi.listSkills(), teamOpsApi.listPlugins(),
    ])
    runtimes.value = r
    skills.value = s
    plugins.value = p
  } catch {
    /* 选项加载失败不阻塞表单 */
  }
}

function resetForm() {
  form.name = ''
  form.instructions = ''
  form.model = ''
  form.access = 'OWNER'
  form.maxConcurrent = 1
  form.runtimeId = ''
  form.skillNames = []
  form.pluginNames = []
}

function openCreate() {
  editing.value = null
  resetForm()
  loadOptions()
  dialogVisible.value = true
}

/** skills 列里存的是 JSON 数组字符串 */
function skillNamesOf(row: AgentItem): string[] {
  try {
    const v = JSON.parse(row.skills || '[]')
    return Array.isArray(v) ? v.map(String) : []
  } catch {
    return []
  }
}

function canEdit(row: AgentItem) {
  return authStore.isAdmin || row.owner === authStore.username
}

async function openEdit(row: AgentItem) {
  editing.value = row
  form.name = row.name
  form.instructions = row.instructions ?? ''
  form.model = row.model ?? ''
  form.access = row.access
  form.maxConcurrent = Number(row.maxConcurrent) || 1
  form.runtimeId = row.runtimeId != null ? String(row.runtimeId) : ''
  form.skillNames = skillNamesOf(row)
  form.pluginNames = []
  loadOptions()
  dialogVisible.value = true
  form.pluginNames = await agentApi.plugins(row.id).catch(() => [] as string[])
}

async function handleSave() {
  if (!form.name.trim()) {
    ElMessage.warning('请输入名称')
    return
  }
  saving.value = true
  try {
    if (editing.value) {
      // runtimeId 传空串 = 改回平台内置运行时（后端约定）
      const updated = await agentApi.update(editing.value.id, {
        name: form.name.trim(),
        instructions: form.instructions || null,
        model: form.model || null,
        access: form.access,
        maxConcurrent: form.maxConcurrent,
        skills: form.skillNames,
        runtimeId: form.runtimeId,
      })
      await agentApi.setPlugins(updated.id, form.pluginNames)
      ElMessage.success('已保存')
    } else {
      const created = await agentApi.create({
        name: form.name.trim(),
        instructions: form.instructions || undefined,
        model: form.model || undefined,
        access: form.access,
        maxConcurrent: form.maxConcurrent,
        runtimeId: form.runtimeId || undefined,
        skills: form.skillNames,
      })
      if (form.pluginNames.length) {
        await agentApi.setPlugins(created.id, form.pluginNames)
      }
      ElMessage.success('已创建。接下来可以建一个 issue 并指派给它')
    }
    dialogVisible.value = false
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '保存失败')
  } finally {
    saving.value = false
  }
}

async function handleDelete(agent: AgentItem) {
  try {
    await ElMessageBox.confirm(`删除 agent「${agent.name}」？`, '提示', { type: 'warning' })
  } catch {
    return
  }
  try {
    await agentApi.remove(agent.id)
    ElMessage.success('已删除')
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '删除失败')
  }
}

function runtimeName(runtimeId: string | number | null) {
  if (runtimeId == null || runtimeId === '') return '平台内置'
  const hit = runtimes.value.find(r => String(r.id) === String(runtimeId))
  // 平台内置那台运行时在库里的名字就叫 platform-builtin：列表里显示「平台内置」，和没绑定时一个说法
  if (!hit || hit.location === 'platform') return '平台内置'
  return hit.name
}

function locationLabel(loc: string) {
  return { platform: '平台内置', remote: '远程', local: '本机' }[loc] ?? loc
}

function accessLabel(access: string) {
  return { OWNER: '仅本人', PROJECT: '项目内', TEAM: '全团队' }[access] ?? access
}

function accessTag(access: string): 'info' | 'warning' | 'success' {
  const map: Record<string, 'info' | 'warning' | 'success'> = { OWNER: 'info', PROJECT: 'warning', TEAM: 'success' }
  return map[access] ?? 'info'
}

onMounted(() => {
  load()
  loadOptions()
})
</script>

<style scoped>
.rt {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.tag {
  margin-right: 4px;
}

.field-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0 16px;
}

.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

@media (max-width: 720px) {
  .field-grid {
    grid-template-columns: 1fr;
  }
}
</style>
