import request from '@/utils/request'

/** 团队通讯录条目（GET /api/team/people）：只有 id/用户名/角色/状态，不含口令等管理信息。 */
export interface Person {
  id: string
  username: string
  role: string
  status: 'ACTIVE' | 'INVITED' | string
}

export const peopleApi = {
  /** 模糊搜索：q 匹配用户名子串或精确 id；为空按用户名取前 limit 条。任意已登录成员可查。 */
  search(q: string, limit = 20): Promise<Person[]> {
    return request.get('/team/people', { params: { q: q || undefined, limit } })
  },
}
