<template>
  <div class="echart-frame" :style="{ height: height + 'px' }">
    <div ref="el" class="echart-box" :class="{ 'chart-empty': empty }"></div>
    <div class="echart-placeholder" :class="{ visible: empty }" :aria-hidden="!empty">
      <strong>{{ emptyTitle }}</strong>
      <span>{{ emptyDescription }}</span>
    </div>
  </div>
</template>

<script setup>
/**
 * 保留实例、按系列 id 合并数据，使图形从当前状态过渡到新状态。
 * 缓存页/后台页静默更新，重新显示时 resize，不重放入场动画。
 */
import * as echarts from 'echarts'
import { ref, watch, onMounted, onBeforeUnmount, onActivated, nextTick } from 'vue'
import { useMotion } from '../lib/motion'

const props = defineProps({
  option: { type: Object, default: null },
  height: { type: Number, default: 240 },
  empty: { type: Boolean, default: false },
  emptyTitle: { type: String, default: '暂无数据' },
  emptyDescription: String,
})

// datazoom 转发给父级：吞吐趋势卡靠它做缩放换档（纯前端零请求）
const emit = defineEmits(['datazoom'])

// 暴露实例 getter（实例可能为 null，取方自行判空）：吞吐趋势卡接管滚轮缩放时
// 需要 convertFromPixel/dispatchAction，不便经 option/事件表达的坐标换算走这里
defineExpose({ getChart: () => chart })

const el = ref(null)
const motion = useMotion(el)
let chart = null
let ro = null
const update = (animate = motion.value) => {
  if (!chart || !props.option) return
  chart.setOption(
    { ...props.option, animation: animate, animationDuration: 0, animationDurationUpdate: animate ? 650 : 0 },
    {
      notMerge: false,
      replaceMerge: ['series'],
    },
  )
}

onMounted(() => {
  chart = echarts.init(el.value)
  chart.on('datazoom', (payload) => emit('datazoom', payload))
  // 入场动画由 animationDuration:0 压制，这里按当前动效许可落旗标：
  // animation:false 会连 hover 状态过渡（环图放大等）一并关掉，只在确实禁动效时用
  update(motion.value)
  ro = new ResizeObserver(() => {
    if (chart) chart.resize({ animation: { duration: 0 } })
  })
  ro.observe(el.value)
})

watch(
  () => props.option,
  () => update(),
)
// 对称恢复：keep-alive 切走/标签页隐藏时 update(false) 静默落库，切回时必须把
// animation 旗标重新打开——否则悬浮放大等状态过渡从此变成瞬跳；同数据 setOption
// 无视觉变化，不会重播数据动画
watch(
  motion,
  () => update(),
  { flush: 'sync' },
)
onActivated(async () => {
  await nextTick()
  chart?.resize({ animation: { duration: 0 } })
})

onBeforeUnmount(() => {
  if (ro) ro.disconnect()
  if (chart) {
    chart.dispose()
    chart = null
  }
})
</script>

<style scoped>
.echart-frame {
  position: relative;
  width: 100%;
}
.echart-box {
  width: 100%;
  height: 100%;
  transition: opacity 0.35s ease;
}
.chart-empty {
  opacity: 0;
  pointer-events: none;
}
.echart-placeholder {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  justify-content: center;
  align-items: center;
  gap: 10px;
  text-align: center;
  opacity: 0;
  visibility: hidden;
  pointer-events: none;
  color: var(--text-muted);
  font-size: 12px;
  transition:
    opacity 0.35s ease,
    visibility 0.35s;
}
.echart-placeholder.visible {
  opacity: 1;
  visibility: visible;
}
.echart-placeholder strong {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-secondary);
}
</style>
