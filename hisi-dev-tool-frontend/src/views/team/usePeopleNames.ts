import { ref, watch } from 'vue'
import { peopleApi, type Person } from '@/api/people'
import { useAuthStore } from '@/stores/auth'
import { PeopleNameCache } from './peopleNames'

/**
 * 用户名 / id → 姓名的响应式包装（全站共用一份缓存：Issue、首页、小队、文档、收件箱都从这里取）。
 * 用法：
 *   const names = usePeopleNames()
 *   watch(() => rows.value, r => names.ensure(r.map(x => x.assigneeName)), { immediate: true })
 *   {{ names.nameOf(row.assigneeName) }}
 * 模板里调用 nameOf / nameById / hintOf 会依赖 tick，缓存更新后自动重新渲染。
 */
const cache = new PeopleNameCache(
  (usernames, ids) => peopleApi.names(usernames, ids),
  () => peopleApi.search('', 50),
)

/** 缓存内容变了的代次：模板里读到它才会跟着重新渲染 */
const tick = ref(cache.getVersion())

export function usePeopleNames() {
  const authStore = useAuthStore()
  // 换了登录人：上一个人查到的姓名不带给下一个人
  watch(() => authStore.username, (now, before) => {
    if (before && now !== before) {
      cache.clear()
      tick.value = cache.getVersion()
    }
  })

  function sync() {
    tick.value = cache.getVersion()
  }

  /** 把这批用户名 / id 查齐（同一时刻多次调用只发一个请求） */
  async function ensure(
    usernames: Array<string | number | null | undefined> = [],
    ids: Array<string | number | null | undefined> = [],
  ): Promise<void> {
    await cache.ensure(usernames, ids)
    sync()
  }

  /** 有姓名显示姓名，没姓名显示用户名 */
  function nameOf(username: string | number | null | undefined): string {
    tick.value
    return cache.nameOf(username)
  }

  /** 悬停提示：有姓名时是 @用户名，没有姓名是空串 */
  function hintOf(username: string | null | undefined): string {
    tick.value
    return cache.hintOf(username)
  }

  function nameById(id: string | number | null | undefined, fallback = ''): string {
    tick.value
    return cache.nameById(id, fallback)
  }

  /** 用户 id → 姓名的映射：issueEventText 的 names 参数 */
  function idNames(): ReadonlyMap<string, string> {
    tick.value
    return cache.idNames
  }

  /** 页面本来就拿到了带姓名的人（通讯录、小队成员）：直接记下 */
  function prime(people: Array<Pick<Person, 'id' | 'username' | 'displayName'>>): void {
    cache.prime(people)
    sync()
  }

  return { tick, ensure, nameOf, hintOf, nameById, idNames, prime }
}
