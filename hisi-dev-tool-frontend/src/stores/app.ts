import { defineStore } from 'pinia'
import { ref, computed, watch } from 'vue'
import { configApi } from '@/api/config'
import { displayNameOfScope, repoById, scopeKeyOfPath } from '@/utils/identityCatalog'

const LS_KEY = 'hisi-selected-projects'

export interface SelectedProjectInfo {
  name: string
  path: string
  /** v8：若从团队仓库目录选择，带上稳定身份（旧 localStorage 无这些字段，按 path 解析） */
  repoId?: string
  projectId?: string
  projectName?: string
  repositoryName?: string
}

export const useAppStore = defineStore('app', () => {
  // State
  const projectDir = ref<string>('')
  const projectDirConfigured = computed(() => projectDir.value.trim() !== '')

  // 多项目选择（存储项目名称+路径） — 从 localStorage 恢复
  const selectedProjects = ref<SelectedProjectInfo[]>(loadPersistedProjects())
  const projectSelected = computed(() => selectedProjects.value.length > 0)

  // Persist project selection to localStorage
  watch(selectedProjects, (val) => {
    try {
      localStorage.setItem(LS_KEY, JSON.stringify(val))
    } catch { /* quota exceeded — ignore */ }
  }, { deep: true })

  function loadPersistedProjects(): SelectedProjectInfo[] {
    try {
      const raw = localStorage.getItem(LS_KEY)
      if (raw) {
        const parsed = JSON.parse(raw)
        if (Array.isArray(parsed)) return parsed
      }
    } catch { /* ignore */ }
    return []
  }

  // 向后兼容：返回第一个选中的项目名称
  const selectedProject = computed(() => selectedProjects.value[0]?.name || '')

  // 选中项目名称列表（用于显示）
  const selectedProjectNames = computed(() => selectedProjects.value.map(p => p.name))

  // Config loading state
  const configLoading = ref(false)
  const configError = ref<string>('')

  // Menu availability - requires project selection for analysis features
  // Note: projectDirConfigured is NOT required — remote projects may exist
  // without a local scan root configured. Only projectSelected matters.
  const availableMenus = computed(() => ({
    'project-management': true,
    'skill-market': true,
    'search': projectSelected.value,
    'knowledge-graph': projectSelected.value,
    'architecture-diagnosis': projectSelected.value,
    'log-analysis': true, // 日志分析始终可用，不依赖项目选择
    'ram': true, // 需求分析大师 - 有内部项目选择器
    'ram-demand': true, // 需求分析大师 - 有内部项目选择器
    'ram-status': true, // 项目现状分析 - 有内部项目选择器
    'ram-chat': true, // RAM 对话 - 有内部项目选择器
    'kg-skills-kit': true, // KG Skills Kit - independent tool
    'merge-analysis': true, // Has its own project selector inside
    'prompt-config': true,
    'glossary': true, // 术语管理 - 独立工具
    'settings': true,
    'apm-debug': true,
    'workbench': true, // 首页工作台：聚合所有项目的日志与架构待办
    // v7.0 会话页补齐批次：全部登录可用（页面内按角色自裁决）
    'runtimes': true,
    'sessions': true,
    'usage': true,
    'schedules': true,
    'plugins': true,
    'team-skills': true,
    'squads': true,
    'docs': true,
    'seats': true,
    'workspaces': true,
    'webhooks': true,
    'tool-approvals': true, // P8：工具审批/计划审批从孤岛路由转为导航入口（页面内按角色自裁决）
    'plans': true,
  }))

  // Actions
  async function loadProjectDir() {
    configLoading.value = true
    configError.value = ''

    try {
      const response = await configApi.getProjectDir()
      if (response && response.value) {
        projectDir.value = response.value
      }
    } catch (e: any) {
      configError.value = e.message || 'Failed to load configuration'
    } finally {
      configLoading.value = false
    }
  }

  async function updateProjectDir(newPath: string) {
    try {
      await configApi.updateProjectDir(newPath)
      projectDir.value = newPath
      return true
    } catch (e: any) {
      configError.value = e.message || 'Failed to update configuration'
      return false
    }
  }

  /** 设置多个选中项目（替换当前选择） */
  function selectProjects(projects: SelectedProjectInfo[]) {
    selectedProjects.value = [...projects]
  }

  /** 向后兼容：选择单个项目 */
  function selectProject(name: string, path?: string) {
    const resolvedPath = path || `${projectDir.value.replace(/\\/g, '/')}/${name}`
    selectedProjects.value = [{ name, path: resolvedPath }]
  }

  function clearSelectedProject() {
    selectedProjects.value = []
  }

  /**
   * 获取选中项目的完整路径列表（直接使用后端返回的真实路径；物理路径语义，文件/展示场景用）
   */
  function getSelectedProjectPaths(): string[] {
    return selectedProjects.value.map(p => p.path.replace(/\\/g, '/'))
  }

  /**
   * v8：获取选中项目在当前部署模式下的作用域键列表（id 模式解析为 repoId；path 模式仍是物理路径）。
   * 后端所有 projectPath / projectPaths / repoId 参数都接受这两种 token，前端优先发送作用域键。
   */
  function getSelectedScopeKeys(): string[] {
    const out: string[] = []
    const seen = new Set<string>()
    for (const p of selectedProjects.value) {
      const key = p.repoId || scopeKeyOfPath(p.path)
      if (key && !seen.has(key)) {
        seen.add(key)
        out.push(key)
      }
    }
    return out
  }

  /** v8：选中项目里的仓库 ID 列表（未登记到团队仓库的物理目录没有 repoId，不包含在内）。 */
  function getSelectedRepoIds(): string[] {
    return getSelectedScopeKeys().filter(k => Boolean(repoById(k)))
  }

  /** v8：作用域键的展示名（repo_xxx → 项目 / 仓库；未知原样返回）。 */
  function scopeDisplayName(scope: string): string {
    return displayNameOfScope(scope)
  }

  return {
    // State
    projectDir,
    projectDirConfigured,
    selectedProjects,
    selectedProjectNames,
    selectedProject,
    projectSelected,
    configLoading,
    configError,
    availableMenus,
    // Actions
    loadProjectDir,
    updateProjectDir,
    selectProjects,
    selectProject,
    clearSelectedProject,
    getSelectedProjectPaths,
    getSelectedScopeKeys,
    getSelectedRepoIds,
    scopeDisplayName
  }
})
