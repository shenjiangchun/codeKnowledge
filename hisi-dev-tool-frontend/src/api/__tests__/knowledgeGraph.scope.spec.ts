import { beforeEach, describe, expect, it, vi } from 'vitest'

const mocks = vi.hoisted(() => ({ get: vi.fn() }))
vi.mock('@/utils/request', () => ({ default: { get: mocks.get } }))

import { knowledgeGraphApi } from '../knowledgeGraph'

describe('knowledgeGraphApi 多仓消歧参数（scope/projectPath）', () => {
  beforeEach(() => {
    mocks.get.mockReset()
    mocks.get.mockResolvedValue({})
  })

  it('root-entries 与 callees-tree 透传 nodeId + projectPath，且保留旧调用不传 scope', async () => {
    await knowledgeGraphApi.getRootEntries('com.x.C', 'go', ['repo_a', 'repo_b'], false, { nodeId: 'n1', projectPath: 'repo_a' })
    expect(mocks.get).toHaveBeenLastCalledWith('/v2/knowledge-graph/root-entries', {
      params: {
        className: 'com.x.C', methodName: 'go', projectPaths: ['repo_a', 'repo_b'],
        crossService: false, nodeId: 'n1', projectPath: 'repo_a',
      },
    })
    await knowledgeGraphApi.getCalleesTree('com.x.C', 'go', ['repo_a', 'repo_b'], 5, undefined, { nodeId: 'n1', projectPath: 'repo_a' })
    expect(mocks.get).toHaveBeenLastCalledWith('/v2/knowledge-graph/callees-tree', {
      params: {
        className: 'com.x.C', methodName: 'go', projectPaths: ['repo_a', 'repo_b'],
        maxDepth: 5, nodeId: 'n1', projectPath: 'repo_a',
      },
    })
    await knowledgeGraphApi.getRootEntries('com.x.C', 'go', ['repo_a'])
    const legacy = mocks.get.mock.calls.at(-1)![1].params
    expect(legacy.nodeId).toBeUndefined()
    expect(legacy.projectPath).toBeUndefined()
  })

  it('by-key / graph / by-class 透传 projectPath 收窄', async () => {
    await knowledgeGraphApi.getCallChainByKey('DELETE /api/sessions/{id}', ['repo_a', 'repo_b'], undefined, 'repo_a')
    expect(mocks.get).toHaveBeenLastCalledWith('/v2/knowledge-graph/call-chain/by-key', {
      params: { entryKey: 'DELETE /api/sessions/{id}', projectPaths: ['repo_a', 'repo_b'], projectPath: 'repo_a' },
    })
    await knowledgeGraphApi.getCallChainGraph('DELETE /api/sessions/{id}', ['repo_a', 'repo_b'], true, 50, undefined, 'repo_a')
    expect(mocks.get).toHaveBeenLastCalledWith('/v2/knowledge-graph/call-chain/graph', {
      params: {
        entryKey: 'DELETE /api/sessions/{id}', projectPaths: ['repo_a', 'repo_b'],
        includeCycles: true, maxDepth: 50, projectPath: 'repo_a',
      },
    })
    await knowledgeGraphApi.getMethodsByClass('com.x.C', ['repo_a', 'repo_b'], 'repo_a')
    expect(mocks.get).toHaveBeenLastCalledWith('/v2/knowledge-graph/method/by-class', {
      params: { className: 'com.x.C', projectPaths: ['repo_a', 'repo_b'], projectPath: 'repo_a' },
    })
  })
})
