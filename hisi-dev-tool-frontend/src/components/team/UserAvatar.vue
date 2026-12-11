<script setup lang="ts">
import { computed } from 'vue'

/** 姓名首字头像：同一用户颜色稳定（按名字哈希），不依赖外部头像服务。 */
const props = withDefaults(defineProps<{ name?: string | null; size?: number }>(), { name: '', size: 24 })

const PALETTE = ['#2563eb', '#0f7b6c', '#9a5407', '#b42318', '#6941c6', '#c026d3', '#0e7490', '#4d7c0f']

const initial = computed(() => {
  const n = (props.name ?? '').trim()
  return n ? n[0].toUpperCase() : '?'
})

const color = computed(() => {
  let h = 0
  for (const ch of props.name ?? '') h = (h * 31 + ch.charCodeAt(0)) >>> 0
  return PALETTE[h % PALETTE.length]
})
</script>

<template>
  <span
    class="ua"
    :style="{
      width: size + 'px',
      height: size + 'px',
      background: color,
      fontSize: Math.max(10, Math.round(size * 0.48)) + 'px',
    }"
    :title="name || undefined"
    aria-hidden="true"
  >{{ initial }}</span>
</template>

<style scoped>
.ua {
  display: inline-grid;
  place-items: center;
  flex: none;
  border-radius: 50%;
  color: #fff;
  font-weight: 600;
  line-height: 1;
  user-select: none;
}
</style>
