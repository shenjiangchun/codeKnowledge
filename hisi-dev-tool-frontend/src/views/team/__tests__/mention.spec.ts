import { describe, expect, it } from 'vitest'
import { applyMention, filterMentionCandidates, mentionedUsernames, mentionAt } from '../mention'

describe('mentionAt：光标前是不是正在写一个 @', () => {
  it('@ 后面还没输入、输了一半都能识别', () => {
    expect(mentionAt('请 @', 3)).toEqual({ start: 3, query: '' })
    // start 是 @ 后面第一个字符的位置（'请 @zhao' 里 @ 在第 2 位，z 在第 3 位）
    expect(mentionAt('请 @zhao 看一下', 7)).toEqual({ start: 3, query: 'zhao' })
    expect(mentionAt('@', 1)).toEqual({ start: 1, query: '' })
  })

  it('光标不在 @ 词上、或者 @ 前面紧挨着字母数字（邮箱）时不算', () => {
    expect(mentionAt('请 @zhao 看一下', 13)).toBeNull()
    expect(mentionAt('请联系 a@b.com', 10)).toBeNull()
    expect(mentionAt('abc@zhao', 8)).toBeNull()
    expect(mentionAt('任何文字', 99)).toBeNull()
  })

  it('@ 后面只认用户名字符；出现了汉字或空格就算写完了', () => {
    expect(mentionAt('@zhao lei', 9)).toBeNull()
    expect(mentionAt('@赵', 2)).toBeNull()
  })
})

describe('applyMention：选了人以后插进正文的是用户名', () => {
  it('替换 @ 后面已输入的部分，光标跟在用户名后面；原本就有空格时不再多加', () => {
    expect(applyMention('请 @zh 看一下', 5, { start: 3, query: 'zh' }, 'zhaolei'))
      .toEqual({ text: '请 @zhaolei 看一下', caret: 10 })
    expect(applyMention('@', 1, { start: 1, query: '' }, 'chenchen'))
      .toEqual({ text: '@chenchen ', caret: 10 })
    expect(applyMention('@zh', 3, { start: 1, query: 'zh' }, 'chenchen'))
      .toEqual({ text: '@chenchen ', caret: 10 })
  })
})

describe('filterMentionCandidates：按姓名或用户名找', () => {
  const people = [
    { username: 'zhaolei', displayName: '赵雷' },
    { username: 'chenchen', displayName: '' },
    { username: 'lizhi', displayName: '李智' },
  ]

  it('关键字匹配姓名和用户名，不区分大小写', () => {
    expect(filterMentionCandidates(people, '赵').map(p => p.username)).toEqual(['zhaolei'])
    expect(filterMentionCandidates(people, 'ZHAO').map(p => p.username)).toEqual(['zhaolei'])
    expect(filterMentionCandidates(people, 'li').map(p => p.username)).toEqual(['lizhi'])
  })

  it('关键字为空时按原顺序取前几个；最多 limit 个', () => {
    expect(filterMentionCandidates(people, '')).toHaveLength(3)
    expect(filterMentionCandidates(people, '', 1)).toHaveLength(1)
  })
})

describe('mentionedUsernames：正文里 @ 到的人', () => {
  it('去重、跳过不足 2 个字符的、邮箱里的不算', () => {
    expect(mentionedUsernames('@zhaolei 和 @chenchen，再来一次 @zhaolei；@x 太短；a@b.com 不算'))
      .toEqual(['zhaolei', 'chenchen'])
    expect(mentionedUsernames('')).toEqual([])
  })
})
