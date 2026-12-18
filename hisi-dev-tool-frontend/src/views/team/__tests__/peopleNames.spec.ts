import { describe, expect, it, vi } from 'vitest'
import { PeopleNameCache } from '../peopleNames'

function namesOf(usernames: Record<string, string>, ids: Record<string, string> = {}) {
  return { usernames, ids }
}

const tick = () => new Promise<void>(resolve => setTimeout(resolve, 0))

describe('PeopleNameCache：一批用户名 / id 只问一次', () => {
  it('没查到的人退回显示用户名本身；查到的显示姓名', async () => {
    const fetch = vi.fn().mockResolvedValue(namesOf({ zhaolei: '赵雷' }))
    const cache = new PeopleNameCache(fetch)
    expect(cache.nameOf('zhaolei')).toBe('zhaolei')
    await cache.ensure(['zhaolei', 'chenchen'])
    expect(fetch).toHaveBeenCalledTimes(1)
    expect(fetch).toHaveBeenCalledWith(['zhaolei', 'chenchen'], [])
    expect(cache.nameOf('zhaolei')).toBe('赵雷')
    expect(cache.nameOf('chenchen')).toBe('chenchen')
    expect(cache.nameOf(null)).toBe('')
    expect(cache.hintOf('zhaolei')).toBe('@zhaolei')
    expect(cache.hintOf('chenchen')).toBe('')
  })

  it('查过的人（包括没填姓名的）不再问第二遍；新来的人才问', async () => {
    const fetch = vi.fn().mockResolvedValue(namesOf({ a: '甲' }))
    const cache = new PeopleNameCache(fetch)
    await cache.ensure(['a', 'b'])
    await cache.ensure(['a', 'b'])
    expect(fetch).toHaveBeenCalledTimes(1)
    await cache.ensure(['b', 'c'])
    expect(fetch).toHaveBeenCalledTimes(2)
    expect(fetch).toHaveBeenLastCalledWith(['c'], [])
  })

  it('同一时刻并发的多次调用合并成一个请求', async () => {
    let release: (v: ReturnType<typeof namesOf>) => void = () => {}
    const fetch = vi.fn().mockImplementation(() => new Promise<ReturnType<typeof namesOf>>(resolve => { release = resolve }))
    const cache = new PeopleNameCache(fetch)
    const p1 = cache.ensure(['a'])
    const p2 = cache.ensure(['b'])
    const p3 = cache.ensure([], ['7'])
    await tick()
    expect(fetch).toHaveBeenCalledTimes(1)
    expect(fetch).toHaveBeenCalledWith(['a', 'b'], ['7'])
    release(namesOf({ a: '甲', b: '乙' }, { '7': '陈晨' }))
    await Promise.all([p1, p2, p3])
    expect(cache.nameOf('a')).toBe('甲')
    expect(cache.nameOf('b')).toBe('乙')
    expect(cache.nameById('7')).toBe('陈晨')
    expect(cache.nameById('99', '成员#99')).toBe('成员#99')
  })

  it('接口失败不抛错（界面退回显示用户名），下次有需要会再问', async () => {
    const fetch = vi.fn().mockRejectedValueOnce(new Error('boom')).mockResolvedValueOnce(namesOf({ a: '甲' }))
    const cache = new PeopleNameCache(fetch)
    await expect(cache.ensure(['a'])).resolves.toBeUndefined()
    expect(cache.nameOf('a')).toBe('a')
    await cache.ensure(['a'])
    expect(fetch).toHaveBeenCalledTimes(2)
    expect(cache.nameOf('a')).toBe('甲')
  })

  it('空值、空白、重复的键都会被忽略', async () => {
    const fetch = vi.fn().mockResolvedValue(namesOf({}))
    const cache = new PeopleNameCache(fetch)
    await cache.ensure(['', '  ', null, undefined, 'a', 'a'], ['', null, 0])
    expect(fetch).toHaveBeenCalledTimes(1)
    expect(fetch).toHaveBeenCalledWith(['a'], [])
  })
})

