import { describe, expect, it, vi } from 'vitest'
import { defineComponent, h, KeepAlive, nextTick, ref, type VNode } from 'vue'
import { RouterView, useRoute, createMemoryHistory, createRouter } from 'vue-router'
import { mount } from '@vue/test-utils'
import { pendingCreate, useCreateHandoff } from '@/composables/useShell'

/**
 * 「落地即新建」的交接（useShell.useCreateHandoff）。
 * 回归：人已经在 Issues 页时按 Ctrl+K →「新建 Issue」没反应——那时路由不变，页面不会挂载也不会
 * 「回到前台」，而交接只在挂载 / 回到前台时去取请求，请求就一直悬着没人接。
 */

type Opts = Parameters<typeof useCreateHandoff>[2]

function host(name: string, path: string, open: () => void, opts: Opts = {}) {
  return defineComponent({
    name,
    setup() {
      useCreateHandoff(path, open, opts)
      return () => h('div', { class: `host-${name}` })
    },
  })
}

/** 和 AppLayout 一样的壳：router-view + keep-alive（页面按 fullPath 缓存） */
const Shell = defineComponent({
  setup() {
    const route = useRoute()
    // 渲染函数里插槽参数的类型推不出来（模板里 <router-view v-slot> 可以），这里写明
    return () => h(RouterView, null, {
      default: ({ Component }: { Component?: VNode }) => (
        Component ? h(KeepAlive, null, [h(Component, { key: route.fullPath })]) : null
      ),
    })
  },
})

async function mountShell(routes: Array<{ path: string; component: ReturnType<typeof defineComponent> }>, at: string) {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [...routes, { path: '/:pathMatch(.*)*', component: { render: () => h('div') } }],
  })
  await router.push(at)
  await router.isReady()
  const wrapper = mount(Shell, { global: { plugins: [router] } })
  return { wrapper, router }
}

describe('useCreateHandoff', () => {
  it('人已经在本页时发出请求（Ctrl+K → 新建，路由不变）：立刻打开新建对话框，且只打开一次', async () => {
    const open = vi.fn()
    const { wrapper } = await mountShell([{ path: '/team/issues', component: host('Issues', '/team/issues', open) }], '/team/issues')
    expect(open).not.toHaveBeenCalled()

    pendingCreate.value = '/team/issues'
    await nextTick()
    await nextTick()

    expect(open).toHaveBeenCalledTimes(1)
    expect(pendingCreate.value).toBeNull()
    wrapper.unmount()
  })

  it('带着请求落到本页（从别的页面跳过来）：挂载时接住，只打开一次', async () => {
    const open = vi.fn()
    pendingCreate.value = '/team/docs'
    const { wrapper } = await mountShell([{ path: '/team/docs', component: host('Docs', '/team/docs', open) }], '/team/docs')
    await nextTick()

    expect(open).toHaveBeenCalledTimes(1)
    expect(pendingCreate.value).toBeNull()
    wrapper.unmount()
  })

  it('不是冲本页来的请求不碰（留给目标页或由布局清掉）', async () => {
    const open = vi.fn()
    const { wrapper } = await mountShell([{ path: '/team/issues', component: host('Issues', '/team/issues', open) }], '/team/issues')

    pendingCreate.value = '/team/squads'
    await nextTick()
    expect(open).not.toHaveBeenCalled()
    expect(pendingCreate.value).toBe('/team/squads')
    pendingCreate.value = null
    wrapper.unmount()
  })

  it('没就绪时请求先留着，就绪后再接住；接住时不能建就把请求取走并说明原因', async () => {
    const open = vi.fn()
    const denied = vi.fn()
    const ready = ref(false)
    const allowed = ref(false)
    const { wrapper } = await mountShell([{
      path: '/team/issues',
      component: host('Issues', '/team/issues', open, { when: ready, allowed: () => allowed.value, denied }),
    }], '/team/issues')

    pendingCreate.value = '/team/issues'
    await nextTick()
    expect(open).not.toHaveBeenCalled()
    expect(pendingCreate.value).toBe('/team/issues') // 没就绪：不丢

    ready.value = true
    await nextTick()
    expect(open).not.toHaveBeenCalled()
    expect(denied).toHaveBeenCalledTimes(1)
    expect(pendingCreate.value).toBeNull() // 不残留

    // 能建的时候：同页再来一次请求，直接打开
    allowed.value = true
    pendingCreate.value = '/team/issues'
    await nextTick()
    expect(open).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('被缓存到后台的页面不抢请求；回到前台时接住，且只接一次', async () => {
    const openA = vi.fn()
    const openB = vi.fn()
    const { wrapper, router } = await mountShell([
      { path: '/a', component: host('A', '/a', openA) },
      { path: '/b', component: host('B', '/b', openB) },
    ], '/a')
    await router.push('/b')
    await nextTick()
    expect(wrapper.find('.host-A').exists()).toBe(false) // A 已进缓存

    // 人在 B 页，命令面板却发出了冲 A 来的请求（跳转还没发生）：A 在后台，不能先弹对话框
    pendingCreate.value = '/a'
    await nextTick()
    expect(openA).not.toHaveBeenCalled()
    expect(pendingCreate.value).toBe('/a')

    await router.push('/a')
    await nextTick()
    expect(openA).toHaveBeenCalledTimes(1)
    expect(pendingCreate.value).toBeNull()
    expect(openB).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})
