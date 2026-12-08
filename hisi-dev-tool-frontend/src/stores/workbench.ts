import { defineStore } from 'pinia'
import { workbenchApi } from '@/api/workbench'
import type { WorkbenchItem, WorkbenchSummary, WorkbenchFixRun } from '@/types/workbench'

/** 工作台页面与监视器共享的状态。 */
export const useWorkbenchStore = defineStore('workbench', {
  state: () => ({
    summary: null as WorkbenchSummary | null,
    items: [] as WorkbenchItem[],
    runs: [] as WorkbenchFixRun[],
    loaded: false,
    loading: false,
    /** 跨页面（如日志报告详情页）跳到工作台时的待衔接意图，避免 keep-alive 按 fullPath 拆出两个实例。 */
    pendingHandoff: null as { itemId: number; autofix: boolean } | null,
  }),
  actions: {
    setPendingHandoff(itemId: number, autofix = false) {
      this.pendingHandoff = { itemId, autofix }
    },
    consumePendingHandoff() {
      const h = this.pendingHandoff
      this.pendingHandoff = null
      return h
    },
    async load(force = false) {
      if (this.loading) return
      if (this.loaded && !force) return
      this.loading = true
      try {
        const [summary, items, runs] = await Promise.all([
          workbenchApi.summary(),
          workbenchApi.items(),
          workbenchApi.runs(),
        ])
        this.summary = summary
        this.items = items
        this.runs = runs
        this.loaded = true
      } finally {
        this.loading = false
      }
    },
    async refresh() {
      await this.load(true)
    },
    applyRun(run: WorkbenchFixRun) {
      const index = this.runs.findIndex(r => r.id === run.id)
      if (index >= 0) {
        this.runs[index] = { ...this.runs[index], ...run }
      } else {
        this.runs.unshift(run)
      }
    },
  },
})
