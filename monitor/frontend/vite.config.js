import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 产物直接写入后端 static（打包进 jar）；开发时 /api 代理到本机 18090
export default defineConfig({
  plugins: [vue()],
  server: {
    port: 5173,
    proxy: {
      '/api': process.env.MONITOR_API_TARGET || 'http://localhost:18090',
    },
  },
  build: {
    outDir: '../src/main/resources/static',
    emptyOutDir: true,
  },
})
