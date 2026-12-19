import { describe, expect, it, vi } from 'vitest'
import type { AxiosResponse } from 'axios'
import type { RemoteProject } from '@/types/remote-project'
import type { ProjectNameGroup } from '@/api/projectNameGroup'
import {
  buildSnapshot,
  createScanCache,
  decideOpenAction,
  isScanCacheFresh,
  mergeProjects,
  toLocalProjects,
  toRemoteProjects,
  type ScanFetchers,
  type ScanSnapshot,
} from '../projectScanCache'

// 缓存模块的末尾会建一份全站共用的单例并订阅请求层；这些接口只被单例延迟调用，这里不需要真的
vi.mock('@/api/project', () => ({ projectApi: { scanGitRepos: vi.fn() } }))
vi.mock('@/api/remote-project', () => ({ listRemoteProjects: vi.fn() }))
vi.mock('@/api/projectNameGroup', () => ({ projectNameGroupApi: { getGroups: vi.fn() } }))

// 最后一组用例要从请求层真的触发「保存配置成功」：把 axios 换成一个能拿到拦截器回调的替身
// （做法同 utils/request.test.ts：工厂每次必须返回同一个对象）
interface AxiosStub {
  create: () => AxiosStub
  interceptors: {
    request: { use: () => void }
    response: { use: (onSuccess: (response: AxiosResponse) => unknown) => void }
  }
  _successHandler: ((response: AxiosResponse) => unknown) | null
}
const { mockAxios } = vi.hoisted(() => {
  // 类型写明：替身里会引用它自己，不给标注的话推不出类型
  const stub: AxiosStub = {
    create: () => stub,
    interceptors: {
      request: { use: () => {} },
      response: {
        use: (onSuccess) => {
          stub._successHandler = onSuccess
        },
      },
    },
    _successHandler: null,
  }
  return { mockAxios: stub }
})
vi.mock('axios', () => ({ default: mockAxios }))

const MINUTE = 60 * 1000

function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

/** 一份带假时钟、假接口的缓存，外加每次扫描的计数 */
function harness() {
  const clock = { now: 1_000_000 }
  const calls = { scan: 0, remote: 0, groups: 0 }
  let scanImpl: () => Promise<unknown> = async () => [{ name: 'svc-a', path: '/repos/svc-a' }]
  let remoteImpl: () => Promise<RemoteProject[]> = async () => []
  let groupsImpl: () => Promise<ProjectNameGroup[]> = async () => []
  const fetchers: ScanFetchers = {
  listKnownProjects: () => Promise.resolve([]),
    scanGitRepos: () => { calls.scan++; return scanImpl() },
    listRemoteProjects: () => { calls.remote++; return remoteImpl() },
    getGroups: () => { calls.groups++; return groupsImpl() },
  }
  const cache = createScanCache(fetchers, { now: () => clock.now })
  return {
    cache, calls,
    now: () => clock.now,
    advance: (ms: number) => { clock.now += ms },
    onScan: (impl: () => Promise<unknown>) => { scanImpl = impl },
    onRemote: (impl: () => Promise<RemoteProject[]>) => { remoteImpl = impl },
    onGroups: (impl: () => Promise<ProjectNameGroup[]>) => { groupsImpl = impl },
  }
}

const names = (cache: { projects: { value: { name: string }[] } }) => cache.projects.value.map(p => p.name)

describe('扫描缓存的新旧判断', () => {
  it('5 分钟内算新；满了 5 分钟就算过期', () => {
    const done = 1_000_000
    expect(isScanCacheFresh(done, done)).toBe(true)
    expect(isScanCacheFresh(done, done + 5 * MINUTE - 1)).toBe(true)
    expect(isScanCacheFresh(done, done + 5 * MINUTE)).toBe(false)
    expect(isScanCacheFresh(done, done + 60 * MINUTE)).toBe(false)
  })

  it('完成时间比现在还晚（系统时间被往回拨了）：说不清它多旧，按过期算', () => {
    expect(isScanCacheFresh(2_000_000, 1_000_000)).toBe(false)
  })

  it('打开抽屉时：没扫过 → 第一次扫描；够新 → 不扫；过期或被标成失效 → 后台重扫', () => {
    const now = 1_000_000
    expect(decideOpenAction({ hasSnapshot: false, scannedAt: 0, invalidated: false, now })).toBe('initial')
    expect(decideOpenAction({ hasSnapshot: true, scannedAt: now - 1000, invalidated: false, now })).toBe('none')
    expect(decideOpenAction({ hasSnapshot: true, scannedAt: now - 5 * MINUTE, invalidated: false, now })).toBe('background')
    // 哪怕刚扫完：配置改过就得重扫
    expect(decideOpenAction({ hasSnapshot: true, scannedAt: now - 1000, invalidated: true, now })).toBe('background')
  })
})

