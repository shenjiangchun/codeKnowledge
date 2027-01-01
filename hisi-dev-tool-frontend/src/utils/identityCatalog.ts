import { ref } from 'vue'
import { getIdentity, type IdentityInfo, type IdentityRepo } from '@/api/identity'

/**
 * v8 身份目录（前端缓存）：
 * - 把选中的物理路径映射为当前部署模式下的作用域键（id 模式 → repoId；path 模式 → 规范化路径）；
 * - 提供 repoId ↔ 项目 / 仓库展示名的映射；
 * - 多仓库团队项目的仓库清单由后端 /api/v8/identity 一次性给出。
 *
 * 目录加载失败时全部退化为「路径原样透传」，旧库（path 模式）行为不变。
 */
export function normalizePath(path: string): string {
  return (path || '').trim().replace(/\\/g, '/').replace(/\/+$/, '')
}

export function rootKey(path: string): string {
  return normalizePath(path).toLowerCase()
}

export const identityInfo = ref<IdentityInfo>({ mode: 'path', repos: [] })
let loaded = false
let loading: Promise<void> | null = null
let byRoot = new Map<string, IdentityRepo>()
let byId = new Map<string, IdentityRepo>()

function rebuildIndex(): void {
  const rMap = new Map<string, IdentityRepo>()
  const iMap = new Map<string, IdentityRepo>()
  for (const repo of identityInfo.value.repos) {
    if (repo.canonicalRoot) rMap.set(rootKey(repo.canonicalRoot), repo)
    if (repo.repoId) iMap.set(repo.repoId, repo)
  }
  byRoot = rMap
  byId = iMap
}

/** 加载身份目录（并发去重；force=true 强制刷新，例如项目/仓库变更后）。 */
export async function loadIdentity(force = false): Promise<void> {
  if (loaded && !force) return
  if (loading) return loading
  loading = getIdentity()
    .then((res) => {
      if (res && Array.isArray(res.repos)) {
        identityInfo.value = {
          mode: res.mode === 'id' ? 'id' : 'path',
          repos: res.repos,
        }
        rebuildIndex()
        loaded = true
      }
    })
    .catch(() => { /* 接口不可用：保持 path 透传 */ })
    .finally(() => { loading = null })
  return loading
}

/** 单测辅助：清空目录缓存。 */
export function resetIdentityCatalog(): void {
  identityInfo.value = { mode: 'path', repos: [] }
  byRoot = new Map()
  byId = new Map()
  loaded = false
  loading = null
}

export function isIdentityLoaded(): boolean {
  return loaded
}

export function repoById(repoId?: string | null): IdentityRepo | undefined {
  return repoId ? byId.get(repoId.trim()) : undefined
}

export function repoByPath(path?: string | null): IdentityRepo | undefined {
  if (!path) return undefined
  return byRoot.get(rootKey(path))
}

export function repoLabel(repo: IdentityRepo): string {
  const repoName = repo.repositoryName || normalizePath(repo.canonicalRoot).split('/').pop() || repo.repoId
  return repo.projectName ? `${repo.projectName} / ${repoName}` : repoName
}

/** 选中的仓库路径 / 已有作用域 token → 后端当前模式下的作用域键。 */
export function scopeKeyOfPath(path?: string | null): string {
  if (!path) return ''
  const raw = String(path).trim()
  if (!raw) return ''
  if (byId.has(raw)) return raw
  const repo = byRoot.get(rootKey(raw))
  if (repo && identityInfo.value.mode === 'id') return repo.repoId
  return normalizePath(raw)
}

export function scopeKeysForPaths(paths: string[]): string[] {
  const out: string[] = []
  const seen = new Set<string>()
  for (const p of paths || []) {
    const key = scopeKeyOfPath(p)
    if (key && !seen.has(key)) {
      seen.add(key)
      out.push(key)
    }
  }
  return out
}

export function reposOfProject(projectIdOrKey?: string | null): IdentityRepo[] {
  if (!projectIdOrKey) return []
  const key = projectIdOrKey.trim()
  return identityInfo.value.repos.filter(r => r.projectId === key || r.projectKey === key)
}

/** 作用域键的展示名：id 模式下把 repo_xxx 显示为「项目 / 仓库」；查不到时原样返回。 */
export function displayNameOfScope(scope?: string | null): string {
  if (!scope) return ''
  const repo = repoById(scope)
  return repo ? repoLabel(repo) : scope
}
