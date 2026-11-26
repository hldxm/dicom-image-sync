import { createRouter, createWebHashHistory } from 'vue-router'
import OverviewView from './views/OverviewView.vue'
import HospitalView from './views/HospitalView.vue'
import FailuresView from './views/FailuresView.vue'
import StorageView from './views/StorageView.vue'
import ServiceView from './views/ServiceView.vue'

// hash 路由：静态文件直出无需服务端 history 回退
export default createRouter({
  history: createWebHashHistory(),
  // 页面切换回到顶部：详情页较长，从卡片点进来应从头看起（返回/前进保留原位置）
  scrollBehavior(to, from, savedPosition) {
    return savedPosition || { top: 0, left: 0 }
  },
  routes: [
    { path: '/', name: 'overview', component: OverviewView },
    { path: '/hospital/:code?', name: 'hospital', component: HospitalView },
    { path: '/failures', name: 'failures', component: FailuresView },
    { path: '/storage', name: 'storage', component: StorageView },
    { path: '/service', name: 'service', component: ServiceView }
  ]
})
