<script setup lang="ts">
import { computed } from 'vue'
import { useTeamStore } from '@/stores/team'

/**
 * 页头的团队项目下拉：读写全站唯一的「当前团队项目」（stores/team），
 * 与侧栏顶部的切换器是同一份状态。只有存在同名项目时才在选项里补 id 前 8 位用来区分
 * （2026-12-16 角色复测：所有页头都挂着「研发平台组 (95f1f84c…)」，内部 id 当常驻后缀很吵）。
 */
const teamStore = useTeamStore()

const duplicatedNames = computed(() => {
  const count = new Map<string, number>()
  for (const p of teamStore.projects) {
    count.set(p.name, (count.get(p.name) ?? 0) + 1)
  }
  return new Set([...count.entries()].filter(([, n]) => n > 1).map(([name]) => name))
})

function optionLabel(name: string, id: string): string {
  return duplicatedNames.value.has(name) ? `${name} (${id.slice(0, 8)}…)` : name
}
</script>

<template>
  <el-select
    :model-value="teamStore.currentId"
    filterable
    :loading="teamStore.loading"
    placeholder="选择团队项目"
    style="width: 260px"
    class="team-project-select"
    @update:model-value="teamStore.setCurrent(String($event))"
  >
    <el-option
      v-for="p in teamStore.projects"
      :key="p.id"
      :value="p.id"
      :label="optionLabel(p.name, p.id)"
    />
  </el-select>
</template>
