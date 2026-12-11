<template>
  <div class="docs">
    <TeamPageHeader title="协作文档" description="项目共享的 Markdown 文档；正文里写 @#12 可引用第 12 号 issue。">
      <template #context>
        <TeamProjectSelect />
      </template>
      <el-button size="small" type="primary" data-testid="doc-create" :disabled="!isMember"
        :title="isMember ? '' : '仅项目成员可以新建文档——先到「团队项目」申请加入'" @click="openCreate">新建文档</el-button>
    </TeamPageHeader>

    <div v-if="!ready" v-loading="true" class="loading-block" />

    <NoTeamProject v-else-if="!projectId" />

    <template v-else>
      <el-alert
        v-if="!isMember"
        type="info"
        :closable="false"
        show-icon
        class="mb"
        :title="`你还不是「${project?.name}」的成员：可以阅读，新建和编辑要先加入项目。`"
      />

      <div class="doc-layout">
        <div class="doc-list">
          <div
            v-for="d in rows"
            :key="String(d.id)"
            class="doc-item"
            :class="{ active: active?.id === d.id }"
            @click="switchTo(d)"
          >
            <div class="doc-title">{{ d.title || '（无标题）' }}</div>
            <div class="muted"><UserAvatar :name="d.author" :size="14" /> {{ d.author }} · 第 {{ d.revision }} 版</div>
          </div>
          <el-empty v-if="!rows.length" :image-size="80" description="还没有文档">
            <el-button v-if="isMember" type="primary" @click="openCreate">新建第一篇文档</el-button>
          </el-empty>
        </div>

        <div class="doc-detail">
          <template v-if="active">
            <div class="detail-head">
              <el-input v-model="editTitle" size="small" style="max-width: 400px" placeholder="标题" />
              <span class="muted">第 {{ active.revision }} 版</span>
              <span v-if="dirty" class="dirty" data-testid="doc-dirty">有未保存的修改</span>
              <span class="spring" />
              <el-button size="small" type="primary" :disabled="!isMember" @click="saveEdit">保存</el-button>
              <el-button size="small" type="danger" plain :disabled="!isMember" @click="remove">删除</el-button>
            </div>
            <el-input
              v-model="editContent"
              type="textarea"
              :rows="14"
              placeholder="Markdown 内容；写 @#12 引用第 12 号 issue（保存后下方会出现引用列表）"
            />
            <div v-if="refs.length" class="refs">
              <b>引用的 issue：</b>
              <el-tag
                v-for="r in refs"
                :key="r.identifier"
                size="small"
                class="ref-tag"
                type="info"
                effect="plain"
                @click="openIssue(r.issueId)"
              >
                #{{ r.identifier }} {{ r.title }}
              </el-tag>
            </div>
          </template>
          <el-empty v-else :image-size="80" description="点左侧文档查看；没有文档就新建一篇" />
        </div>
      </div>
    </template>

    <el-dialog v-model="createVisible" title="新建文档" width="420px">
      <el-form label-position="top" @submit.prevent="create">
        <el-form-item label="标题">
          <el-input v-model="form.title" placeholder="如：网关接入指南" autofocus @keyup.enter="create" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :disabled="!form.title.trim()" @click="create">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type DocRow } from '@/api/team-ops'
import { useTeamStore } from '@/stores/team'
import { useTeamProject } from '@/composables/useTeamProject'
import { useCreateHandoff } from '@/composables/useShell'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'
import TeamProjectSelect from '@/components/team/TeamProjectSelect.vue'
import NoTeamProject from '@/components/team/NoTeamProject.vue'
import UserAvatar from '@/components/team/UserAvatar.vue'

/** 协作文档（v7.0 体验补全）：团队项目全站共享；非成员只读并写明原因；引用的 issue 可点过去。 */
const router = useRouter()
const teamStore = useTeamStore()
const { projectId, project, ready } = useTeamProject(load)
const isMember = computed(() => teamStore.isMember)

const rows = ref<DocRow[]>([])
const active = ref<DocRow | null>(null)
const refs = ref<{ identifier: number; issueId: string; title: string }[]>([])
const editTitle = ref('')
const editContent = ref('')
const createVisible = ref(false)
const form = reactive({ title: '' })

useCreateHandoff('/team/docs', openCreate, {
  when: ready,
  allowed: () => isMember.value,
  denied: () => ElMessage.info('仅项目成员可以新建文档——先到「团队项目」申请加入'),
})

