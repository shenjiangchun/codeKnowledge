import { computed, ref, shallowRef, type ComputedRef, type Ref } from 'vue'
import { projectApi } from '@/api/project'
import { listRemoteProjects } from '@/api/remote-project'
import { projectNameGroupApi, type ProjectNameGroup } from '@/api/projectNameGroup'
import type { RemoteProject } from '@/types/remote-project'
import { onServerConfigSaved } from '@/utils/request'

/**
 * 「在看项目」抽屉的扫描缓存。
 *
 * 扫一次要遍历服务器项目目录下的全部仓库，约 15 秒。以前每开一次抽屉都重扫、整块挡住。
 * 现在：上一次的结果留在内存里（模块级，关了再开、换了页面都还在），打开抽屉立刻显示；
 * 结果超过 5 分钟、或管理员改过项目目录配置，才在后台重扫——重扫期间旧清单照常可点。
 */

/** 抽屉里的一个项目：服务器上的本地 git 仓库，或已经克隆下来的远端项目 */
export interface Proj {
  name: string
  path: string
  /** v8：团队仓库身份（/api/v8/identity 带来的，旧清单或未登记目录没有） */
  repoId?: string
  projectId?: string
  projectName?: string
  repositoryName?: string
  primary?: boolean
}

/** 扫描的三部分里，某一部分取到了 / 没取到 */
export type Part<T> = { ok: true; value: T } | { ok: false }

/**
 * 留在内存里的一次扫描结果。
 * 三部分分开存：重扫时某一部分取失败，就沿用上一次的那一部分（而不是整份丢掉）。
 */
export interface ScanSnapshot {
  /** 项目目录里扫到的 git 仓库 */
  local: Proj[]
  /** 已克隆到服务器的远端项目 */
  remote: Proj[]
  /** 已建图项目 + 团队项目登记的代码目录（拍板 2026-12-19：团队选的仓库直接进分析项目候选，不再只靠全局扫描根） */
  known: Proj[]
  /** 项目名称分组 */
  groups: ProjectNameGroup[]
  /** 这次扫描完成的时间（毫秒时间戳） */
  scannedAt: number
}

/** 缓存多久算过期：过了就在后台重扫 */
export const SCAN_CACHE_TTL_MS = 5 * 60 * 1000

/** 本地仓库扫描结果 → 项目清单。后端返回的形状不对时当作没有 */
export function toLocalProjects(scanned: unknown): Proj[] {
  if (!Array.isArray(scanned)) return []
  const out: Proj[] = []
  for (const repo of scanned) {
    const r = repo as Partial<Proj> | null
    if (r && typeof r.name === 'string' && typeof r.path === 'string') {
      const item: Proj = { name: r.name, path: r.path }
      if (typeof r.repoId === 'string') item.repoId = r.repoId
      if (typeof r.projectId === 'string') item.projectId = r.projectId
      if (typeof r.projectName === 'string') item.projectName = r.projectName
      if (typeof r.repositoryName === 'string') item.repositoryName = r.repositoryName
      if (typeof r.primary === 'boolean') item.primary = r.primary
      out.push(item)
    }
  }
  return out
}

/** 远端项目里，只有已经克隆完、有本地目录的才算可选的项目 */
export function toRemoteProjects(remote: RemoteProject[]): Proj[] {
  return remote
    .filter(rp => rp.cloneStatus === 'CLONED' && !!rp.localPath)
    .map(rp => ({ name: rp.name, path: rp.localPath }))
}

/** 抽屉里的项目清单：本地仓库和远端项目同名的以本地仓库为准；按名字排序 */
export function mergeProjects(local: Proj[], remote: Proj[]): Proj[] {
  const byName = new Map<string, Proj>()
  for (const p of local) byName.set(p.name, p)
  for (const p of remote) {
    if (!byName.has(p.name)) byName.set(p.name, p)
  }
  return [...byName.values()].sort((a, b) => a.name.localeCompare(b.name))
}

/**
 * 上次的扫描结果还算新吗（够新就不用重扫）。
 * 完成时间比现在还晚（系统时间被往回拨了）也算过期：说不清它到底多旧，宁可多扫一次。
 */
export function isScanCacheFresh(scannedAt: number, now: number, ttlMs: number = SCAN_CACHE_TTL_MS): boolean {
  const age = now - scannedAt
  return age >= 0 && age < ttlMs
}

/** 打开抽屉时要不要扫描、怎么扫 */
export type OpenAction = 'none' | 'initial' | 'background'

/**
 * - initial：从没扫成功过，没有清单可显示，先扫这一次
 * - background：有清单可显示，但它过期了 / 被标成失效，在后台重扫
 * - none：清单够新，什么都不做
 */
export function decideOpenAction(opts: {
  hasSnapshot: boolean
  scannedAt: number
  invalidated: boolean
  now: number
  ttlMs?: number
}): OpenAction {
  if (!opts.hasSnapshot) return 'initial'
  if (opts.invalidated || !isScanCacheFresh(opts.scannedAt, opts.now, opts.ttlMs)) return 'background'
  return 'none'
}

