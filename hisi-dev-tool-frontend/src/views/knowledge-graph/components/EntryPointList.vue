<template>
  <div class="entry-point-list">
    <!-- 搜索栏 + 分组切换 -->
    <div class="toolbar">
      <el-input
        v-model="searchKeyword"
        placeholder="搜索入口标识或描述..."
        clearable
        style="flex: 1; min-width: 0"
        @input="handleSearch"
        @clear="handleSearchClear"
      />
      <el-switch
        v-model="showGrouped"
        active-text="按服务分组"
        inactive-text="平铺列表"
        style="margin-left: 12px; flex-shrink: 0"
      />
    </div>

    <!-- 树形分组展示（滚动到底部自动加载下一批服务分组） -->
    <div v-if="showGrouped" class="list-body" v-loading="loading">
      <div ref="treeScrollRef" class="scroll-container" @scroll.passive="handleGroupedScroll">
        <el-tree
          v-if="treeData.length > 0"
          :data="treeData"
          :props="treeProps"
          node-key="nodeKey"
          :default-expanded-keys="defaultExpandedKeys"
          highlight-current
          @node-click="handleTreeClick"
          class="entry-tree"
        >
          <template #default="{ data }">
            <span v-if="data.isGroup" class="group-node">
              <el-tag type="info" size="small">{{ data.serviceName }}</el-tag>
              <span class="group-count">{{ data.totalCount }} 个入口</span>
            </span>
            <span v-else class="entry-node">
              <el-tooltip :content="getEntryLabel(data.entryType)" placement="top">
                <el-tag :type="getEntryTagType(data.entryType)" size="small">
                  {{ getEntryIcon(data.entryType) }}
                </el-tag>
              </el-tooltip>
              <span class="entry-key">{{ formatEntryKey(data.entryKey, data.entryType) }}</span>
              <span v-if="data.briefDescription" class="entry-desc">{{ data.briefDescription }}</span>
            </span>
          </template>
        </el-tree>
        <div v-else-if="!loading" class="empty-state">
          <el-empty description="暂无入口点数据" :image-size="80" />
        </div>
        <div v-if="hasMoreGroups && loadedGroupCount > 0" ref="groupedSentinelRef" class="load-more-sentinel" />
      </div>
      <div v-if="groupedPagination.total > 0" class="list-footer">
        <span class="footer-count">
          已加载 {{ loadedGroupCount }} / {{ groupedPagination.total }} 个服务
        </span>
        <span v-if="groupedLoadingMore" class="footer-status">正在加载下一页...</span>
        <el-button
          v-else-if="hasMoreGroups"
          type="primary"
          link
          size="small"
          @click="triggerLoadMoreGroups"
        >
          加载更多
        </el-button>
        <span v-else class="footer-done">已全部加载</span>
      </div>
    </div>

    <!-- 平铺列表展示（滚动到底部自动加载下一页） -->
    <div v-else class="list-body" v-loading="loading">
      <div ref="flatScrollRef" class="scroll-container" @scroll.passive="handleFlatScroll">
        <el-table
          v-if="entryPoints.length > 0"
          :data="entryPoints"
          stripe
          highlight-current-row
          @current-change="handleCurrentChange"
          style="width: 100%"
        >
          <el-table-column label="类型" width="64" align="center">
            <template #default="{ row }">
              <el-tooltip :content="getEntryLabel(row.entryType)" placement="top">
                <el-tag :type="getEntryTagType(row.entryType)" size="small">
                  {{ getEntryIcon(row.entryType) }}
                </el-tag>
              </el-tooltip>
            </template>
          </el-table-column>
          <el-table-column prop="entryKey" label="入口标识" min-width="180">
            <template #default="{ row }">
              <div class="entry-key-cell">
                <span class="entry-key">{{ formatEntryKey(row.entryKey, row.entryType) }}</span>
                <el-tag v-if="row.entryType === 'HTTP' && extractHttpMethod(row.entryInfo)" size="small" type="info" class="method-tag">
                  {{ extractHttpMethod(row.entryInfo) }}
                </el-tag>
              </div>
              <div v-if="row.briefDescription" class="desc-text">{{ row.briefDescription }}</div>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="64" align="center">
            <template #default="{ row }">
              <el-button type="primary" link size="small" @click.stop="handleSelect(row)">
                详情
              </el-button>
            </template>
          </el-table-column>
        </el-table>
        <div v-else-if="!loading" class="empty-state">
          <el-empty description="暂无入口点数据" :image-size="80" />
        </div>
        <div v-if="hasMoreFlat && entryPoints.length > 0" ref="flatSentinelRef" class="load-more-sentinel" />
      </div>
      <div v-if="pagination.total > 0" class="list-footer">
        <span class="footer-count">
          已加载 {{ entryPoints.length }} / {{ pagination.total }}
        </span>
        <span v-if="loadingMore" class="footer-status">正在加载下一页...</span>
        <el-button
          v-else-if="hasMoreFlat"
          type="primary"
          link
          size="small"
          @click="triggerLoadMore"
        >
          加载更多
        </el-button>
        <span v-else class="footer-done">已全部加载</span>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch, nextTick, onMounted, onBeforeUnmount } from 'vue'
