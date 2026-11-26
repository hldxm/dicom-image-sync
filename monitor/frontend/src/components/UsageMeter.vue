<template>
  <div ref="element" class="usage-meter" :class="{ 'motion-off': !motion }">
    <div
      class="usage-track"
      role="progressbar"
      :aria-label="label"
      :aria-valuenow="known ? value : undefined"
      aria-valuemin="0"
      aria-valuemax="100"
      :aria-valuetext="known ? value.toFixed(1) + '%' : '暂无数据'"
    >
      <div class="usage-fill" :style="{ width: bounded + '%', background: color || meterColor }"></div>
      <span
        v-if="thresholds"
        class="threshold warn"
        :style="{ left: warnline + '%' }"
        :title="'预警线 ' + warnline + '%'"
      ></span>
      <span
        v-if="thresholds"
        class="threshold red"
        :style="{ left: redline + '%' }"
        :title="'停摆红线 ' + redline + '%'"
      ></span>
    </div>
    <div v-if="thresholds" class="usage-legend">
      <span>0%</span>
      <span>
        <i class="dot text-warning"></i>
        预警 {{ warnline }}%
        <i class="dot text-critical"></i>
        停摆 {{ redline }}%
      </span>
      <span>100%</span>
    </div>
  </div>
</template>
<script setup>
import { computed, ref } from 'vue'
import { STATUS } from '../theme'
import { useMotion } from '../lib/motion'
const element = ref(null)
const motion = useMotion(element)
const props = defineProps({
  value: Number,
  warnline: { type: Number, default: 85 },
  redline: { type: Number, default: 95 },
  thresholds: { type: Boolean, default: true },
  color: String,
  label: { type: String, default: '存储使用率' },
})
const known = computed(() => Number.isFinite(props.value) && props.value >= 0)
const bounded = computed(() => (known.value ? Math.min(100, Math.max(0, props.value)) : 0))
const meterColor = computed(() =>
  !known.value
    ? STATUS.grey
    : props.value >= props.redline
      ? STATUS.critical
      : props.value >= props.warnline
        ? STATUS.warning
        : STATUS.good,
)
</script>
<style scoped>
.usage-track {
  position: relative;
  height: 10px;
  border-radius: 4px;
  background: var(--hairline);
}
.usage-fill {
  height: 100%;
  border-radius: inherit;
  transition:
    width 650ms cubic-bezier(0.45, 0, 0.2, 1),
    background-color 400ms ease;
}
.motion-off .usage-fill {
  transition: none;
}
.threshold {
  position: absolute;
  top: -4px;
  width: 2px;
  height: 18px;
}
.warn {
  background: var(--warning);
}
.red {
  background: var(--critical);
}
.usage-legend {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  margin-top: 12px;
  color: var(--text-muted);
  font-size: 10px;
}
.usage-legend > span:nth-child(2) {
  display: flex;
  align-items: center;
  gap: 5px;
}
.usage-legend .dot {
  width: 5px;
  height: 5px;
}
.usage-legend .dot:nth-child(2) {
  margin-left: 9px;
}
</style>