/** 用三部分的取数结果拼出新的快照：取失败的部分沿用上一次的（没有上一次就当空） */
export function buildSnapshot(
  local: Part<Proj[]>,
  remote: Part<Proj[]>,
  known: Part<Proj[]>,
  groups: Part<ProjectNameGroup[]>,
  prev: ScanSnapshot | null,
  now: number,
): ScanSnapshot {
  return {
    local: local.ok ? local.value : (prev?.local ?? []),
    remote: remote.ok ? remote.value : (prev?.remote ?? []),
    known: known.ok ? known.value : (prev?.known ?? []),
    groups: groups.ok ? groups.value : (prev?.groups ?? []),
    scannedAt: now,
  }
}

/** 扫描用到的三个接口（抽出来是为了能用假的实现测缓存本身） */
export interface ScanFetchers {
  /** 扫描服务器项目目录里的 git 仓库（慢） */
  scanGitRepos(): Promise<unknown>
  listRemoteProjects(): Promise<RemoteProject[]>
  /** 已建图项目路径 + 团队项目登记的代码目录（string[]） */
  listKnownProjects(): Promise<unknown>
  getGroups(): Promise<ProjectNameGroup[]>
}

export type ScanPhase = 'idle' | 'initial' | 'background'

export interface ScanCache {
  /** 最近一次成功的扫描结果（null = 还没扫成功过） */
  snapshot: Ref<ScanSnapshot | null>
  /** 抽屉里的项目清单 */
  projects: ComputedRef<Proj[]>
  /** 上次扫描完成的时间 */
  scannedAt: ComputedRef<number | null>
  /** 第一次扫描进行中：还没有任何清单可显示 */
  initialLoading: ComputedRef<boolean>
  /** 后台重扫进行中：上次的清单照常显示、照常可点 */
  refreshing: ComputedRef<boolean>
  /** 第一次扫描失败：没有清单可显示 */
  initialFailed: Ref<boolean>
  /** 后台重扫失败：仍在显示上一次的清单 */
  refreshFailed: Ref<boolean>
  /** 缓存被标成了失效（配置改过，还没有重扫成功） */
  invalidated: ComputedRef<boolean>
  /** 打开抽屉时调用：清单够新就什么都不做，过期 / 失效才在后台重扫 */
  open(): Promise<void>
  /** 「重新扫描」：不管清单新不新都重扫（已有清单时在后台扫） */
  rescan(): Promise<void>
  /** 改了会影响扫描结果的配置之后调用：下一次打开抽屉会重扫 */
  invalidate(): void
}

export function createScanCache(
  fetchers: ScanFetchers,
  opts: { now?: () => number; ttlMs?: number } = {},
): ScanCache {
  const now = opts.now ?? (() => Date.now())
  const ttlMs = opts.ttlMs ?? SCAN_CACHE_TTL_MS

  const snapshot = ref<ScanSnapshot | null>(null)
  const phase = ref<ScanPhase>('idle')
  const initialFailed = ref(false)
  const refreshFailed = ref(false)

  /**
   * 失效标记（null = 没失效）。每次失效换一个新的对象：
   * 扫描进行途中又被标了失效的话，这次扫描的结果不算「已刷新」。
   */
  const invalidMark = shallowRef<object | null>(null)
  /** 正在进行的这一次扫描（null = 没有）。同时只会有一次 */
  let inflight: Promise<void> | null = null

  async function run(): Promise<void> {
    const prev = snapshot.value
    const background = prev !== null
    const markAtStart = invalidMark.value
    phase.value = background ? 'background' : 'initial'
    if (background) refreshFailed.value = false
    else initialFailed.value = false
    try {
      const [localRaw, remotePart, knownPart, groupsPart] = await Promise.all([
        fetchers.scanGitRepos(),
        fetchers.listRemoteProjects().then(
          (list): Part<Proj[]> => ({ ok: true, value: toRemoteProjects(list) }),
          (): Part<Proj[]> => ({ ok: false }),
        ),
        fetchers.listKnownProjects().then(
          (raw): Part<Proj[]> => ({ ok: true, value: toLocalProjects(raw) }),
          (): Part<Proj[]> => ({ ok: false }),
        ),
        fetchers.getGroups().then(
          (list): Part<ProjectNameGroup[]> => ({ ok: true, value: list }),
          (): Part<ProjectNameGroup[]> => ({ ok: false }),
        ),
      ])
      // 本地仓库扫描是主体：它失败 = 这一整次失败（走下面的 catch）；远端项目 / 已建图 / 分组失败只是沿用旧值
      snapshot.value = buildSnapshot(
        { ok: true, value: toLocalProjects(localRaw) }, remotePart, knownPart, groupsPart, prev, now(),
      )
      if (invalidMark.value === markAtStart) invalidMark.value = null
    } catch {
      if (background) refreshFailed.value = true
      else initialFailed.value = true
    } finally {
      phase.value = 'idle'
    }
  }

  function start(): Promise<void> {
    // 已经在扫（第一次也好、后台也好）就不重复发：快速开关抽屉、连点「重新扫描」都只算一次
    if (inflight) return inflight
    const started: Promise<void> = run().finally(() => {
      if (inflight === started) inflight = null
    })
    inflight = started
    return started
  }

  async function open(): Promise<void> {
    const snap = snapshot.value
    const action = decideOpenAction({
      hasSnapshot: snap !== null,
      scannedAt: snap?.scannedAt ?? 0,
      invalidated: invalidMark.value !== null,
      now: now(),
      ttlMs,
    })
    if (action === 'none') return
    await start()
  }

  return {
    snapshot,
    projects: computed(() => {
      if (!snapshot.value) return []
      const base = mergeProjects(snapshot.value.local, snapshot.value.remote)
      const byPath = new Map(base.map(p => [p.path, p]))
      for (const p of snapshot.value.known) {
        const existing = byPath.get(p.path)
        if (!existing) {
          byPath.set(p.path, p)
        } else if (!existing.repoId && p.repoId) {
          // 同一个物理仓库：保留扫描结果的名称，补上 v8 仓库身份（repoId / 项目 / 仓库名）
          byPath.set(p.path, { ...existing, ...p, name: existing.name || p.name })
        }
      }
      return [...byPath.values()].sort((a, b) => a.name.localeCompare(b.name))
    }),
    scannedAt: computed(() => snapshot.value?.scannedAt ?? null),
    initialLoading: computed(() => phase.value === 'initial'),
    refreshing: computed(() => phase.value === 'background'),
    initialFailed,
    refreshFailed,
    invalidated: computed(() => invalidMark.value !== null),
    open,
    rescan: () => start(),
    invalidate() {
      invalidMark.value = {}
    },
  }
}

