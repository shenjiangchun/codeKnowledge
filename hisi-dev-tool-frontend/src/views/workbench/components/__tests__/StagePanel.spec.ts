import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import StagePanel from '../StagePanel.vue'

describe('StagePanel E2E 基线对照展示', () => {
  it('有 comparison 时渲染修复前/修复后/对照结论表与汇总栏', () => {
    const wrapper = mount(StagePanel, {
      props: {
        stageKey: 'e2e',
        stageLabel: '全链路 E2E',
        item: null,
        output: {
          steps: ['构建：通过', '基线对照：已修复 1，既有故障 1（不阻断）'],
          comparisonSummary: {
            total: 2,
            fixed: 1,
            alreadyPassed: 0,
            newPassed: 0,
            preExistingFailure: 1,
            regression: 0,
            stillFailing: 0,
          },
          comparison: [
            {
              name: '修复 createUser',
              request: 'POST /api/users',
              source: 'spec',
              expected: '200',
              beforePassed: false,
              beforeStatus: 500,
              afterPassed: true,
              afterStatus: 200,
              verdict: 'FIXED',
              blocking: false,
            },
            {
              name: '合入分析 · getUser',
              request: 'GET /api/users/1',
              source: 'merge-analysis',
              expected: '2xx/4xx',
              beforePassed: false,
              beforeStatus: 500,
              afterPassed: false,
              afterStatus: 500,
              verdict: 'PRE_EXISTING_FAILURE',
              blocking: false,
            },
          ],
        },
      },
    })

    const text = wrapper.text()
    expect(text).toContain('基线对照（修复前 vs 修复后）')
    expect(text).toContain('已修复 1')
    expect(text).toContain('既有故障 1（不阻断）')
    expect(text).toContain('POST /api/users')
    expect(text).toContain('已修复')
    expect(text).toContain('既有故障（不阻断）')
    expect(wrapper.findAll('tbody tr')).toHaveLength(2)
  })

  it('无 comparison 的历史旧运行仍平滑回退到 apiResults 列表', () => {
    const wrapper = mount(StagePanel, {
      props: {
        stageKey: 'e2e',
        stageLabel: '全链路 E2E',
        item: null,
        output: {
          steps: ['构建：通过'],
          apiResults: [
            { name: '旧用例', request: 'GET /api/ping', status: 200, expected: '2xx', passed: true },
          ],
        },
      },
    })

    expect(wrapper.text()).toContain('API 用例')
    expect(wrapper.text()).toContain('旧用例')
    expect(wrapper.text()).not.toContain('基线对照（修复前 vs 修复后）')
  })
})
