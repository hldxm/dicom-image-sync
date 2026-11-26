<template>
  <span class="status-badge" :class="'status-' + state"
    ><i class="dot"></i>{{ label || labels[state] || '未知' }}</span
  >
</template>
<script setup>
defineProps({ state: { type: String, default: 'grey' }, label: String })
const labels = { green: '运行正常', yellow: '需要关注', red: '存在失败', grey: '状态未知' }
</script>
<style scoped>
.status-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
  font-size: 11px;
  padding: 5px 9px;
  border-radius: 6px;
  line-height: 1.3;
  color: var(--text-muted);
  background: var(--surface-soft);
}
.status-green {
  color: var(--good);
  background: var(--good-soft);
}
.status-yellow {
  color: var(--warning);
  background: var(--warning-soft);
}
.status-red {
  color: var(--critical);
  background: var(--critical-soft);
}
</style>
