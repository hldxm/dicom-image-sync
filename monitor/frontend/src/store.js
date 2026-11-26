import { reactive, watch } from 'vue'

/** 全局轻量状态：主题（持久化）、后端元信息。 */
export const store = reactive({
  dark: localStorage.getItem('sm-dark') === '1',
  meta: null
})

watch(
  () => store.dark,
  v => {
    document.documentElement.classList.toggle('dark', v)
    localStorage.setItem('sm-dark', v ? '1' : '0')
  },
  { immediate: true }
)
