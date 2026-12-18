import { defineStore } from 'pinia'
import { computed, ref, watch } from 'vue'
import { teamApi, type TeamMember, type TeamProject } from '@/api/team'
import { useAuthStore } from '@/stores/auth'

const KEY = 'hisi-team-project'

/**
 * 团队项目上下文（v7.0 体验补全）：全站唯一的「当前团队项目」。
 * 侧栏顶部的切换器、各团队页页头的下拉、?project= 深链都读写同一份状态，
 * 选一次处处生效——取代过去每个页面各带一个默认不选的下拉。
 *
 * 注意与顶栏「在看项目」（分析项目 = 代码仓库，管图谱/诊断的数据范围）是两个概念：
 * 团队项目管人、issue 与协作。
 */
export const useTeamStore = defineStore('team', () => {
  const authStore = useAuthStore()

  const projects = ref<TeamProject[]>([])
  const loaded = ref(false)
  const loading = ref(false)
  const currentId = ref<string>(localStorage.getItem(KEY) ?? '')
  const membership = ref<TeamMember | null>(null)

  /**
   * 在途的那一次清单加载（null = 没有）。
   * 存一个对象而不只存 Promise：异步体靠「inflight 还是不是我」认自己有没有被取代
   * （退出登录、后来的强制刷新）。这个对象必须在异步体开跑之前就登记好，
   * 所以 load() 是「先登记、再开跑」，不能写成「边开跑边赋值给一个常量」。
   */
  interface LoadRun { promise: Promise<void> }
  let inflight: LoadRun | null = null
  let membershipSeq = 0
  interface MembershipFetch { id: string; seq: number; promise: Promise<void> }
  let membershipInflight: MembershipFetch | null = null
  /** 当前登录态下「身份已落定」的项目 id（null = 还没有）：清单加载只等这一次，不重复发请求 */
  let membershipSettledFor: string | null = null

  const current = computed<TeamProject | null>(
    () => projects.value.find(p => p.id === currentId.value) ?? null)
  const hasProjects = computed(() => projects.value.length > 0)

  /** 能否管理当前项目（任命成员/建小队/指派/改优先级）：管理员或该项目负责人。 */
  const canManage = computed(() => authStore.isAdmin
    || (membership.value?.status === 'APPROVED' && membership.value.role === 'LEAD'))
  /** 是否当前项目的已批准成员（建单、评论等）。
   *  拍板（2026-12-18）：标准权限模型——管理员具备所有成员权限，不必再申请加入项目。 */
  const isMember = computed(() => authStore.isAdmin || membership.value?.status === 'APPROVED')

  function persist() {
    try {
      localStorage.setItem(KEY, currentId.value)
    } catch { /* quota exceeded — ignore */ }
  }

  async function fetchMembership(): Promise<void> {
    const id = currentId.value
    if (!id || !authStore.isLoggedIn) {
      membership.value = null
      membershipSettledFor = null
      return
    }
    // 同一项目的请求在途、而且它仍是最新的一次：直接等它（登录态就绪和清单加载会各触发一次，不重复发）。
    // 在途的那次如果已经过时（中间切过别的项目，它的响应回来会被丢弃），就不能等它，要重新发
    if (membershipInflight?.id === id && membershipInflight.seq === membershipSeq) return membershipInflight.promise
    const seq = ++membershipSeq
    const entry: MembershipFetch = { id, seq, promise: Promise.resolve() }
    entry.promise = (async () => {
      try {
        const m = await teamApi.myMembership(id)
        if (seq === membershipSeq) {
          membership.value = m
          membershipSettledFor = id
        }
      } catch {
        if (seq === membershipSeq) {
          membership.value = null
          membershipSettledFor = id
        }
      } finally {
        if (membershipInflight === entry) membershipInflight = null
      }
    })()
    membershipInflight = entry
    return entry.promise
  }

  /**
   * 等当前项目的身份落定：已落定的直接过；在途且仍是最新的那次，fetchMembership 会直接等它；
   * 都没有才发一次请求。
   * 页面拿 load() 的返回当「就绪」，紧接着就要读 isMember / canManage（建单、指派的按钮、
   * 命令面板的「落地即新建」）——身份还悬着时读到的是「不是成员」，会把能做的事判成不能做。
   */
  async function settleMembership(): Promise<void> {
    const id = currentId.value
    if (!id || !authStore.isLoggedIn) return
    if (membershipSettledFor === id) return
    await fetchMembership()
  }

  /**
   * 没有可用 remembered 项目时默认落到哪个：自己是已批准成员的项目（按清单顺序第一个），
   * 没有才轮到第一个可见项目。
   * 只按「第一个可见」会出事：库里只要有一个全员可见的项目排在前面，新成员一进来就被放进
   * 一个自己不属于的项目，上手清单还提示他「加入一个团队项目」。
   */
  async function pickDefault(list: TeamProject[]): Promise<string> {
    if (!list.length) return ''
    try {
      const mine = await teamApi.listMyMemberships()
      const approved = new Set(mine.filter(m => m.status === 'APPROVED').map(m => m.projectId))
      const joined = list.find(p => approved.has(p.id))
      if (joined) return joined.id
    } catch {
      /* 身份查不到：退回第一个可见项目 */
    }
    return list[0].id
  }

  async function load(force = false): Promise<void> {
    if (loaded.value && !force) return
    if (inflight && !force) return inflight.promise
    const run: LoadRun = { promise: Promise.resolve() }
    // 先登记、再开跑：异步体开头的请求如果同步就抛了（根本没等到第一个 await 就走到收尾），
    // 收尾判断也要能认出「这是当前这一次」
    inflight = run
    loading.value = true
    run.promise = runLoad(run)
    return run.promise
  }

  async function runLoad(run: LoadRun): Promise<void> {
    /** 这一次加载还作数吗：退出登录会清掉 inflight，强制刷新会换成新的一次 */
    const isCurrent = () => inflight === run
    try {
      const list = await teamApi.listProjects()
      // 等待期间退出登录（或换了账号）：这份清单属于上一个登录态，丢弃，不写回来
      if (!isCurrent()) return
      projects.value = list
      loaded.value = true
      // 记住的项目已不可见（被移出/删除、第一次来）时挑一个默认的
      // （身份不在这里取：下面那个 watch 盯着 currentId 和登录态，变了才取，避免一次进页面发两遍）
      if (!projects.value.some(p => p.id === currentId.value)) {
        const picked = await pickDefault(projects.value)
        // 挑默认项目期间被取代（强制刷新、退出登录）：不再改当前项目，
        // 否则旧清单挑出来的项目会盖掉新一次的结果，还被记进 localStorage
        if (!isCurrent()) return
        currentId.value = picked
      }
      persist()
      await settleMembership()
    } catch {
      /* 清单拉取失败：保留旧值，页面自行提示 */
    } finally {
      // 只有「当前这一次」才收尾：被作废的那次（退出登录后又登录、或被刷新取代）不许把新请求的状态抹掉
      if (isCurrent()) {
        loading.value = false
        inflight = null
      }
    }
  }

  function setCurrent(id: string) {
    currentId.value = id
    persist()
  }

  /** 新建/删除项目、成员变动后刷新清单（保持当前选择不变）；「我在当前项目里的身份」一并重取。 */
  async function refresh() {
    await load(true)
    await fetchMembership()
  }

  // ── 跨页请求：首页「我负责的 issue」点一条 → Issues 页落地打开它的详情 ──
  // 不走 ?issue= 查询参数：页面按 fullPath 缓存，带参数会多存一份实例
  const openIssueRequest = ref<string | null>(null)

  function requestOpenIssue(issueId: string | number) {
    openIssueRequest.value = String(issueId)
  }

  /** 取走即清空；只有目标页（Issues）在挂载/回到前台时调用。 */
  function consumeOpenIssue(): string | null {
    const id = openIssueRequest.value
    openIssueRequest.value = null
    return id
  }

  // 切换项目、登录态就绪/失效时重取「我在这个项目里的身份」（唯一的触发点）
  watch([currentId, () => authStore.isLoggedIn], ([id, loggedIn]) => {
    if (id && loggedIn) {
      fetchMembership()
    } else {
      // 退出登录（或没有当前项目）：在途的身份请求作废，回来也不写
      membershipSeq++
      membershipInflight = null
      membership.value = null
      membershipSettledFor = null
    }
  }, { immediate: true })
  // 登录后拉一次团队项目清单（唯一的触发点）。监听放在 store 里而不是某个组件里（P18）：
  // 窗口 ≤1024px 时侧栏折叠成图标轨，切换器不渲染——监听原先写在切换器里，登录后就没人拉清单，
  // 首页显示「还没有加入团队项目」。store 不关心界面长什么样：登录态一出现就拉，退出登录就清空。
  watch(() => authStore.isLoggedIn, (loggedIn) => {
    if (loggedIn) {
      load()
    } else {
      // 退出登录：在途的那次清单加载作废（它回来后发现自己已不是当前这一次，什么都不写）
      inflight = null
      loading.value = false
      loaded.value = false
      projects.value = []
    }
  }, { immediate: true })
  // 其它标签页切换了团队项目时同步过来
  if (typeof window !== 'undefined') {
    window.addEventListener('storage', (e) => {
      if (e.key === KEY && (e.newValue ?? '') !== currentId.value) currentId.value = e.newValue ?? ''
    })
  }

  return {
    projects, loaded, loading, currentId, current, hasProjects, membership, canManage, isMember,
    load, setCurrent, refresh, fetchMembership, requestOpenIssue, consumeOpenIssue,
  }
})