/** 全站共用的一份缓存（模块级：抽屉关了再开、换了页面都还在，刷新页面才没有） */
export const projectScanCache = createScanCache({
  scanGitRepos: () => projectApi.scanGitRepos(),
  listRemoteProjects: () => listRemoteProjects(),
  listKnownProjects: async () => {
    // v8：团队项目下全部仓库（含 repoId / 项目名 / 仓库名）；旧后端无此端点时回退到已建图项目 + 团队主仓
    const out: Proj[] = []
    let identityOk = false
    try {
      const { getIdentity } = await import('@/api/identity')
      const info = await getIdentity()
      identityOk = Boolean(info && Array.isArray(info.repos))
      for (const r of info?.repos || []) {
        if (!r.canonicalRoot) continue
        const path = r.canonicalRoot.replace(/\\/g, '/')
        const name = r.repositoryName || path.replace(/[\/]+$/, '').split(/[\/]/).pop() || path
        out.push({
          name,
          path,
          repoId: r.repoId,
          projectId: r.projectId,
          projectName: r.projectName,
          repositoryName: r.repositoryName,
          primary: r.primary,
        })
      }
    } catch { /* 身份目录拿不到时走旧逻辑 */ }
    if (!identityOk) {
      try {
        const known = (await projectApi.getProjects()) as unknown
        if (Array.isArray(known)) {
          for (const item of known) {
            if (typeof item === 'string' && item) {
              const name = item.replace(/[\/]+$/, '').split(/[\/]/).pop() || item
              if (!out.some(p => p.path === item)) out.push({ name, path: item })
            }
          }
        }
      } catch { /* 已建图清单拿不到不影响扫描主体 */ }
      try {
        const { teamApi } = await import('@/api/team')
        const teams = await teamApi.listProjects()
        for (const t of teams) {
          if (t.canonicalRoot && !out.some(p => p.path === t.canonicalRoot)) {
            const name = String(t.canonicalRoot).replace(/[\/]+$/, '').split(/[\/]/).pop() || String(t.canonicalRoot)
            out.push({ name, path: t.canonicalRoot })
          }
        }
      } catch { /* 团队项目清单拿不到不影响 */ }
    }
    return out
  },
  getGroups: () => projectNameGroupApi.getGroups(),
})

/**
 * RAM 表单共用（P8 修复 2026-12-22）：拉一次合并候选——本地扫描 + 已克隆远端 + 已建图/团队登记的
 * 代码目录。以前新建 RAM 会话/需求分析/现状分析的选择器只取前两个源，管理员没配 PROJECT_DIR 时
 * 下拉为空、成员被挡在门外（m1 体验轮最痛点）。走全站同一份缓存：够新就不重扫。
 */
export async function loadMergedProjectOptions(): Promise<Proj[]> {
  await projectScanCache.open()
  return projectScanCache.projects.value
}

// 管理员在设置页保存了配置（项目目录是其中一项）：缓存作废，下次打开抽屉重新扫描。
// 保存走 POST /settings/config，由请求层通知成功——api/settings.ts 和设置页都不用动
onServerConfigSaved(() => projectScanCache.invalidate())
