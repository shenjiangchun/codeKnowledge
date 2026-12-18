<script setup lang="ts">
import { computed, watch } from 'vue'
import { usePeopleNames } from '@/views/team/usePeopleNames'

/**
 * 显示一个人的名字：有姓名显示姓名（悬停提示 @用户名），没姓名只显示用户名。
 * 判断「是不是我 / 是不是作者」不在这里做——那些一律比 username。
 */
const props = withDefaults(defineProps<{
  /** 用户名（身份判断用的那个值） */
  username?: string | null
  /** 用户 id：有就一并查，时间线里按 id 找姓名时用得上 */
  id?: string | number | null
  /** 用户名为空时显示的文字 */
  fallback?: string
}>(), { username: '', id: null, fallback: '—' })

const names = usePeopleNames()
watch(() => [props.username, props.id], () => names.ensure([props.username], [props.id]), { immediate: true })

const text = computed(() => (props.username ?? '').trim() ? names.nameOf(props.username) : props.fallback)
const hint = computed(() => names.hintOf(props.username))
</script>

<template>
  <span class="person-name" :title="hint || undefined">{{ text }}</span>
</template>

<style scoped>
.person-name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