async function load() {
  if (!projectId.value) {
    rows.value = []
    active.value = null
    return
  }
  const pid = projectId.value
  try {
    const list = await teamOpsApi.listDocs(pid)
    if (pid !== projectId.value) return
    rows.value = list
    // 切了项目：清掉上一个项目打开的文档
    if (active.value && !list.some(d => String(d.id) === String(active.value?.id))) {
      active.value = null
      refs.value = []
    }
    // 进来就打开第一篇（右侧不再是「点左侧文档查看」的空壳）；有没保存的修改时不打断
    if (!active.value && list.length && !dirty.value) await openDetail(list[0])
  } catch {
    if (pid === projectId.value) ElMessage.error('加载文档失败')
  }
}

/** 正文或标题与上次打开/保存的不一致 */
const dirty = computed(() => !!active.value
  && (editTitle.value !== active.value.title || editContent.value !== active.value.content))

async function openDetail(d: DocRow) {
  try {
    const detail = await teamOpsApi.docDetail(projectId.value, d.id)
    active.value = detail.doc
    refs.value = detail.references ?? []
    editTitle.value = detail.doc.title
    editContent.value = detail.doc.content
  } catch {
    ElMessage.error('详情加载失败')
  }
}

/** 当前文档有未保存的修改时先问一句（以前点一下就静默丢掉）；返回 false = 用户留下不动 */
async function confirmDiscard(): Promise<boolean> {
  if (!dirty.value) return true
  try {
    await ElMessageBox.confirm('当前文档有未保存的修改，切走后这些修改会丢失。仍要继续？', '未保存的修改', { type: 'warning' })
    return true
  } catch {
    return false
  }
}

async function switchTo(d: DocRow) {
  if (String(d.id) === String(active.value?.id)) return
  if (!(await confirmDiscard())) return
  await openDetail(d)
}

/** 点引用的 issue → Issues 页落地打开它的详情 */
function openIssue(issueId: string) {
  teamStore.requestOpenIssue(issueId)
  router.push('/team/issues')
}

function openCreate() {
  form.title = ''
  createVisible.value = true
}

async function create() {
  if (!form.title.trim()) return
  // 新建成功后会打开新文档：当前这篇如果有没保存的修改，先问一句
  if (!(await confirmDiscard())) {
    createVisible.value = false
    return
  }
  try {
    const created = await teamOpsApi.createDoc(projectId.value, { title: form.title.trim(), content: '' })
    createVisible.value = false
    await load()
    await openDetail(created)
    ElMessage.success('已创建，开始写正文吧')
  } catch {
    ElMessage.error('创建失败')
  }
}

async function saveEdit() {
  if (!active.value) return
  try {
    const updated = await teamOpsApi.updateDoc(projectId.value, String(active.value.id), {
      title: editTitle.value, content: editContent.value, revision: active.value.revision,
    })
    ElMessage.success('已保存')
    // 重新取一遍详情：正文里新写的 @#序号 引用要在这里解析出来（保存接口的返回不带引用列表）
    await openDetail(updated)
    await load()
  } catch {
    ElMessage.error('保存失败（内容可能已被他人修改，请点左侧文档重新打开）')
  }
}

async function remove() {
  if (!active.value) return
  try {
    await ElMessageBox.confirm(`删除文档「${active.value.title}」？`, '删除文档', { type: 'warning' })
  } catch {
    return // 用户取消
  }
  const pid = projectId.value
  const id = String(active.value.id)
  try {
    await teamOpsApi.deleteDoc(pid, id)
    ElMessage.success('已删除')
    active.value = null
    refs.value = []
    await load()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '删除失败')
  }
}
</script>

<style scoped>
.loading-block {
  height: 160px;
}

.mb {
  margin-bottom: 12px;
}

.doc-layout {
  display: flex;
  gap: 16px;
  min-height: 420px;
}

.doc-list {
  width: 300px;
  flex-shrink: 0;
  border-right: 1px solid var(--color-border);
  padding-right: 12px;
}

.doc-item {
  padding: 10px 8px;
  border-radius: 6px;
  cursor: pointer;
}

.doc-item:hover {
  background: var(--color-surface-2);
}

.doc-item.active {
  background: var(--color-accent-light);
}

.doc-title {
  font-size: 14px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.doc-detail {
  flex: 1;
  min-width: 0;
}

.detail-head {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 10px;
}

.spring {
  flex: 1;
}

.refs {
  margin-top: 10px;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.dirty {
  color: var(--color-warn);
  font-size: var(--fs-12);
}

.ref-tag {
  cursor: pointer;
}

.muted {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: var(--color-text-secondary, #8a8f98);
  font-size: 12px;
}

@media (max-width: 720px) {
  .doc-layout {
    flex-direction: column;
  }

  .doc-list {
    width: 100%;
    border-right: 0;
  }
}
</style>
