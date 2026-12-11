<script setup lang="ts">
import { useTeamStore } from '@/stores/team'

/**
 * 页头的团队项目下拉：读写全站唯一的「当前团队项目」（stores/team），
 * 与侧栏顶部的切换器是同一份状态——选项里带项目 id 前 8 位，便于多个同名项目时区分。
 */
const teamStore = useTeamStore()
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
      :label="`${p.name} (${p.id.slice(0, 8)}…)`"
    />
  </el-select>
</template>
