import { describe, expect, it } from 'vitest'
import { matchProjectQuery, noProjectMatchText, pickableList, selectedFirst } from '../projectPicker'

const projects = [
  { name: 'p6-project', path: 'C:/tmp/hisi_kb/ux_study/real/p6-project' },
  { name: 'booking-service', path: 'D:/work/booking-service' },
  { name: 'room-api', path: 'D:/work/room-api' },
]

describe('「在看项目」抽屉：找项目（最终轮 #20）', () => {
  it('关键字在项目名或路径里出现就命中，不分大小写；空关键字全部命中', () => {
    expect(projects.filter(p => matchProjectQuery(p, 'BOOKING')).map(p => p.name)).toEqual(['booking-service'])
    expect(projects.filter(p => matchProjectQuery(p, 'ux_study')).map(p => p.name)).toEqual(['p6-project'])
    expect(projects.filter(p => matchProjectQuery(p, '   '))).toHaveLength(3)
    expect(projects.filter(p => matchProjectQuery(p, '不存在的'))).toHaveLength(0)
  })

  it('空格分开的几个词都要命中（一个在名字里、一个在路径里也行）', () => {
    expect(matchProjectQuery(projects[0], 'p6 tmp')).toBe(true)
    expect(matchProjectQuery(projects[0], 'p6 work')).toBe(false)
  })

  it('已选的排前面，两组各自保持原顺序，不改原数组', () => {
    const isSelected = (path: string) => path.endsWith('room-api') || path.includes('ux_study')
    const picked = selectedFirst(projects, isSelected)
    expect(picked.map(p => p.name)).toEqual(['p6-project', 'room-api', 'booking-service'])
    expect(projects.map(p => p.name)).toEqual(['p6-project', 'booking-service', 'room-api'])
  })

  it('先筛再排：搜索结果里已选的也在前面', () => {
    const list = [
      { name: 'room-api', path: 'D:/work/room-api' },
      { name: 'room-web', path: 'D:/work/room-web' },
      { name: 'user-api', path: 'D:/work/user-api' },
    ]
    const picked = pickableList(list, 'ROOM', p => p.endsWith('room-web'))
    expect(picked.map(p => p.name)).toEqual(['room-web', 'room-api'])
  })

  it('搜索落空的提示带着原关键词；没有关键词时不出提示', () => {
    expect(noProjectMatchText('  booking ')).toContain('「booking」')
    expect(noProjectMatchText('   ')).toBe('')
  })
})