describe('抽屉里的项目清单', () => {
  const remote = (over: Partial<RemoteProject>): RemoteProject => ({
    id: 1, name: 'r', gitUrl: '', username: '', branch: '', localPath: '/repos/r', fullPath: '/repos/r',
    cloneStatus: 'CLONED', cloneError: null, lastSyncAt: null, authType: 'PASSWORD', ...over,
  })

  it('本地仓库 + 已克隆的远端项目：同名以本地仓库为准，按名字排序', () => {
    const local = [{ name: 'zeta', path: '/repos/zeta' }, { name: 'alpha', path: '/repos/alpha' }]
    const remotes = toRemoteProjects([
      remote({ name: 'alpha', localPath: '/remote/alpha' }),
      remote({ id: 2, name: 'beta', localPath: '/remote/beta' }),
      // 还在克隆、克隆失败、没有本地目录的：都不算可选的项目
      remote({ id: 3, name: 'copying', cloneStatus: 'CLONING' }),
      remote({ id: 4, name: 'failed', cloneStatus: 'FAILED', localPath: '' }),
    ])
    expect(remotes.map(p => p.path)).toEqual(['/remote/alpha', '/remote/beta'])
    expect(mergeProjects(local, remotes)).toEqual([
      { name: 'alpha', path: '/repos/alpha' },
      { name: 'beta', path: '/remote/beta' },
      { name: 'zeta', path: '/repos/zeta' },
    ])
  })

  it('本地仓库扫描结果形状不对时当作没有（不让一条脏数据把整个抽屉弄坏）', () => {
    expect(toLocalProjects(undefined)).toEqual([])
    expect(toLocalProjects('oops')).toEqual([])
    expect(toLocalProjects([{ name: 'ok', path: '/r' }, { name: 1 }, null])).toEqual([{ name: 'ok', path: '/r' }])
  })

  it('拼新的快照：取失败的部分沿用上一次的；没有上一次就当空', () => {
    const prev: ScanSnapshot = {
      local: [{ name: 'a', path: '/a' }],
      remote: [{ name: 'r', path: '/r' }],
      known: [{ name: 'k', path: '/k' }],
      groups: [{ groupName: 'G', groupPattern: '.*', projectNames: ['a'] }],
      scannedAt: 1,
    }
    expect(buildSnapshot({ ok: true, value: [{ name: 'b', path: '/b' }] }, { ok: false }, { ok: false }, { ok: false }, prev, 99))
      .toEqual({ local: [{ name: 'b', path: '/b' }], remote: prev.remote, known: prev.known, groups: prev.groups, scannedAt: 99 })
    expect(buildSnapshot({ ok: true, value: [] }, { ok: false }, { ok: false }, { ok: false }, null, 99))
      .toEqual({ local: [], remote: [], known: [], groups: [], scannedAt: 99 })
  })
})

