import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { IdentityInfo } from '@/api/identity'

const mockGetIdentity = vi.hoisted(() => vi.fn<() => Promise<IdentityInfo>>())

vi.mock('@/api/identity', () => ({
  getIdentity: mockGetIdentity,
}))

import {
  displayNameOfScope,
  loadIdentity,
  repoById,
  repoByPath,
  resetIdentityCatalog,
  scopeKeyOfPath,
  scopeKeysForPaths,
} from '../identityCatalog'

const idInfo: IdentityInfo = {
  mode: 'id',
  repos: [
    {
      repoId: 'repo_aaa',
      projectId: 'p1',
      projectKey: 'team-one',
      projectName: '团队项目',
      repositoryKey: 'rk1',
      repositoryName: 'alpha-web',
      canonicalRoot: 'D:\\proj\\alpha',
      gitBranchDefault: 'master',
      primary: true,
    },
    {
      repoId: 'repo_bbb',
      projectId: 'p1',
      projectKey: 'team-one',
      projectName: '团队项目',
      repositoryKey: 'rk2',
      repositoryName: 'alpha-server',
      canonicalRoot: 'D:/proj/alpha-server',
      gitBranchDefault: 'main',
      primary: false,
    },
  ],
}

describe('v8 身份目录（前端）', () => {
  beforeEach(() => {
    resetIdentityCatalog()
    mockGetIdentity.mockReset()
  })

  it('id 模式下把物理路径（大小写/反斜杠不敏感）映射成 repoId', async () => {
    mockGetIdentity.mockResolvedValue(idInfo)
    await loadIdentity()
    expect(scopeKeyOfPath('d:/proj/ALPHA')).toBe('repo_aaa')
    expect(scopeKeyOfPath('D:\\proj\\alpha\\')).toBe('repo_aaa')
    expect(scopeKeyOfPath('repo_bbb')).toBe('repo_bbb')
    expect(scopeKeyOfPath('D:/proj/unknown')).toBe('D:/proj/unknown')
    expect(scopeKeysForPaths(['D:/proj/alpha', 'D:\\proj\\alpha', 'D:/proj/alpha-server']))
      .toEqual(['repo_aaa', 'repo_bbb'])
  })

  it('提供 repoId ↔ 展示名 / 项目查询', async () => {
    mockGetIdentity.mockResolvedValue(idInfo)
    await loadIdentity()
    expect(repoById('repo_aaa')?.repositoryName).toBe('alpha-web')
    expect(repoByPath('d:/proj/alpha')?.repoId).toBe('repo_aaa')
    expect(displayNameOfScope('repo_aaa')).toBe('团队项目 / alpha-web')
    expect(displayNameOfScope('repo_xxx')).toBe('repo_xxx')
  })

  it('path 模式（未迁移旧库）保持路径原样、不替换成 repoId', async () => {
    mockGetIdentity.mockResolvedValue({ mode: 'path', repos: idInfo.repos })
    await loadIdentity()
    expect(scopeKeyOfPath('D:/proj/alpha')).toBe('D:/proj/alpha')
    expect(scopeKeyOfPath('D:\\proj\\alpha\\')).toBe('D:/proj/alpha')
  })

  it('接口失败时退化为路径透传，不抛错', async () => {
    mockGetIdentity.mockRejectedValue(new Error('network'))
    await loadIdentity()
    expect(scopeKeyOfPath('D:/proj/alpha')).toBe('D:/proj/alpha')
    expect(displayNameOfScope('repo_aaa')).toBe('repo_aaa')
  })
})