import { getEntryIcon, getEntryTagType, getEntryLabel, formatEntryKey } from '../utils/entryTypeUtils'
import type { EntryPoint, ServiceEntryGroup, EntrySummary } from '@/api/knowledgeGraph'

const props = defineProps<{
  entryPoints: EntryPoint[]
  entryGroups?: ServiceEntryGroup[]
  loading?: boolean
  loadingMore?: boolean
  groupedLoadingMore?: boolean
  pagination: { page: number; pageSize: number; total: number }
  groupedPagination: { page: number; pageSize: number; total: number }
}>()

const emit = defineEmits<{
  select: [entry: EntryPoint | EntrySummary]
  'load-more': []
  'load-more-groups': []
  search: [keyword: string]
}>()

const searchKeyword = ref('')
const showGrouped = ref(false)
const flatScrollRef = ref<HTMLElement | null>(null)
const treeScrollRef = ref<HTMLElement | null>(null)
const flatSentinelRef = ref<HTMLElement | null>(null)
const groupedSentinelRef = ref<HTMLElement | null>(null)

let flatObserver: IntersectionObserver | null = null
let groupedObserver: IntersectionObserver | null = null
let searchTimer: ReturnType<typeof setTimeout> | null = null

const hasMoreFlat = computed(() => props.entryPoints.length < props.pagination.total)
const loadedGroupCount = computed(() => props.entryGroups?.length ?? 0)
const hasMoreGroups = computed(() => loadedGroupCount.value < props.groupedPagination.total)

// 树节点：分组或入口条目
interface TreeEntryNode extends Partial<EntrySummary> {
  nodeKey: string
  isGroup: boolean
  serviceName?: string
  totalCount?: number
  children?: TreeEntryNode[]
}

// 树形模式：构建树数据（服务端已按关键字与类型过滤）
const treeData = computed<TreeEntryNode[]>(() => {
  if (!props.entryGroups) return []
  return props.entryGroups.map(group => ({
    nodeKey: `group:${group.serviceName}`,
    isGroup: true,
    serviceName: group.serviceName,
    totalCount: group.totalCount,
    children: group.entries.map(entry => ({
      ...entry,
      nodeKey: `entry:${entry.entryId}`,
      isGroup: false
    }))
  }))
})

// 服务较少（<= 3 组）或正在搜索时默认展开，多服务场景仅展开首组以免瞬间渲染上万节点
const defaultExpandedKeys = computed(() => {
  const groups = treeData.value
  if (groups.length === 0) return []
  if (searchKeyword.value.trim() || groups.length <= 3) {
    return groups.map(g => g.nodeKey)
  }
  return [groups[0].nodeKey]
})

const treeProps = {
  children: 'children',
  label: (data: TreeEntryNode) => (data.isGroup ? data.serviceName : data.entryKey) || ''
}

const triggerLoadMore = () => {
  if (!props.loading && !props.loadingMore && hasMoreFlat.value) {
    emit('load-more')
  }
}

const triggerLoadMoreGroups = () => {
  if (!props.loading && !props.groupedLoadingMore && hasMoreGroups.value) {
    emit('load-more-groups')
  }
}

// 兜底滚动检测：兼顾 IntersectionObserver 未触发或用户快速拖拽滚动条的场景
const handleFlatScroll = () => {
  const el = flatScrollRef.value
  if (!el) return
  if (el.scrollTop + el.clientHeight >= el.scrollHeight - 80) {
    triggerLoadMore()
  }
}

const handleGroupedScroll = () => {
  const el = treeScrollRef.value
  if (!el) return
  if (el.scrollTop + el.clientHeight >= el.scrollHeight - 80) {
    triggerLoadMoreGroups()
  }
}

