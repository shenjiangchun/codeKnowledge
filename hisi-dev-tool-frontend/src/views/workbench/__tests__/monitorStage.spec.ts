import { describe, expect, it } from 'vitest'
import { followingStageIndex } from '../monitorStage'

describe('运行监视器跟随运行时选中的阶段', () => {
  it('跑完的运行（stageIndex 等于阶段数）落在最后一个阶段，不再越界', () => {
    // 2026-12-20 真机：run #25 DONE 时 stageIndex=8、阶段 8 个，监视器标题空白、面板写着「该阶段还没有产物」
    expect(followingStageIndex(8, 8)).toBe(7)
    expect(followingStageIndex(7, 8)).toBe(7)
  })

  it('运行中停在哪个阶段就选哪个', () => {
    expect(followingStageIndex(0, 8)).toBe(0)
    expect(followingStageIndex(3, 8)).toBe(3)
  })

  it('缺省、负数、不是数字、一个阶段都没有：都落在第一个', () => {
    expect(followingStageIndex(undefined, 8)).toBe(0)
    expect(followingStageIndex(null, 8)).toBe(0)
    expect(followingStageIndex(-2, 8)).toBe(0)
    expect(followingStageIndex('abc' as unknown as number, 8)).toBe(0)
    expect(followingStageIndex(5, 0)).toBe(0)
    expect(followingStageIndex(5, undefined as unknown as number)).toBe(0)
  })

  it('后端的 long 到前端可能是字符串，按数字比', () => {
    expect(followingStageIndex('8' as unknown as number, 8)).toBe(7)
  })
})