describe('扫描缓存：打开抽屉', () => {
  it('第一次打开：扫描一次，完成后有清单，记下完成时间', async () => {
    const h = harness()
    const opened = h.cache.open()
    expect(h.cache.initialLoading.value).toBe(true)
    expect(names(h.cache)).toEqual([])
    await opened
    expect(h.calls).toEqual({ scan: 1, remote: 1, groups: 1 })
    expect(names(h.cache)).toEqual(['svc-a'])
    expect(h.cache.initialLoading.value).toBe(false)
    expect(h.cache.initialFailed.value).toBe(false)
    expect(h.cache.scannedAt.value).toBe(h.now())
  })

  it('5 分钟内再打开：直接用缓存，不重扫', async () => {
    const h = harness()
    await h.cache.open()
    h.advance(5 * MINUTE - 1)
    await h.cache.open()
    expect(h.calls.scan).toBe(1)
  })

  it('超过 5 分钟再打开：后台重扫，期间旧清单还在、照常可读，扫完换成新的', async () => {
    const h = harness()
    await h.cache.open()
    h.advance(5 * MINUTE)
    const slow = deferred<unknown>()
    h.onScan(() => slow.promise)
    const opened = h.cache.open()

    expect(h.calls.scan).toBe(2)
    expect(h.cache.refreshing.value).toBe(true)
    expect(h.cache.initialLoading.value).toBe(false)
    // 重扫期间：旧清单还在（界面上照常可点，不是整块 loading）
    expect(names(h.cache)).toEqual(['svc-a'])

    slow.resolve([{ name: 'svc-b', path: '/repos/svc-b' }])
    await opened
    expect(h.cache.refreshing.value).toBe(false)
    expect(names(h.cache)).toEqual(['svc-b'])
    expect(h.cache.scannedAt.value).toBe(h.now())
  })

  it('正在扫的时候再打开抽屉：不重复发（接上正在进行的那一次）', async () => {
    const h = harness()
    const slow = deferred<unknown>()
    h.onScan(() => slow.promise)
    const first = h.cache.open()
    const second = h.cache.open()
    expect(h.calls.scan).toBe(1)
    slow.resolve([{ name: 'svc-a', path: '/repos/svc-a' }])
    await Promise.all([first, second])
    expect(names(h.cache)).toEqual(['svc-a'])
  })
})

describe('扫描缓存：重新扫描与失败', () => {
  it('「重新扫描」：清单再新也重扫一遍', async () => {
    const h = harness()
    await h.cache.open()
    h.onScan(async () => [{ name: 'svc-c', path: '/repos/svc-c' }])
    await h.cache.rescan()
    expect(h.calls.scan).toBe(2)
    expect(names(h.cache)).toEqual(['svc-c'])
    // 扫完时间更新了：之后 5 分钟内再打开不用重扫
    await h.cache.open()
    expect(h.calls.scan).toBe(2)
  })

  it('正在扫的时候点「重新扫描」：不重复发', async () => {
    const h = harness()
    const slow = deferred<unknown>()
    h.onScan(() => slow.promise)
    const first = h.cache.open()
    const again = h.cache.rescan()
    expect(h.calls.scan).toBe(1)
    slow.resolve([{ name: 'svc-a', path: '/repos/svc-a' }])
    await Promise.all([first, again])
    expect(h.calls.scan).toBe(1)
  })

  it('后台重扫失败：旧清单原样保留，并标出这次失败；下次重扫成功后标记清掉', async () => {
    const h = harness()
    await h.cache.open()
    h.onScan(async () => { throw new Error('扫描超时') })
    await h.cache.open() // 5 分钟内：本来不会重扫
    expect(h.calls.scan).toBe(1)

    await h.cache.rescan()
    expect(h.calls.scan).toBe(2)
    expect(names(h.cache)).toEqual(['svc-a'])
    expect(h.cache.refreshFailed.value).toBe(true)
    expect(h.cache.refreshing.value).toBe(false)

    h.onScan(async () => [{ name: 'svc-a', path: '/repos/svc-a' }])
    await h.cache.rescan()
    expect(h.cache.refreshFailed.value).toBe(false)
  })

  it('第一次就扫描失败：标出失败、没有清单；之后「重新扫描」能成功', async () => {
    const h = harness()
    h.onScan(async () => { throw new Error('目录不存在') })
    await h.cache.open()
    expect(h.cache.initialFailed.value).toBe(true)
    expect(h.cache.initialLoading.value).toBe(false)
    expect(names(h.cache)).toEqual([])

    h.onScan(async () => [{ name: 'svc-a', path: '/repos/svc-a' }])
    await h.cache.rescan()
    expect(h.cache.initialFailed.value).toBe(false)
    expect(names(h.cache)).toEqual(['svc-a'])
  })

  it('重扫时远端项目 / 分组取失败：这两部分沿用上一次的，清单照常更新', async () => {
    const h = harness()
    const cloned = (name: string): RemoteProject => ({
      id: 1, name, gitUrl: '', username: '', branch: '', localPath: `/remote/${name}`, fullPath: `/remote/${name}`,
      cloneStatus: 'CLONED', cloneError: null, lastSyncAt: null, authType: 'PASSWORD',
    })
    h.onRemote(async () => [cloned('remote-old')])
    h.onGroups(async () => [{ groupName: '订单', groupPattern: 'order', projectNames: ['svc-a'] }])
    await h.cache.open()
    expect(names(h.cache)).toEqual(['remote-old', 'svc-a'])

    h.advance(5 * MINUTE)
    h.onScan(async () => [{ name: 'svc-a', path: '/repos/svc-a' }, { name: 'svc-new', path: '/repos/svc-new' }])
    h.onRemote(async () => { throw new Error('网络错误') })
    h.onGroups(async () => { throw new Error('网络错误') })
    await h.cache.open()

    expect(h.cache.refreshFailed.value).toBe(false)
    expect(names(h.cache)).toEqual(['remote-old', 'svc-a', 'svc-new'])
    expect(h.cache.snapshot.value?.groups.map(g => g.groupName)).toEqual(['订单'])
  })
})

