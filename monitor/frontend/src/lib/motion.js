import { ref, computed, onMounted, onBeforeUnmount, onActivated, onDeactivated } from 'vue'

// One visibility/preference listener and one observer for all animated metrics.
const documentVisible = ref(true)
const reducedMotion = ref(false)
const targets = new Map()
let subscribers = 0
let observer
let preference
const syncVisibility = () => {
  documentVisible.value = document.visibilityState !== 'hidden'
}
const syncPreference = () => {
  reducedMotion.value = !!preference?.matches
}

export function useMotion(target) {
  const active = ref(true)
  const inViewport = ref(true)
  const allowed = computed(
    () => active.value && inViewport.value && documentVisible.value && !reducedMotion.value,
  )
  let observed
  onMounted(() => {
    if (++subscribers === 1) {
      syncVisibility()
      preference = globalThis.matchMedia?.('(prefers-reduced-motion: reduce)')
      syncPreference()
      document.addEventListener?.('visibilitychange', syncVisibility)
      preference?.addEventListener?.('change', syncPreference)
      if (globalThis.IntersectionObserver)
        observer = new IntersectionObserver((entries) => {
          for (const entry of entries) {
            const visible = targets.get(entry.target)
            if (visible) visible.value = entry.isIntersecting
          }
        })
    }
    observed = target.value
    if (observed && observer) {
      targets.set(observed, inViewport)
      observer.observe(observed)
    }
  })
  onActivated(() => {
    active.value = true
  })
  onDeactivated(() => {
    active.value = false
  })
  onBeforeUnmount(() => {
    if (observed && observer) {
      observer.unobserve(observed)
      targets.delete(observed)
    }
    if (--subscribers === 0) {
      document.removeEventListener?.('visibilitychange', syncVisibility)
      preference?.removeEventListener?.('change', syncPreference)
      observer?.disconnect()
      observer = null
      targets.clear()
    }
  })
  return allowed
}
