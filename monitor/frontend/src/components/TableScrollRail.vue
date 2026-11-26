<template>
  <div ref="host" class="table-scroll-shell">
    <div
      v-show="dimensions.visible"
      ref="rail"
      class="table-top-scroll"
      :style="{ width: dimensions.width + 'px' }"
      tabindex="0"
      role="region"
      aria-label="表格顶部横向滚动条"
    >
      <div :style="{ width: dimensions.contentWidth + 'px' }" />
    </div>
    <slot />
  </div>
</template>

<script setup>
import { nextTick, onActivated, onBeforeUnmount, onDeactivated, onMounted, onUpdated, ref } from 'vue'
import { connectTableScroll } from '../lib/tableScroll'

const host = ref(null)
const rail = ref(null)
const dimensions = ref({ width: 0, contentWidth: 0, visible: false })
let bridge
let observer
let disposed = false
const disconnect = () => {
  bridge?.disconnect()
  observer?.disconnect()
  bridge = null
  observer = null
}
const bind = async () => {
  await nextTick()
  if (disposed) return
  disconnect()
  const viewport = host.value?.querySelector?.('.el-table__body-wrapper .el-scrollbar__wrap')
  if (!viewport || !rail.value) return
  bridge = connectTableScroll(viewport, rail.value, (size) => {
    if (Object.keys(size).some((key) => size[key] !== dimensions.value[key])) dimensions.value = size
    // The rail may have just become visible or wider; sync after its DOM width commits.
    nextTick(() => {
      if (bridge && rail.value) rail.value.scrollLeft = viewport.scrollLeft
    })
  })
  if (typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(() => bridge?.measure())
    observer.observe(viewport)
    const body = viewport.querySelector('.el-table__body')
    if (body) observer.observe(body)
  }
}
onMounted(bind)
onActivated(bind)
onUpdated(() => bridge?.measure())
onDeactivated(disconnect)
onBeforeUnmount(() => {
  disposed = true
  disconnect()
})
</script>

<style scoped>
.table-scroll-shell {
  min-width: 0;
}
.table-top-scroll {
  position: sticky;
  top: 0;
  z-index: 3;
  max-width: 100%;
  overflow-x: scroll;
  overflow-y: hidden;
  background: var(--surface);
  scrollbar-color: var(--text-muted) var(--surface-soft);
}
.table-top-scroll > div {
  height: 1px;
}
.table-top-scroll:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}
</style>
