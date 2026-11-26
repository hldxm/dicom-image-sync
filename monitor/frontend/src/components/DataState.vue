<template>
  <div v-if="error" class="data-error" role="alert">
    <el-icon><Warning /></el-icon>
    <div>
      <strong>数据更新失败</strong>
      <p>
        {{ error }}。{{
          hasData ? '当前保留上次成功获取的数据，请留意更新时间。' : '暂时无法获取数据，将自动重试。'
        }}
      </p>
    </div>
  </div>
  <el-alert
    v-for="(warning, index) in warnings || []"
    :key="index"
    class="data-warning"
    type="warning"
    :closable="false"
    show-icon
    :title="warning"
  />
  <div v-if="loading && !hasData" class="card initial-loading" role="status">
    <el-skeleton :rows="5" animated /><span class="caption">正在获取监控数据…</span>
  </div>
</template>
<script setup>
import { Warning } from '@element-plus/icons-vue'
defineProps({ error: String, warnings: Array, loading: Boolean, hasData: Boolean })
</script>
<style scoped>
.data-error {
  display: flex;
  gap: 12px;
  color: var(--critical);
  background: var(--critical-soft);
  border: 1px solid color-mix(in srgb, var(--critical) 22%, transparent);
  border-radius: 10px;
  padding: 15px 18px;
  margin-bottom: 18px;
  font-size: 12px;
}
.data-error .el-icon {
  font-size: 19px;
}
.data-error strong {
  font-weight: 500;
}
.data-error p {
  margin: 5px 0 0;
  line-height: 1.6;
}
.data-warning {
  margin-bottom: 14px;
  --el-alert-bg-color: var(--warning-soft);
}
.initial-loading {
  margin-bottom: 20px;
}
.initial-loading .caption {
  display: block;
  margin-top: 16px;
}
</style>
