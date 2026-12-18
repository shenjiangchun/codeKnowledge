import type { Person, PeopleNames } from '@/api/people'

/**
 * 用户名 / 用户 id → 姓名的缓存（v7 试用 S4：成员之间只认得一串账号名）。
 *
 * 页面拿到一批用户名和 id 后调一次 {@link PeopleNameCache.ensure}：只问一次接口，
 * 并发的调用合并成一个请求；查过的人（包括查过但没填姓名的）记下来，不再重复问。
 * 纯逻辑，不依赖 Vue：界面层用 usePeopleNames 包一层响应式。
 *
 * 铁律：姓名只用来显示。「是不是我 / 是不是作者 / 是不是负责人」一律比 username。
 */
export type NamesFetcher = (usernames: string[], ids: string[]) => Promise<PeopleNames>

/** 查不到时的兜底来源：通讯录（只在前面的批量接口没覆盖到时才用，最多拉一次） */
export type DirectoryFetcher = () => Promise<Person[]>

export class PeopleNameCache {
  private readonly usernames = new Map<string, string>()
  private readonly ids = new Map<string, string>()
  /** 已经问过的键（'u:alice' / 'i:7'）：没填姓名的人也会记上，免得每次渲染都再问一遍 */
  private readonly asked = new Set<string>()
  private askedDirectory = false
  private inflight: Promise<void> | null = null
  private queuedUsernames = new Set<string>()
  private readonly queuedIds = new Set<string>()
  /** 缓存内容变了的代次：界面层据此重新渲染 */
  private version = 0
  private readonly fetchNames: NamesFetcher
  private readonly fetchDirectory: DirectoryFetcher

  constructor(
    fetchNames: NamesFetcher,
    fetchDirectory: DirectoryFetcher = () => Promise.resolve([]),
  ) {
    this.fetchNames = fetchNames
    this.fetchDirectory = fetchDirectory
  }

  /** 用户 id → 姓名的只读视图（时间线的指派事件记的是用户 id） */
  get idNames(): ReadonlyMap<string, string> {
    return this.ids
  }

  getVersion(): number {
    return this.version
  }

  /** 有姓名就用姓名；没查到、没填都退回用户名本身 */
  nameOf(username: string | number | null | undefined): string {
    const key = (username ?? '').toString().trim()
    if (!key) return ''
    return this.usernames.get(key) || key
  }

  /** 悬停提示：有姓名时提示 @用户名（让人知道该 @ 谁），没有姓名就不提示 */
  hintOf(username: string | null | undefined): string {
    const key = (username ?? '').trim()
    return key && this.usernames.has(key) ? `@${key}` : ''
  }

  /** 按用户 id 取姓名：没有就返回 fallback */
  nameById(id: string | number | null | undefined, fallback = ''): string {
    const key = (id ?? '').toString().trim()
    if (!key) return fallback
    return this.ids.get(key) ?? fallback
  }

  /** 页面本来就拿到了带姓名的人（如通讯录搜索结果、小队成员）：直接记下，省一次请求 */
  prime(people: Array<Pick<Person, 'id' | 'username' | 'displayName'>>): void {
    let changed = false
    for (const p of people) {
      changed = this.put(String(p.id), p.username, p.displayName) || changed
    }
    if (changed) this.version++
  }

  private put(id: string, username: string, name: string | null | undefined): boolean {
    const has = Boolean(name && name.trim())
    const uKey = `u:${username}`
    const iKey = `i:${id}`
    let changed = false
    if (has && this.usernames.get(username) !== name) {
      this.usernames.set(username, name as string)
      changed = true
    }
    if (has && this.ids.get(id) !== name) {
      this.ids.set(id, name as string)
      changed = true
    }
    // 没填姓名也要记「问过了」；但通讯录没带姓名列时不能当真（旧数据可能后来填了）
    if (this.asked.has(uKey) && this.asked.has(iKey)) return changed
    this.asked.add(uKey)
    this.asked.add(iKey)
    return true
  }

