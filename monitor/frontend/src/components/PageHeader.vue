<template>
  <header class="page-heading">
    <div>
      <div class="eyebrow">{{ eyebrow }}</div>
      <h1 class="page-title">{{ title }}</h1>
      <p class="page-sub">{{ description }}</p>
    </div>
    <div class="page-actions">
      <slot />
      <span v-if="updatedAt" class="updated-hint">更新于 {{ timeText }}</span>
    </div>
  </header>
</template>
<script setup>
import { computed } from 'vue'
const props = defineProps({
  title: String,
  description: String,
  eyebrow: String,
  updatedAt: [Date, String],
})
const timeText = computed(() =>
  props.updatedAt instanceof Date
    ? props.updatedAt.toLocaleTimeString('zh-CN', { hour12: false })
    : props.updatedAt,
)
</script>
<style scoped>
.page-heading {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 20px;
  margin-bottom: 26px;
}
.page-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-shrink: 0;
}
@media (max-width: 1050px) {
  .page-actions .updated-hint {
    display: none;
  }
}
@media (max-width: 760px) {
  .page-heading {
    align-items: flex-start;
    flex-wrap: wrap;
    gap: 14px;
    margin-bottom: 20px;
  }
  .page-actions {
    flex-wrap: wrap;
  }
}
</style>
