<template>
  <div class="app-shell">
    <aside class="app-aside">
      <router-link class="brand" to="/" aria-label="影像同步监控首页">
        <span class="brand-mark">
          <el-icon><Connection /></el-icon>
        </span>
        <span class="brand-copy">
          <strong>影像同步监控</strong>
          <small>SYNC MONITOR</small>
        </span>
      </router-link>
      <div class="nav-label">
        工作空间
        <span>WORKSPACE</span>
      </div>
      <nav class="side-nav" aria-label="主导航">
        <router-link
          v-for="item in navigation"
          :key="item.path"
          :to="item.path"
          :class="{ active: activeMenu === item.path }"
          :aria-current="activeMenu === item.path ? 'page' : undefined"
          :title="item.label"
        >
          <el-icon><component :is="item.icon" /></el-icon>
          <span>{{ item.label }}</span>
          <el-icon class="nav-arrow"><ArrowRight /></el-icon>
        </router-link>
      </nav>
      <div class="aside-bottom">
        <div class="aside-caption">
          <el-icon><Connection /></el-icon>
          <span>影像数据 · 有序流转</span>
        </div>
        <p>
          连接每一家医院
          <br />
          关注每一次同步
        </p>
        <div class="aside-foot">
          <el-icon><Lock /></el-icon>
          只读监控工作台
        </div>
      </div>
    </aside>
    <div class="app-content">
      <header class="app-header">
        <div class="breadcrumb">
          监控工作台
          <span>/</span>
          <b>{{ currentPage }}</b>
        </div>
        <div class="header-tools">
          <span v-if="store.meta" class="mode-badge" :class="{ live: store.meta.mode === 'live' }">
            <i class="dot"></i>
            {{ store.meta.mode === 'live' ? '实时数据' : '演示数据' }}
          </span>
          <span v-else class="mode-badge">{{ metaError ? '连接失败' : '连接中' }}</span>
          <span class="refresh-note">
            <i class="dot"></i>
            每 {{ store.meta?.snapshotMinutes || 5 }} 分钟更新一次快照
          </span>
          <button
            class="theme-toggle"
            :title="store.dark ? '切换浅色主题' : '切换深色主题'"
            :aria-label="store.dark ? '切换浅色主题' : '切换深色主题'"
            @click="store.dark = !store.dark"
          >
            <el-icon>
              <Sunny v-if="store.dark" />
              <Moon v-else />
            </el-icon>
          </button>
        </div>
      </header>
      <main id="main-content">
        <router-view v-slot="{ Component }">
          <KeepAlive :max="5"><component :is="Component" /></KeepAlive>
        </router-view>
      </main>
      <footer class="app-footer">
        <span>
          DICOM IMAGE SYNC
          <i>·</i>
          影像同步监控
        </span>
        <span>让运行状态清晰可见</span>
      </footer>
    </div>
  </div>
</template>

<script setup>
import { computed, ref } from 'vue'
import { useRoute } from 'vue-router'
import {
  DataLine,
  OfficeBuilding,
  Warning,
  Coin,
  Monitor,
  Moon,
  Sunny,
  Connection,
  ArrowRight,
  Lock,
} from '@element-plus/icons-vue'
import { api, usePoll } from './api'
import { store } from './store'

const route = useRoute()
const navigation = [
  { path: '/', label: '运行总览', icon: DataLine },
  { path: '/hospital', label: '医院详情', icon: OfficeBuilding },
  { path: '/failures', label: '失败明细', icon: Warning },
  { path: '/storage', label: '存储水位', icon: Coin },
  { path: '/service', label: '服务状态', icon: Monitor },
]
const activeMenu = computed(
  () => navigation.find((item) => item.path !== '/' && route.path.startsWith(item.path))?.path || '/',
)
const currentPage = computed(() => navigation.find((item) => item.path === activeMenu.value)?.label)
const metaError = ref(false)
usePoll(async () => {
  try {
    store.meta = await api('/api/meta')
    metaError.value = false
  } catch (e) {
    metaError.value = true
    throw e
  }
  return store.meta
}, 30000)
</script>

