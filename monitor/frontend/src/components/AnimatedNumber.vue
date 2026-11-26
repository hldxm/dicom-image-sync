<template>
  <span ref="element" class="animated-number" :data-value="text">
    <span class="number-accessible">{{ text }}</span>
    <span class="number-columns" aria-hidden="true">
      <span
        v-for="column in columns"
        :key="column.key"
        class="number-slot"
        :class="{ 'number-slot-digit': /\d/.test(column.char) }"
      >
        <span :key="column.char" class="number-current" :class="{ 'number-enter': changed(column) }">
          {{ column.char }}
        </span>
        <span
          v-if="changed(column) && previousColumns[column.key]"
          :key="'old-' + previousColumns[column.key]"
          class="number-previous"
        >
          {{ previousColumns[column.key] }}
        </span>
      </span>
    </span>
  </span>
</template>
<script setup>
import { ref, computed, watch, onBeforeUnmount } from 'vue'
import { digitColumns } from '../lib/digits'
import { useMotion } from '../lib/motion'

const props = defineProps({ value: [String, Number], animate: { type: Boolean, default: true } })
const element = ref(null)
const motion = useMotion(element)
const text = computed(() => String(props.value ?? '—'))
const columns = computed(() => digitColumns(text.value))
const previousColumns = ref({})
const rolling = ref(false)
let timer
function finish() {
  clearTimeout(timer)
  rolling.value = false
  previousColumns.value = {}
}
watch(
  text,
  (next, previous) => {
    finish()
    if (!props.animate || !motion.value || !/\d/.test(previous) || !/\d/.test(next)) return
    previousColumns.value = Object.fromEntries(
      digitColumns(previous).map((column) => [column.key, column.char]),
    )
    rolling.value = true
    timer = setTimeout(finish, 520)
  },
  { flush: 'sync' },
)
watch(
  motion,
  (enabled) => {
    if (!enabled) finish()
  },
  { flush: 'sync' },
)
const changed = (column) =>
  rolling.value && /\d/.test(column.char) && previousColumns.value[column.key] !== column.char
onBeforeUnmount(finish)
</script>
<style scoped>
.animated-number {
  display: inline-flex;
  position: relative;
  vertical-align: baseline;
  font-variant-numeric: tabular-nums;
}
.number-columns {
  display: inline-flex;
  white-space: pre;
}
.number-slot {
  position: relative;
  display: inline-grid;
  overflow: hidden;
  line-height: 1.25;
}
.number-slot-digit {
  min-width: 0.58em;
  text-align: center;
}
.number-current {
  grid-area: 1 / 1;
  display: block;
}
.number-previous {
  position: absolute;
  inset: 0;
  display: block;
  animation: number-out 480ms cubic-bezier(0.22, 0.8, 0.25, 1) both;
}
.number-enter {
  animation: number-in 480ms cubic-bezier(0.22, 0.8, 0.25, 1) both;
}
.number-accessible {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip-path: inset(50%);
  white-space: nowrap;
}
@keyframes number-in {
  from {
    transform: translateY(-105%);
    opacity: 0;
  }
  to {
    transform: translateY(0);
    opacity: 1;
  }
}
@keyframes number-out {
  from {
    transform: translateY(0);
    opacity: 1;
  }
  to {
    transform: translateY(105%);
    opacity: 0;
  }
}
@media (prefers-reduced-motion: reduce) {
  .number-current {
    animation: none;
  }
  .number-previous {
    display: none;
  }
}
</style>