const setupObservers = () => {
  flatObserver?.disconnect()
  groupedObserver?.disconnect()
  flatObserver = null
  groupedObserver = null

  if (typeof IntersectionObserver === 'undefined') return

  if (!showGrouped.value && flatScrollRef.value && flatSentinelRef.value) {
    flatObserver = new IntersectionObserver(
      entries => {
        if (entries.some(e => e.isIntersecting)) {
          triggerLoadMore()
        }
      },
      { root: flatScrollRef.value, rootMargin: '80px' }
    )
    flatObserver.observe(flatSentinelRef.value)
  }

  if (showGrouped.value && treeScrollRef.value && groupedSentinelRef.value) {
    groupedObserver = new IntersectionObserver(
      entries => {
        if (entries.some(e => e.isIntersecting)) {
          triggerLoadMoreGroups()
        }
      },
      { root: treeScrollRef.value, rootMargin: '80px' }
    )
    groupedObserver.observe(groupedSentinelRef.value)
  }
}

const scheduleObserverSetup = () => {
  nextTick(() => {
    requestAnimationFrame(() => {
      setupObservers()
      checkFillViewport()
    })
  })
}

watch([showGrouped, flatSentinelRef, groupedSentinelRef], () => {
  scheduleObserverSetup()
})

// 当首批数据加载完但内容不足一屏且还有下一页时（例如多服务分组默认折叠），自动补拉下一页
const checkFillViewport = () => {
  if (props.loading || props.loadingMore || props.groupedLoadingMore) return
  if (!showGrouped.value) {
    const el = flatScrollRef.value
    if (el && props.entryPoints.length > 0 && el.clientHeight > 0 && el.scrollHeight <= el.clientHeight + 20) {
      triggerLoadMore()
    }
  } else {
    const el = treeScrollRef.value
    if (el && loadedGroupCount.value > 0 && el.clientHeight > 0 && el.scrollHeight <= el.clientHeight + 20) {
      triggerLoadMoreGroups()
    }
  }
}

watch(
  () => [props.loading, props.loadingMore, props.groupedLoadingMore],
  ([isLoading, isLoadingMore, isGroupedLoadingMore]) => {
    if (isLoading || isLoadingMore || isGroupedLoadingMore) return
    nextTick(() => {
      requestAnimationFrame(() => {
        checkFillViewport()
      })
    })
  }
)

onMounted(() => {
  scheduleObserverSetup()
})

onBeforeUnmount(() => {
  flatObserver?.disconnect()
  groupedObserver?.disconnect()
  if (searchTimer) clearTimeout(searchTimer)
})

const handleSearch = () => {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = setTimeout(() => {
    emit('search', searchKeyword.value)
  }, 300)
}

const handleSearchClear = () => {
  if (searchTimer) clearTimeout(searchTimer)
  emit('search', '')
}

const handleCurrentChange = (row: EntryPoint | null) => {
  if (row) {
    emit('select', row)
  }
}

const handleSelect = (row: EntryPoint) => {
  emit('select', row)
}

const handleTreeClick = (data: TreeEntryNode) => {
  if (!data.isGroup && data.entryId && data.entryType && data.entryKey) {
    emit('select', {
      entryId: data.entryId,
      entryType: data.entryType,
      entryKey: data.entryKey,
      briefDescription: data.briefDescription || ''
    })
  }
}

/**
 * 从 entryInfo 提取 HTTP 方法
 */
const extractHttpMethod = (entryInfo: string): string => {
  if (!entryInfo) return ''
  try {
    const info = JSON.parse(entryInfo)
    return info.method || ''
  } catch {
    return ''
  }
}
</script>

<style scoped>
.entry-point-list {
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.toolbar {
  display: flex;
  align-items: center;
  padding: 10px 12px;
  border-bottom: 1px solid var(--el-border-color-light);
  flex-shrink: 0;
}

.list-body {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.scroll-container {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
}

.entry-tree {
  padding: 4px 0;
}

.load-more-sentinel {
  height: 1px;
  width: 100%;
}

.list-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 12px;
  border-top: 1px solid var(--el-border-color-light);
  background: var(--el-fill-color-lighter);
  font-size: 12px;
  color: var(--el-text-color-secondary);
  flex-shrink: 0;
}

.footer-count {
  font-variant-numeric: tabular-nums;
}

.footer-status {
  color: var(--el-color-primary);
}

.footer-done {
  color: var(--el-text-color-placeholder);
}

.group-node {
  display: flex;
  align-items: center;
  gap: 8px;
}

.group-count {
  color: #999;
  font-size: 12px;
}

.entry-node {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.entry-key {
  font-family: monospace;
  font-size: 13px;
  word-break: break-all;
}

.entry-desc {
  color: #666;
  font-size: 12px;
  margin-left: 8px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.entry-key-cell {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.method-tag {
  font-size: 11px;
}

.desc-text {
  color: #666;
  font-size: 12px;
  margin-top: 2px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.empty-state {
  padding: 20px;
}
</style>