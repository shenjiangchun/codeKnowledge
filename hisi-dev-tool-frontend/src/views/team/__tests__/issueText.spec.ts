import { describe, expect, it } from 'vitest'
import {
  displayName, issueEventText, issueRefTitle, priorityLabel, priorityTagType, shortUuid, splitIssueRefs,
  statusLabel, statusTagType, typeLabel, typeTagType,
} from '../issueText'

describe('状态 / 优先级 / 类型：界面上一律中文', () => {
  it('状态', () => {
    expect(statusLabel('todo')).toBe('待办')
    expect(statusLabel('in_progress')).toBe('进行中')
    expect(statusLabel('in_review')).toBe('评审中')
    expect(statusLabel('done')).toBe('已完成')
    expect(statusLabel('backlog')).toBe('待规划')
    expect(statusLabel('whatever')).toBe('whatever')
    expect(statusLabel(null)).toBe('')
  })

  it('优先级和类型', () => {
    expect(priorityLabel('urgent')).toBe('紧急')
    expect(typeLabel('task')).toBe('任务')
    expect(typeLabel('debt')).toBe('技术债')
    expect(typeLabel(undefined)).toBe('任务')
  })

  it('标签颜色', () => {
    expect(statusTagType('done')).toBe('success')
    expect(statusTagType('todo')).toBe('danger')
    expect(priorityTagType('urgent')).toBe('danger')
    expect(typeTagType('debt')).toBe('warning')
    expect(typeTagType('unknown')).toBe('info')
  })

  it('「#12 标题」', () => {
    expect(issueRefTitle({ identifier: 12, title: '登录报错' })).toBe('#12 登录报错')
  })
})

describe('splitIssueRefs：评论里的 #12 交给界面渲染成链接', () => {
  it('把文字按 #序号 切开', () => {
    expect(splitIssueRefs('这个问题在 #12 里已经修了，见 #3。')).toEqual([
      { type: 'text', text: '这个问题在 ' },
      { type: 'issue', identifier: 12 },
      { type: 'text', text: ' 里已经修了，见 ' },
      { type: 'issue', identifier: 3 },
      { type: 'text', text: '。' },
    ])
  })

  it('紧贴着汉字、标点、@ 的也算', () => {
    expect(splitIssueRefs('见#12')).toEqual([{ type: 'text', text: '见' }, { type: 'issue', identifier: 12 }])
    expect(splitIssueRefs('（#7）')).toEqual([{ type: 'text', text: '（' }, { type: 'issue', identifier: 7 }, { type: 'text', text: '）' }])
    expect(splitIssueRefs('@#12 引用')).toEqual([{ type: 'issue', identifier: 12 }, { type: 'text', text: ' 引用' }])
    expect(splitIssueRefs('#1#2')).toEqual([{ type: 'issue', identifier: 1 }, { type: 'issue', identifier: 2 }])
  })

  it('不是 Issue 序号的不切：C#5、abc#12、颜色值、没有数字的 #', () => {
    expect(splitIssueRefs('C#5 和 abc#12，颜色 #fff，单独的 # 号')).toEqual([
      { type: 'text', text: 'C#5 和 abc#12，颜色 #fff，单独的 # 号' },
    ])
  })

  it('超过 9 位数字的不算 Issue 序号；空文字给空数组', () => {
    expect(splitIssueRefs('')).toEqual([])
    expect(splitIssueRefs('#1234567890')).toEqual([{ type: 'text', text: '#1234567890' }])
  })
})

describe('UUID 不再整串裸露', () => {
  const uuid = '1c8774e6-3b1a-4c2d-9e3f-52a6b7c8d9e0'

  it('UUID 截成前 8 位；用户名原样', () => {
    expect(shortUuid(uuid)).toBe('1c8774e6…')
    expect(shortUuid('zhaolei')).toBe('zhaolei')
    expect(shortUuid(null)).toBe('')
  })

  it('displayName：有名字显示名字；是 UUID 就截短并把完整值放进 title', () => {
    expect(displayName('zhaolei')).toEqual({ text: 'zhaolei', title: '', truncated: false })
    expect(displayName(uuid)).toEqual({ text: '1c8774e6…', title: uuid, truncated: true })
    expect(displayName(null)).toEqual({ text: '—', title: '', truncated: false })
    expect(displayName(undefined, '系统')).toEqual({ text: '系统', title: '', truncated: false })
  })
})

describe('issueEventText：时间线一句话，全部中文', () => {
  const names = new Map([['7', '陈晨'], ['9', '孙琦']])

  it('创建', () => {
    expect(issueEventText({ kind: 'created', actor: '孙琦', fromValue: '', toValue: 'todo' }, names)).toBe('孙琦 创建了 Issue（待办）')
  })

  it('评论不再是「xx commented」', () => {
    expect(issueEventText({ kind: 'commented', actor: '陈晨', fromValue: '', toValue: '' }, names)).toBe('陈晨 发表了评论')
  })

  it('认领', () => {
    expect(issueEventText({ kind: 'claimed', actor: '陈晨', fromValue: 'null', toValue: '7' }, names)).toBe('陈晨 认领了此 Issue，成为负责人')
  })

  it('状态流转用中文状态名', () => {
    expect(issueEventText({ kind: 'status', actor: '陈晨', fromValue: 'todo', toValue: 'in_progress' }, names))
      .toBe('陈晨 把状态从「待办」改为「进行中」')
    expect(issueEventText({ kind: 'status', actor: '陈晨', fromValue: '', toValue: 'done' }, names)).toBe('陈晨 把状态改为「已完成」')
  })

  it('指派：用户 id 换成姓名；取消指派也说得清', () => {
    expect(issueEventText({ kind: 'assigned', actor: '赵磊', fromValue: 'null', toValue: '7' }, names)).toBe('赵磊 指派给 陈晨')
    expect(issueEventText({ kind: 'assigned', actor: '赵磊', fromValue: '9', toValue: 'null' }, names)).toBe('赵磊 取消了 孙琦 的指派')
    expect(issueEventText({ kind: 'assigned', actor: '赵磊', fromValue: '9', toValue: '7' }, names)).toBe('赵磊 把负责人从 孙琦 改为 陈晨')
    expect(issueEventText({ kind: 'assigned', actor: '赵磊', fromValue: 'null', toValue: '42' }, names)).toBe('赵磊 指派给 成员#42')
  })

  it('优先级', () => {
    expect(issueEventText({ kind: 'priority', actor: '赵磊', fromValue: 'medium', toValue: 'urgent' }, names)).toBe('赵磊 把优先级从「中」改为「紧急」')
  })

  it('依赖收齐、webhook、迁移', () => {
    expect(issueEventText({ kind: 'dependencies_resolved', actor: null, fromValue: 'blocked', toValue: 'open' }, names)).toBe('前置的阻塞 Issue 都已完成，依赖已收齐')
    expect(issueEventText({ kind: 'webhook', actor: null, fromValue: 'in_review', toValue: 'done' }, names)).toBe('代码仓库 webhook 把状态从「评审中」改为「已完成」')
    expect(issueEventText({ kind: 'debt_migrated', actor: 'migration', fromValue: 'open', toValue: 'todo' }, names)).toBe('从技术债看板迁移过来（状态：open → 待办）')
  })

  it('不认识的事件类型：原样带出来，不让时间线缺一行；没有操作人写「系统」', () => {
    expect(issueEventText({ kind: 'something', actor: null, fromValue: 'a', toValue: 'b' }, names)).toBe('系统 something：a → b')
  })
})