<style scoped>
.app-shell {
  min-height: 100vh;
}
.app-aside {
  position: fixed;
  inset: 0 auto 0 0;
  width: 218px;
  background: var(--surface);
  border-right: 1px solid var(--hairline);
  display: flex;
  flex-direction: column;
  z-index: 20;
}
.brand {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 30px 22px 38px;
  color: var(--text-primary);
}
.brand-mark {
  width: 37px;
  height: 37px;
  background: #5279df;
  color: #fff;
  border-radius: 11px;
  display: grid;
  place-items: center;
  box-shadow: 0 5px 12px #5279df30;
  flex: none;
}
.brand-mark .el-icon {
  font-size: 24px;
}
.brand-copy {
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.brand-copy strong {
  font-size: 15px;
  font-weight: 600;
}
.brand-copy small {
  font-size: 9px;
  letter-spacing: 2px;
  color: var(--text-muted);
}
.nav-label {
  display: flex;
  align-items: center;
  gap: 10px;
  margin: 0 25px 15px;
  font-size: 10px;
  color: var(--text-muted);
}
.nav-label span {
  font-size: 8px;
  letter-spacing: 1px;
}
.side-nav {
  display: flex;
  flex-direction: column;
  padding: 0 13px;
  gap: 7px;
}
.side-nav a {
  display: flex;
  align-items: center;
  gap: 13px;
  padding: 14px 15px;
  color: var(--text-secondary);
  border-radius: 9px;
  transition:
    background 0.2s,
    color 0.2s;
}
.side-nav a > .el-icon {
  font-size: 18px;
}
.side-nav a:hover {
  background: var(--surface-soft);
  color: var(--accent);
}
.side-nav a.active {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}
.side-nav .nav-arrow {
  margin-left: auto;
  font-size: 11px;
  opacity: 0;
}
.side-nav a.active .nav-arrow {
  opacity: 1;
}
.aside-bottom {
  margin-top: auto;
  padding: 26px 24px 20px;
}
.aside-caption {
  display: flex;
  gap: 6px;
  align-items: center;
  color: var(--text-secondary);
  font-size: 11px;
}
.aside-caption .el-icon {
  font-size: 16px;
  color: var(--accent);
}
.aside-bottom p {
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.9;
  margin: 14px 0 30px;
}
.aside-foot {
  border-top: 1px solid var(--hairline);
  padding-top: 17px;
  font-size: 10px;
  color: var(--text-muted);
  display: flex;
  gap: 6px;
  align-items: center;
}
.app-content {
  margin-left: 218px;
  min-height: 100vh;
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.app-content main {
  flex: 1;
}
.app-header {
  height: 68px;
  padding: 0 34px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  border-bottom: 1px solid var(--hairline);
  background: var(--surface);
  gap: 16px;
}
.breadcrumb {
  font-size: 12px;
  color: var(--text-muted);
  white-space: nowrap;
}
.breadcrumb span {
  margin: 0 14px;
  color: var(--hairline);
}
.breadcrumb b {
  color: var(--text-secondary);
  font-weight: 400;
}
.header-tools {
  display: flex;
  align-items: center;
  gap: 22px;
}
.mode-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--warning);
  background: var(--warning-soft);
  padding: 5px 9px;
  border-radius: 5px;
  font-size: 10px;
  white-space: nowrap;
}
.mode-badge.live {
  color: var(--good);
  background: var(--good-soft);
}
.mode-badge .dot {
  width: 5px;
  height: 5px;
}
.refresh-note {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 11px;
  color: var(--text-muted);
}
.refresh-note .dot {
  background: var(--accent);
  width: 5px;
  height: 5px;
}
.theme-toggle {
  border: 1px solid var(--hairline);
  border-radius: 9px;
  width: 32px;
  height: 32px;
  display: grid;
  place-items: center;
  background: var(--surface);
  color: var(--text-secondary);
  font-size: 16px;
}
.app-footer {
  padding: 0 34px 22px;
  font-size: 10px;
  color: var(--text-muted);
  display: flex;
  justify-content: space-between;
  letter-spacing: 0.3px;
}
.app-footer i {
  font-style: normal;
  margin: 0 8px;
}
@media (max-width: 1100px) {
  .app-aside {
    width: 184px;
  }
  .app-content {
    margin-left: 184px;
  }
  .brand {
    padding-left: 16px;
    gap: 8px;
  }
  .brand-copy strong {
    font-size: 13px;
  }
  .nav-label span {
    display: none;
  }
  .app-header {
    padding: 0 24px;
  }
  .header-tools {
    gap: 14px;
  }
}
@media (max-width: 900px) {
  .app-aside {
    width: 72px;
  }
  .app-content {
    margin-left: 72px;
  }
  .brand {
    padding: 24px 17px 30px;
  }
  .brand-copy,
  .nav-label,
  .side-nav a span:not(.el-icon),
  .side-nav .nav-arrow,
  .aside-bottom {
    display: none;
  }
  .side-nav {
    padding: 0 12px;
  }
  .side-nav a {
    justify-content: center;
    padding: 14px 0;
  }
  .refresh-note {
    display: none;
  }
}
@media (max-width: 520px) {
  .app-aside {
    position: sticky;
    top: 0;
    width: 100%;
    height: 58px;
    flex-direction: row;
    border-right: 0;
    border-bottom: 1px solid var(--hairline);
    align-items: center;
  }
  .brand {
    padding: 0 12px;
  }
  .brand-mark {
    width: 30px;
    height: 30px;
    border-radius: 8px;
  }
  .brand-mark .el-icon {
    font-size: 20px;
  }
  .side-nav {
    flex: 1;
    flex-direction: row;
    justify-content: space-around;
    gap: 0;
    padding: 0 6px;
  }
  .side-nav a {
    width: 40px;
    padding: 10px 0;
  }
  .app-content {
    margin-left: 0;
  }
  .app-header {
    height: 52px;
    padding: 0 16px;
  }
  .breadcrumb {
    font-size: 11px;
  }
  .breadcrumb span {
    margin: 0 8px;
  }
  .header-tools {
    gap: 8px;
  }
  .app-footer {
    padding: 0 16px 18px;
  }
  .app-footer > span:last-child {
    display: none;
  }
}
</style>
