import { describe, expect, it } from 'vitest'
import { isClosed, rowVisible, STATUS_FILTER_OPTIONS, STATUS_LABEL, syncNotice } from '../itemStatus'

describe('工作台待办状态（已消失 / 已忽略）', () => {
  it('已消失和已忽略是关闭状态，其余不是', () => {
    expect(isClosed('VANISHED')).toBe(true)
    expect(isClosed('IGNORED')).toBe(true)
    for (const s of ['NEW', 'RUNNING', 'WAITING', 'DONE', 'FAILED']) expect(isClosed(s)).toBe(false)
  })

  it('已关闭的待办默认不列，状态筛选正好选中它时才列出来', () => {
    expect(rowVisible('VANISHED', '')).toBe(false)
    expect(rowVisible('IGNORED', '')).toBe(false)
    expect(rowVisible('VANISHED', 'VANISHED')).toBe(true)
    expect(rowVisible('IGNORED', 'IGNORED')).toBe(true)
    // 选「已消失」时不顺带把「已忽略」也列出来
    expect(rowVisible('IGNORED', 'VANISHED')).toBe(false)
    expect(rowVisible('NEW', 'FAILED')).toBe(true)
  })

  it('每个状态都有中文名，筛选下拉里找得到已消失和已忽略', () => {
    for (const option of STATUS_FILTER_OPTIONS) {
      expect(STATUS_LABEL[option.value]).toBe(option.label)
    }
    expect(STATUS_FILTER_OPTIONS.map(o => o.value)).toEqual(
      expect.arrayContaining(['IGNORED', 'VANISHED']))
  })

  it('聚合提示：没有消失 / 重新出现时是一句话、停留 3 秒', () => {
    const notice = syncNotice({ logItems: 3, archItems: 2, created: 1 })
    expect(notice.message).toBe('聚合完成：日志 3 条，架构 2 条，新增 1 项')
    expect(notice.duration).toBe(3000)
  })

  it('聚合提示：有消失 / 重新出现时单独说出来、停留 8 秒', () => {
    const notice = syncNotice({ logItems: 3, archItems: 2, created: 0, vanished: 2, reappeared: 1 })
    expect(notice.message).toBe(
      '聚合完成：日志 3 条，架构 2 条，新增 0 项；2 项在最新产出里已不存在、转为已消失，1 项重新出现、已恢复为待处理')
    expect(notice.duration).toBe(8000)
    expect(syncNotice({ logItems: 0, archItems: 0, created: 0, vanished: 0, reappeared: 0 }).duration).toBe(3000)
  })
})