describe('PeopleNameCache：按 id 找人（时间线的指派事件记的是用户 id）', () => {
  it('批量接口没给出姓名的 id，用通讯录补上用户名，最多拉一次', async () => {
    const fetch = vi.fn().mockResolvedValue(namesOf({}, { '9': '孙琦' }))
    const directory = vi.fn().mockResolvedValue([
      { id: '7', username: 'chenchen', displayName: '', role: 'MEMBER', status: 'ACTIVE' },
      { id: '9', username: 'sunqi', displayName: '孙琦', role: 'MEMBER', status: 'ACTIVE' },
      { id: '12', username: 'lisi', displayName: '李四', role: 'MEMBER', status: 'ACTIVE' },
    ])
    const cache = new PeopleNameCache(fetch, directory)
    await cache.ensure([], ['7', '9'])
    // 9 有姓名、7 没有 → 7 是「没覆盖到的」，拉一次通讯录
    expect(directory).toHaveBeenCalledTimes(1)
    expect(cache.idNames.get('9')).toBe('孙琦')
    expect(cache.idNames.get('7')).toBe('chenchen')
    // 通讯录里带姓名的人也记下了
    expect(cache.nameOf('lisi')).toBe('李四')
    await cache.ensure([], ['40'])
    expect(directory).toHaveBeenCalledTimes(1)
    expect(cache.nameById('40', '成员#40')).toBe('成员#40')
  })

  it('每个 id 都拿到了姓名时不拉通讯录；通讯录失败也不抛', async () => {
    const fetch = vi.fn().mockResolvedValue(namesOf({}, { '7': '陈晨' }))
    const directory = vi.fn()
    const cache = new PeopleNameCache(fetch, directory)
    await cache.ensure([], ['7'])
    expect(directory).not.toHaveBeenCalled()
    const failing = new PeopleNameCache(vi.fn().mockResolvedValue(namesOf({})), vi.fn().mockRejectedValue(new Error('x')))
    await expect(failing.ensure([], ['8'])).resolves.toBeUndefined()
  })

  it('接口同时给出没填姓名的人的用户名（idUsernames）：按 id 显示用户名，不拉通讯录（人多的团队通讯录一页拉不全）', async () => {
    const fetch = vi.fn().mockResolvedValue({ usernames: {}, ids: { '7': '陈晨' }, idUsernames: { '7': 'chenchen', '42': 'wangwu' } })
    const directory = vi.fn().mockResolvedValue([])
    const cache = new PeopleNameCache(fetch, directory)
    await cache.ensure([], ['7', '42'])
    expect(directory).not.toHaveBeenCalled()
    expect(cache.idNames.get('7')).toBe('陈晨')
    expect(cache.idNames.get('42')).toBe('wangwu')
    expect(cache.nameById('42', '成员#42')).toBe('wangwu')
    // 接口里也没有的 id（不存在的人）：退回页面给的兜底文字，不去拉通讯录
    expect(cache.nameById('404', '成员#404')).toBe('成员#404')
    expect(directory).not.toHaveBeenCalled()
  })
})

describe('PeopleNameCache：prime 和 clear', () => {
  it('页面本来就拿到了人：直接记下，不再发请求', async () => {
    const fetch = vi.fn()
    const cache = new PeopleNameCache(fetch)
    const before = cache.getVersion()
    cache.prime([{ id: '7', username: 'chenchen', displayName: '陈晨' }, { id: '8', username: 'nobody', displayName: '' }])
    expect(cache.getVersion()).toBeGreaterThan(before)
    expect(cache.nameOf('chenchen')).toBe('陈晨')
    await cache.ensure(['chenchen'])
    expect(fetch).not.toHaveBeenCalled()
  })

  it('换了登录人：clear 之后重新查', async () => {
    const fetch = vi.fn().mockResolvedValue(namesOf({ a: '甲' }))
    const cache = new PeopleNameCache(fetch)
    await cache.ensure(['a'])
    expect(cache.nameOf('a')).toBe('甲')
    cache.clear()
    expect(cache.nameOf('a')).toBe('a')
    await cache.ensure(['a'])
    expect(fetch).toHaveBeenCalledTimes(2)
  })
})
