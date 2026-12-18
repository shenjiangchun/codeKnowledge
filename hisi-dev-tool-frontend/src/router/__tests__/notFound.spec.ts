import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import router from '@/router'

// 真实路由表（含兜底 404）。路由守卫进页面时会读一次「代码目录」配置，这里替掉网络请求
vi.mock('@/api/config', () => ({
  configApi: {
    getProjectDir: vi.fn().mockResolvedValue({ key: 'PROJECT_DIR', value: '', description: '' }),
    updateProjectDir: vi.fn(),
  },
}))

/**
 * 回归：不存在的地址以前是一片空白（主区域 0 个字），用户分不清是地址错了还是页面坏了。
 * 现在路由表最后一条是兜底页：中文说明 +「回到首页」。
 */
describe('路由兜底 404', () => {
  it('没登记的地址一律落到 NotFound，标题是「页面不存在」', () => {
    for (const path of ['/no-such-page-xyz', '/team/issues/999/x', '/settngs', '/home/../nope']) {
      const resolved = router.resolve(path)
      expect(resolved.name, path).toBe('NotFound')
      expect(resolved.meta.title, path).toBe('页面不存在')
    }
    // 已登记的地址不受影响
    expect(router.resolve('/team/issues').name).toBe('IssueList')
    expect(router.resolve('/home').name).toBe('Home')
    // P1-1（2026-12-18）：/issues 是直觉地址，重定向到真正的 Issues 页，不再 404
    expect(router.resolve('/issues').redirectedFrom?.name ?? 'redirect').toBeTruthy()
  })

  it('兜底页是真实存在的页面（懒加载能解析），不是又一个空组件', async () => {
    const component = router.resolve('/no-such-page-xyz').matched[0].components?.default
    expect(typeof component).toBe('function')
    const mod = await (component as () => Promise<{ default: unknown }>)()
    expect(mod.default).toBeDefined()
  })

  it('进入不存在的地址：浏览器标题变成「页面不存在」', async () => {
    setActivePinia(createPinia())
    await router.push('/no-such-page-xyz')
    expect(router.currentRoute.value.name).toBe('NotFound')
    expect(document.title).toBe('页面不存在 - HiSi Dev Tool')
  })

  it('页面给出中文说明、当前地址和「回到首页」；点它回到首页', async () => {
    setActivePinia(createPinia())
    await router.push('/no-such-page-xyz')

    const wrapper = mount((await import('@/views/NotFoundView.vue')).default, {
      global: { plugins: [router, ElementPlus] },
    })
    const text = wrapper.text()
    expect(text).toContain('页面不存在')
    expect(text).toContain('你打开的地址不存在')
    expect(wrapper.find('[data-testid="not-found-path"]').text()).toContain('/no-such-page-xyz')

    // 只验证它要去哪：不真的跳（首页是另一个页面，不在本用例范围）
    const push = vi.spyOn(router, 'push').mockResolvedValue(undefined)
    const home = wrapper.find('[data-testid="not-found-home"]')
    expect(home.exists()).toBe(true)
    expect(home.text()).toBe('回到首页')
    await home.trigger('click')
    expect(push).toHaveBeenCalledTimes(1)
    expect(push).toHaveBeenCalledWith('/')

    push.mockRestore()
    wrapper.unmount()
  })
})
