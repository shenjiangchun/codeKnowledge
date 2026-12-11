import { computed, onActivated, onDeactivated, onMounted, ref, watch } from 'vue'
import { useTeamStore } from '@/stores/team'

/**
 * 团队页共用：等团队项目清单就绪 + 当前项目 id + 切换项目时回调重载。
 * 页面用 ready 控制渲染（就绪前显示加载），用 projectId 判断是否显示「无项目引导」。
 *
 * 页面被 keep-alive 缓存（切到别的页）时不跟着重载，只记一笔「脏了」；
 * 回到前台（onActivated）发现项目变了再重载——避免后台缓存的每个实例都发一轮请求。
 *
 * 项目清单就绪后会在挂载时自动调一次 onChange（首次加载）；页面自己管首屏加载的
 * （如带深链处理的 Issues）传 { manual: true } 关掉这一次。
 */
export function useTeamProject(onChange?: (id: string) => void, opts: { manual?: boolean } = {}) {
  const store = useTeamStore()
  const ready = ref(false)
  let active = true
  let stale = false
  const projectId = computed(() => store.currentId)
  const project = computed(() => store.current)

  onMounted(async () => {
    await store.load()
    ready.value = true
    if (!opts.manual) onChange?.(projectId.value)
  })

  watch(projectId, (id) => {
    if (!ready.value) return
    if (!active) {
      stale = true
      return
    }
    onChange?.(id)
  })

  onActivated(() => {
    active = true
    if (stale) {
      stale = false
      onChange?.(projectId.value)
    }
  })
  onDeactivated(() => {
    active = false
  })

  return { store, projectId, project, ready }
}
