<template>
  <div class="runtimes">
    <TeamPageHeader title="运行时管理"
      description="运行时是成员电脑上替智能体执行任务的程序。成员在本机运行启动器即可注册，注册后到「智能体」页把执行位置绑到它。">
      <el-button size="small" @click="load" data-testid="runtime-refresh">刷新</el-button>
      <el-button size="small" type="primary" data-testid="runtime-guide" @click="guideVisible = true">注册指引</el-button>
    </TeamPageHeader>

    <el-alert v-if="!isAdmin" type="info" :closable="false" show-icon class="mb"
      title="这里列出全团队的运行时；轮换/吊销令牌仅管理员可操作，你自己的运行时由本机启动器自行注册和续期。" />

    <el-table :data="rows" v-loading="loading" size="default" border stripe>
      <el-table-column prop="name" label="名称" min-width="160" />
      <el-table-column prop="owner" label="归属" width="130" />
      <el-table-column label="位置" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="row.location === 'platform' ? 'warning' : row.location === 'remote' ? 'success' : 'info'">
            {{ locationLabel(row.location) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag size="small" :type="row.status === 'ONLINE' ? 'success' : 'danger'">{{ row.status === 'ONLINE' ? '在线' : '离线' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="version" label="版本" width="90" />
      <el-table-column label="最近心跳" width="170">
        <template #default="{ row }">{{ row.lastSeenAt ? formatTime(row.lastSeenAt) : '—' }}</template>
      </el-table-column>
      <el-table-column v-if="isAdmin" label="操作" width="180" fixed="right">
        <template #default="{ row }">
          <el-button size="small" @click="rotate(row)" :loading="busyId === String(row.id)">轮换令牌</el-button>
          <el-button size="small" type="danger" plain @click="revoke(row)">吊销</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty :image-size="90" description="还没有成员注册运行时">
          <el-button type="primary" plain @click="guideVisible = true">查看注册指引</el-button>
        </el-empty>
      </template>
    </el-table>

    <el-dialog v-model="guideVisible" title="成员机运行时注册指引" width="720px" data-testid="runtime-guide-dialog">
      <ol class="guide-steps">
        <li>在自己的电脑上安装 Node.js 18 或更高版本（命令行执行 <code>node -v</code> 能看到版本号即可）。</li>
        <li>点下方「下载启动器」，得到 <code>hisi-runtime.cjs</code>。</li>
        <li>在文件所在目录打开命令行，执行下面这条命令（把账号名和机器名换成你自己的）：</li>
      </ol>
      <div class="guide-cmd">
        <code>{{ guideCommand(guideServer) }}</code>
        <el-button size="small" text type="primary" @click="copyCommand">复制命令</el-button>
      </div>
      <el-alert v-if="guideServerLocalhost" type="warning" :closable="false" show-icon class="mb guide-local-warn"
        data-testid="runtime-guide-localhost"
        :title="`上面的地址 ${guideServer} 是本机地址，只在这台电脑上有效；其他成员电脑连不上。`"
        description="把平台部署到远端后，从成员访问用的远端地址打开本页，这里会自动显示对外地址；如果后面的反向代理没有透传 Host / X-Forwarded-Host，可在后端配置 hisi-runtime.public-url（环境变量 HISI_RUNTIME_PUBLIC_URL）指定成员可访问的平台地址。" />
      <ul class="guide-notes">
        <li>先加 <code>--once</code> 试一次：看到 <code>HISI_RUNTIME_OK</code> 就说明已经连上；回到本页点「刷新」，会出现你的机器并显示「在线」。</li>
        <li>正式运行时它会一直在后台心跳、等任务；注册信息保存在本机 <code>~/.hisi-devtool/</code> 下，下次直接运行同一条命令即可，不会重复注册。</li>
        <li>回到「智能体」页，把智能体的「执行位置」选成这台运行时——它派到的任务就在你的电脑上执行。</li>
        <li>认领到任务后具体执行什么，由启动器的 <code>--exec</code> 参数指定（不填只演练链路）。可先找管理员确认团队约定的执行命令。</li>
      </ul>
      <details class="guide-source">
        <summary>查看启动器源码（hisi-runtime.cjs）</summary>
        <pre class="guide-pre">{{ guideText }}</pre>
      </details>
      <template #footer>
        <a :href="LAUNCHER_URL" download="hisi-runtime.cjs" class="guide-download"><el-button>下载启动器</el-button></a>
        <el-button @click="copyGuide">复制脚本</el-button>
        <el-button type="primary" @click="guideVisible = false">知道了</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, computed, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { teamOpsApi, type RuntimeRow } from '@/api/team-ops'
import { useAuthStore } from '@/stores/auth'
import TeamPageHeader from '@/components/team/TeamPageHeader.vue'
import { guideCommand, isLoopbackUrl } from './runtimeGuide'

const authStore = useAuthStore()
const isAdmin = computed(() => authStore.isAdmin)
const rows = ref<RuntimeRow[]>([])
const loading = ref(false)
const busyId = ref('')
const guideVisible = ref(false)
/**
 * 成员机注册指引里的平台地址：不能直接用 window.location.origin——开发期它是前端开发服务器
 * （localhost:5173），在成员电脑上指向成员自己的电脑；正式部署时前端/后端也可能不同源。
 * 以后端 /team/runtimes/registration-info 返回的对外地址为准（配置 hisi-runtime.public-url 或按请求推断），
 * 拿不到时才退回当前页面的 origin。
 */
const guideServer = ref(window.location.origin)
const guideServerLocalhost = ref(isLoopbackUrl(window.location.origin))

async function loadGuideServer() {
  try {
    const info = await teamOpsApi.runtimeRegistrationInfo()
    if (info?.serverUrl) {
      guideServer.value = info.serverUrl
      guideServerLocalhost.value = !!info.localhost
      return
    }
  } catch {
    /* 接口不可用时退回页面 origin */
  }
  guideServer.value = window.location.origin
  guideServerLocalhost.value = isLoopbackUrl(window.location.origin)
}

/** 启动器是仓库里的静态文件（public/launchers），页面直接取原文展示，保证和实际能下载到的一致 */
const LAUNCHER_URL = `${import.meta.env.BASE_URL}launchers/hisi-runtime.cjs`
const guideText = ref('正在加载启动器脚本…')

async function loadGuide() {
  if (!guideText.value.startsWith('正在加载')) return
  try {
    guideText.value = await fetch(LAUNCHER_URL).then(r => {
      if (!r.ok) throw new Error(String(r.status))
      return r.text()
    })
  } catch {
    guideText.value = `// 脚本加载失败，请用上方「下载启动器」链接保存后再运行。\n// ${guideCommand(guideServer.value)}`
  }
}

watch(guideVisible, (open) => {
  if (open) {
    loadGuide()
    loadGuideServer()
  }
})

async function copyGuide() {
  try {
    await navigator.clipboard.writeText(guideText.value)
    ElMessage.success('启动器脚本已复制，保存为 hisi-runtime.cjs 即可运行')
  } catch {
    ElMessage.warning('复制失败，请用「下载启动器」')
  }
}

async function copyCommand() {
  try {
    await navigator.clipboard.writeText(guideCommand(guideServer.value))
    ElMessage.success('命令已复制，记得把账号名和机器名换成你自己的')
  } catch {
    ElMessage.warning('复制失败，请手动选择复制')
  }
}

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

.guide-steps {
  margin: 0 0 12px;
  padding-left: 22px;
  line-height: 1.9;
}

.guide-cmd {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--color-code-bg, #f6f8fa);
}

.guide-cmd code {
  flex: 1;
  min-width: 0;
  font-family: var(--font-mono);
  font-size: 12.5px;
  word-break: break-all;
}

.guide-notes {
  margin: 0 0 12px;
  padding-left: 18px;
  font-size: var(--fs-12);
  line-height: 1.8;
  color: var(--color-text-secondary, #556070);
}

code {
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--color-surface-2, #f1f3f6);
  font-family: var(--font-mono);
  font-size: 0.92em;
}

.guide-source summary {
  cursor: pointer;
  font-size: var(--fs-12);
  color: var(--color-text-muted);
}

.guide-download {
  margin-right: 12px;
}

.guide-download .el-button {
  margin: 0;
}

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