describe('扫描缓存：管理员改过项目目录配置之后', () => {
  it('缓存作废：哪怕清单很新，下次打开也重扫；扫成功后作废标记清掉', async () => {
    const h = harness()
    await h.cache.open()
    expect(h.cache.invalidated.value).toBe(false)

    h.cache.invalidate()
    expect(h.cache.invalidated.value).toBe(true)
    h.onScan(async () => [{ name: 'svc-after', path: '/repos/svc-after' }])
    const opened = h.cache.open()
    expect(h.calls.scan).toBe(2)
    expect(h.cache.refreshing.value).toBe(true)
    expect(names(h.cache)).toEqual(['svc-a'])
    await opened

    expect(names(h.cache)).toEqual(['svc-after'])
    expect(h.cache.invalidated.value).toBe(false)
    // 重新扫成功了，之后 5 分钟内又不用重扫
    await h.cache.open()
    expect(h.calls.scan).toBe(2)
  })

  it('重扫失败时作废标记留着：下次打开还会再试', async () => {
    const h = harness()
    await h.cache.open()
    h.onScan(async () => { throw new Error('扫描超时') })
    h.cache.invalidate()
    await h.cache.open()
    expect(h.calls.scan).toBe(2)
    expect(h.cache.invalidated.value).toBe(true)
  })

  it('扫描进行途中配置又被改了：这次的结果不算「已刷新」，下次打开还要再扫', async () => {
    const h = harness()
    await h.cache.open()
    const slow = deferred<unknown>()
    h.onScan(() => slow.promise)
    h.cache.invalidate()
    const opened = h.cache.open()
    h.cache.invalidate() // 正在扫的时候管理员又保存了一次
    slow.resolve([{ name: 'svc-a', path: '/repos/svc-a' }])
    await opened
    expect(h.cache.invalidated.value).toBe(true)

    h.onScan(async () => [{ name: 'svc-final', path: '/repos/svc-final' }])
    await h.cache.open()
    expect(h.calls.scan).toBe(3)
    expect(names(h.cache)).toEqual(['svc-final'])
    expect(h.cache.invalidated.value).toBe(false)
  })
})

describe('保存服务器配置成功 → 扫描缓存作废（请求层通知，api/settings.ts 不动）', () => {
  it('POST /settings/config 成功后缓存作废；读取配置、保存代理、业务失败都不算', async () => {
    vi.resetModules()
    await import('@/utils/request') // 重新导入以注册拦截器
    const { projectScanCache } = await import('../projectScanCache')
    expect(projectScanCache.invalidated.value).toBe(false)

    const onSuccess = mockAxios._successHandler!
    const respond = (method: string, url: string, data: unknown) =>
      onSuccess({ data, config: { method, url } } as AxiosResponse)

    respond('get', '/settings/config', { code: 200, message: 'success', data: {} })
    expect(projectScanCache.invalidated.value).toBe(false)
    respond('post', '/settings/proxy', { code: 200, message: 'success', data: null })
    expect(projectScanCache.invalidated.value).toBe(false)
    await expect(respond('post', '/settings/config', { code: 500, message: '保存失败', data: null })).rejects.toThrow('保存失败')
    expect(projectScanCache.invalidated.value).toBe(false)

    respond('post', '/settings/config', { code: 200, message: 'success', data: null })
    expect(projectScanCache.invalidated.value).toBe(true)
  })
})
