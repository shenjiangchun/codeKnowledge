import request from '@/utils/request'

/** 一个仓库的 v8 稳定身份（GET /api/v8/identity）。 */
export interface IdentityRepo {
  repoId: string
  projectId: string
  projectKey: string
  projectName: string
  repositoryKey: string
  repositoryName: string
  canonicalRoot: string
  gitBranchDefault: string
  primary: boolean
  sourceGroupAppId?: string | null
}

export interface IdentityInfo {
  /** id 模式：后端作用域键是 repoId；path 模式：未迁移旧库，作用域键仍是物理路径 */
  mode: 'id' | 'path'
  repos: IdentityRepo[]
}

export function getIdentity(): Promise<IdentityInfo> {
  return request.get('/v8/identity') as Promise<IdentityInfo>
}
