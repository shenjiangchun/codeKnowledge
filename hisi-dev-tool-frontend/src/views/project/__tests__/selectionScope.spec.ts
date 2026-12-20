import { describe, expect, it } from 'vitest'
import { samePath, selectedOutsideList, selectionScopeHint } from '../selectionScope'

describe('分析项目页：已选项目落在哪个清单里（最终轮 #18）', () => {
  it('路径不分斜杠方向、不分大小写；空路径不算相同', () => {
    expect(samePath('C:\\tmp\\p6-project', 'c:/TMP/p6-project')).toBe(true)
    expect(samePath('C:/tmp/p6-project/', 'C:/tmp/p6-project')).toBe(true)
    expect(samePath('C:/tmp/p6-project', 'C:/tmp/p6-project-2')).toBe(false)
    expect(samePath('', '')).toBe(false)
    expect(samePath(undefined, undefined)).toBe(false)
  })

  it('不在本地清单里的已选项目被挑出来，保持原顺序', () => {
    const local = ['C:/Users/me/projects/codeKnowledge', 'C:/Users/me/projects/hisi-dev-tool']
    expect(selectedOutsideList(['C:/tmp/p6-project', 'C:\\Users\\me\\PROJECTS\\codeKnowledge', 'C:/tmp/p5-project'], local))
      .toEqual(['C:/tmp/p6-project', 'C:/tmp/p5-project'])
    expect(selectedOutsideList(['C:/Users/me/projects/codeKnowledge'], local)).toEqual([])
  })

  it('已选项目都在本地清单里：不用加提示（远端清单读没读出来都一样）', () => {
    expect(selectionScopeHint(['C:/a'], ['C:/a'], null)).toBe('')
    expect(selectionScopeHint(['C:/a'], ['C:/a'], ['C:/b'])).toBe('')
    expect(selectionScopeHint([], ['C:/a'], null)).toBe('')
  })

  it('已选项目不在本地清单里：远端清单没读出来先去读', () => {
    expect(selectionScopeHint(['C:/tmp/p6-project'], ['C:/a'], null)).toBe('load-remote')
  })

  it('它在远端清单里（已克隆的远端项目）：提示去远端页签', () => {
    expect(selectionScopeHint(['C:/tmp/p6-project'], ['C:/a'], ['C:\\tmp\\p6-project', 'D:/x'])).toBe('remote-tab')
    // 一部分在远端、一部分两边都没有：以「在远端」为主
    expect(selectionScopeHint(['C:/tmp/p6-project', 'E:/gone'], ['C:/a'], ['C:/tmp/p6-project'])).toBe('remote-tab')
  })

  it('两个清单里都没有（目录配置变了 / 仓库被移走）：照旧分析，说清楚怎么换', () => {
    expect(selectionScopeHint(['E:/gone'], ['C:/a'], [])).toBe('not-in-list')
    expect(selectionScopeHint(['E:/gone'], ['C:/a'], ['C:/b'])).toBe('not-in-list')
  })
})
