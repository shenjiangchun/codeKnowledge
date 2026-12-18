import request from '@/utils/request'

/**
 * 团队通讯录条目（GET /api/team/people）：只有 id / 用户名 / 姓名 / 角色 / 状态，不含口令等管理信息。
 * displayName 是给人看的姓名（2026-12-15 新加）；没填时是空串。**判断「是不是我 / 是不是作者」一律比 username**，姓名只用来显示。
 */
export interface Person {
  id: string
  username: string
  displayName: string
  role: string
  status: 'ACTIVE' | 'INVITED' | string
}

/**
 * GET /api/team/people/names 的返回：usernames / ids 只含填了姓名的人，键是用户名 / 用户 id（字符串）。
 * idUsernames 是用户 id → 用户名（没填姓名的人也在）：时间线里的指派事件只记了 id，页面拿它在姓名和用户名之间退回。
 */
export interface PeopleNames {
  usernames: Record<string, string>
  ids: Record<string, string>
  idUsernames?: Record<string, string>
}

export const peopleApi = {
  /** 模糊搜索：q 匹配用户名子串、姓名子串或精确 id；为空按用户名取前 limit 条。任意已登录成员可查。
   *  projectId 给定时只列该项目成员（P1-10：指派下拉不再混进全平台账号）。 */
  search(q: string, limit = 20, projectId?: string): Promise<Person[]> {
    return request.get('/team/people', { params: { q: q || undefined, limit, projectId: projectId || undefined } })
  },

  /**
   * 批量把用户名 / 用户 id 换成姓名（页面拿到一批后一次问齐，不要一个人查一次）。
   * 参数可重复：?username=a&username=b&id=1&id=2（request 实例的序列化配置就是不带下标的）。
   * 没填姓名的人不会出现在结果里，界面退回显示用户名。
   */
  names(usernames: string[], ids: Array<string | number> = []): Promise<PeopleNames> {
    const params: Record<string, string[]> = {}
    if (usernames.length) params.username = usernames
    if (ids.length) params.id = ids.map(String)
    if (!Object.keys(params).length) return Promise.resolve({ usernames: {}, ids: {} })
    return request.get('/team/people/names', { params })
  },
}
