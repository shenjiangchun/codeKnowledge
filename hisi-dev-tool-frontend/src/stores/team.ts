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

  let pending: Promise<void> | null = null
  let membershipSeq = 0
  let membershipInflight: { id: string; promise: Promise<void> } | null = null

  const current = computed<TeamProject | null>(
    () => projects.value.find(p => p.id === currentId.value) ?? null)
  const hasProjects = computed(() => projects.value.length > 0)

  /** 能否管理当前项目（任命成员/建小队/指派/改优先级）：管理员或该项目负责人。 */
  const canManage = computed(() => authStore.isAdmin
    || (membership.value?.status === 'APPROVED' && membership.value.role === 'LEAD'))
  /** 是否当前项目的已批准成员（建单、评论等）。 */
  const isMember = computed(() => membership.value?.status === 'APPROVED')

  function persist() {
    try {
      localStorage.setItem(KEY, currentId.value)
    } catch { /* quota exceeded — ignore */ }
  }

  async function fetchMembership(): Promise<void> {
    const id = currentId.value
    if (!id || !authStore.isLoggedIn) {
      membership.value = null
      return
    }
    // 登录态就绪和清单加载会各触发一次：同一项目的请求还在途就不重复发
    if (membershipInflight?.id === id) return membershipInflight.promise
    const seq = ++membershipSeq
    const entry: { id: string; promise: Promise<void> } = { id, promise: Promise.resolve() }
    entry.promise = (async () => {
      try {
        const m = await teamApi.myMembership(id)
        if (seq === membershipSeq) membership.value = m
      } catch {
        if (seq === membershipSeq) membership.value = null
      } finally {
        if (membershipInflight === entry) membershipInflight = null
      }
    })()
    membershipInflight = entry
    return entry.promise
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
    if (pending && !force) return pending
    loading.value = true
    pending = (async () => {
      try {
        projects.value = await teamApi.listProjects()
        loaded.value = true
        // 记住的项目已不可见（被移出/删除、第一次来）时挑一个默认的
        // （身份不在这里取：下面那个 watch 盯着 currentId 和登录态，变了才取，避免一次进页面发两遍）
        if (!projects.value.some(p => p.id === currentId.value)) {
          currentId.value = await pickDefault(projects.value)
        }
        persist()
      } catch {
        /* 清单拉取失败：保留旧值，页面自行提示 */
      } finally {
        loading.value = false
        pending = null
      }
    })()
    return pending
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
      membership.value = null
    }
  }, { immediate: true })
  watch(() => authStore.isLoggedIn, (v) => {
    if (!v) {
      loaded.value = false
      projects.value = []
    }
  })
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