  /**
   * 把这批用户名 / id 查齐。同一时刻的多次调用合并成一个请求；
   * 接口失败不抛（界面退回显示用户名），下次有需要再问。
   */
  ensure(
    usernames: Array<string | number | null | undefined> = [],
    ids: Array<string | number | null | undefined> = [],
  ): Promise<void> {
    for (const raw of usernames) {
      const key = (raw ?? '').toString().trim()
      if (key && !this.asked.has(`u:${key}`)) this.queuedUsernames.add(key)
    }
    for (const raw of ids) {
      const key = (raw ?? '').toString().trim()
      // '0' 是「未指派」的记号，不是人
      if (key && key !== '0' && !this.asked.has(`i:${key}`)) this.queuedIds.add(key)
    }
    if (!this.queuedUsernames.size && !this.queuedIds.size) return this.inflight ?? Promise.resolve()
    if (this.inflight) return this.inflight
    // 等接口的时候又有人排进来的，接着问；全部问完才放开（后来的人等的是同一个 Promise）
    const run = (): Promise<void> => this.flush().then(() => {
      if (this.queuedUsernames.size || this.queuedIds.size) return run()
    })
    // 晚一个微任务再开始：同一拍里多个组件各自调 ensure（一页里好几个人名同时挂载），合成一个请求
    this.inflight = Promise.resolve().then(run).finally(() => {
      this.inflight = null
    })
    return this.inflight
  }

  private async flush(): Promise<void> {
    // 循环：等接口的时候又有人排队进来，接着问，直到没有新的
    while (this.queuedUsernames.size || this.queuedIds.size) {
      const usernames = [...this.queuedUsernames]
      const ids = [...this.queuedIds]
      this.queuedUsernames = new Set()
      this.queuedIds.clear()
      for (const u of usernames) this.asked.add(`u:${u}`)
      for (const i of ids) this.asked.add(`i:${i}`)
      let names: PeopleNames = { usernames: {}, ids: {} }
      try {
        names = await this.fetchNames(usernames, ids)
      } catch {
        // 失败：把「问过了」撤回，下次有需要再问
        for (const u of usernames) this.asked.delete(`u:${u}`)
        for (const i of ids) this.asked.delete(`i:${i}`)
        continue
      }
      this.apply(usernames, ids, names)
    }
    // 批量接口只回填了姓名的人：还有 id 不知道是谁（时间线里的指派事件）时，用通讯录补用户名
    await this.resolveLeftoverIds()
  }

  private apply(usernames: string[], ids: string[], names: PeopleNames): void {
    let changed = false
    for (const u of usernames) {
      const name = names.usernames?.[u]
      if (name) changed = this.put('', u, name) || changed
    }
    // 接口回的 id 表里是「id → 姓名」；不知道 username 没关系，姓名按 id 就能显示
    for (const i of ids) {
      const name = names.ids?.[i]
      if (name) {
        this.ids.set(i, name)
        changed = true
      } else if (names.idUsernames?.[i]) {
        // 没填姓名：接口同时给了这个 id 的用户名，按 id 显示用户名，不用再拉通讯录对
        this.ids.set(i, names.idUsernames[i])
        changed = true
      }
    }
    if (changed) this.version++
  }

  /** 批量接口没给出姓名的 id：拉一次通讯录，至少把用户名对上（时间线里不再出现「成员#42」） */
  private async resolveLeftoverIds(): Promise<void> {
    if (this.askedDirectory) return
    const unresolved = [...this.asked].filter(k => k.startsWith('i:') && !this.ids.has(k.slice(2)))
    if (!unresolved.length) return
    this.askedDirectory = true
    let people: Person[] = []
    try {
      people = await this.fetchDirectory()
    } catch {
      return
    }
    let changed = false
    for (const p of people) {
      changed = this.put(String(p.id), p.username, p.displayName) || changed
    }
    // 通讯录里有这个 id、但没填姓名：记下用户名，时间线显示用户名
    for (const key of unresolved) {
      const id = key.slice(2)
      if (this.ids.has(id)) continue
      const hit = people.find(p => String(p.id) === id)
      if (hit) {
        this.ids.set(id, hit.username)
        changed = true
      }
    }
    if (changed) this.version++
  }

  clear(): void {
    this.usernames.clear()
    this.ids.clear()
    this.asked.clear()
    this.askedDirectory = false
    this.queuedUsernames = new Set()
    this.queuedIds.clear()
    this.version++
  }
}
