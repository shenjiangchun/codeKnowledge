import request from '@/utils/request'

export interface TeamProject {
  id: string
  name: string
}

export const teamApi = {
  /** 团队项目注册表（登录可见；具体项目归属由控制器裁决）。 */
  listProjects(): Promise<TeamProject[]> {
    return request.get('/team/projects')
  }
}
