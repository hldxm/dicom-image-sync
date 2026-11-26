<template>
  <div class="page">
    <PageHeader
      eyebrow="WORKSPACE / HOSPITAL"
      :title="data ? data.name + ' · 医院详情' : '医院详情'"
      description="定位处理环节，跟踪扫描进度与积压变化。"
      :updated-at="lastUpdated"
    >
      <el-select v-model="selected" placeholder="选择医院" aria-label="选择医院" class="hospital-select">
        <el-option
          v-for="hospital in hospitalList"
          :key="hospital.code"
          :label="hospital.name"
          :value="hospital.code"
        />
      </el-select>
    </PageHeader>
    <div class="hospital-switch-status" role="status" :aria-busy="switching">
      <span v-if="switching">正在获取{{ requestedName }}的数据，当前显示{{ data.name }}。</span>
      <span v-else-if="data && data.code !== code">
        切换未完成，当前仍显示{{ data.name }}的数据，将自动重试。
      </span>
    </div>
    <DataState :error="error" :warnings="data?.warnings" :loading="loading" :has-data="!!data" />
    <template v-if="data">
      <div class="grid-2">
        <section class="card">
          <div class="card-heading">
            <div>
              <h3>检查状态分布</h3>
              <p>真实占比 · 小类目保底弧长 · 不含人工取消</p>
            </div>
            <span class="soft-tag">四类汇总</span>
          </div>
          <div class="distribution">
            <div class="ring">
              <EChart :option="categoryOpts" :height="188" />
              <div class="ring-total">
                <AnimatedNumber :value="fmtNum(total)" />
                <span>检查总数</span>
              </div>
            </div>
            <div class="category-list">
              <div
                v-for="category in data.categoryCounts"
                :key="category.name"
                class="category-item"
                :title="
                  category.name === '无影像'
                    ? '源目录无影像文件，不属于失败'
                    : category.name === '隔离'
                      ? '阻断/隔离转人工的检查（文件未落库），不计为失败——失败以失败文件（失败明细页同源）计'
                      : undefined
                "
              >
                <span>
                  <i class="dot" :style="{ background: catColors[category.name] }"></i>
                  {{ category.name }}
                </span>
                <b><AnimatedNumber :value="fmtNum(category.value)" /></b>
                <small><AnimatedNumber :value="categoryPercent(category.value)" /></small>
              </div>
            </div>
          </div>
          <p class="card-footnote">环图为检查口径（四类互斥）；失败为文件级指标单列（见下方失败文件行）。无影像为源目录为空的确认结果，不计为失败。</p>
        </section>
        <section class="card">
          <div class="card-heading">
            <div>
              <h3>全量扫描进度</h3>
              <p>已完成分块 / 全部分块</p>
            </div>
            <StatusBadge
              :state="!data.scan?.total ? 'grey' : data.scan.failed > 0 ? 'yellow' : 'green'"
              :label="!data.scan?.total ? '暂无分块数据' : data.scan.failed > 0 ? '存在失败分块' : '扫描正常'"
            />
          </div>
          <template v-if="data.scan">
            <div class="scan-progress">
              <span class="scan-value">
                <AnimatedNumber :value="data.scan.total ? scanPercent.toFixed(1) : '—'" />
                <small v-if="data.scan.total">%</small>
              </span>
              <span class="caption">
                <AnimatedNumber :value="fmtNum(data.scan.done)" />
                /
                <AnimatedNumber :value="fmtNum(data.scan.total)" />
                块
              </span>
            </div>
            <UsageMeter
              :value="data.scan.total ? scanPercent : undefined"
              :thresholds="false"
              :color="BAR_FILL()"
              label="全量扫描完成比例"
            />
            <dl class="metric-list scan-details">
              <div>
                <dt>剩余分块</dt>
                <dd>
                  <AnimatedNumber :value="fmtNum(data.scan.total == null || data.scan.done == null ? null : Math.max(0, data.scan.total - data.scan.done))" />
                  <small>块</small>
                </dd>
              </div>
              <div>
                <dt>扫描失败</dt>
                <dd :class="{ 'text-critical': data.scan.failed > 0 }">
                  <AnimatedNumber :value="fmtNum(data.scan.failed)" />
                  <small>块</small>
                </dd>
              </div>
              <div>
                <dt>预计剩余</dt>
                <dd>
                  <AnimatedNumber :value="scanEta" />
                  <small v-if="scanEta !== '—'">小时</small>
                </dd>
              </div>
              <div>
                <dt>最近推进</dt>
                <dd class="scan-last-ok">{{ data.scan.lastOk || '—' }}</dd>
              </div>
            </dl>
          </template>
          <div v-else class="empty-note">扫描进度尚未采集</div>
        </section>
      </div>

      <div class="grid-2 section-gap">
        <section class="card">
          <div class="card-heading">
            <div>
              <h3>积压变化</h3>
              <p>近 7 天 · 逐小时待处理检查数</p>
            </div>
            <span class="soft-tag">可滚动缩放</span>
          </div>
          <EChart
            :option="backlogOpts"
            :height="255"
            :empty="!data.backlogSeries?.length"
            empty-title="暂无积压采样"
            empty-description="时序采样积累后将显示趋势"
          />
        </section>
        <section class="card">
          <div class="card-heading">
            <div>
              <h3>每日处理量</h3>
              <p>近 30 天 · 对比新发现与完成检查数</p>
            </div>
          </div>
          <EChart
            :option="dailyOpts"
            :height="255"
            :empty="!data.daily?.length"
            empty-title="暂无吞吐数据"
            empty-description="采集可用后将显示每日处理量"
          />
        </section>
      </div>

      <div class="grid-2 section-gap detail-bottom">
        <section class="card reasons-card">
          <div class="card-heading">
            <div>
              <h3>失败原因分布</h3>
              <p>失败文件存量 · 按数量排序</p>
            </div>
            <router-link :to="{ path: '/failures', query: { hospital: data.code } }" class="text-link">
              文件明细
              <el-icon><ArrowRight /></el-icon>
            </router-link>
          </div>
          <EChart
            :option="reasonOpts"
            :height="298"
            :empty="!data.failureReasons?.length"
            :empty-title="data.warnings?.length ? '暂无可用的失败统计' : '无失败记录'"
            :empty-description="data.warnings?.length ? '请先检查上方采集提示' : '当前医院失败存量清单为空'"
          />
        </section>
        <section class="card state-card">
          <div class="card-heading">
            <div>
              <h3>同步状态明细</h3>
              <p>各处理阶段的当前数量与状态性质 · 零值不占位</p>
            </div>
            <span class="soft-tag">{{ data.stateCounts?.length || 0 }} 项状态</span>
          </div>
          <el-table :data="data.stateCounts" row-key="name" size="small" style="width: 100%">
            <el-table-column prop="name" label="处理状态" min-width="140" />
            <el-table-column label="性质" min-width="120">
              <template #default="{ row }">
                <span class="nature-label" :class="'nature-' + natureOf(row.name).type">
                  <i class="dot"></i>
                  {{ natureOf(row.name).text }}
                </span>
              </template>
            </el-table-column>
            <el-table-column prop="value" label="检查数" width="100" align="right" class-name="table-num">
              <template #default="{ row }"><AnimatedNumber :value="fmtNum(row.value)" /></template>
            </el-table-column>
          </el-table>
          <p class="card-footnote">已隔离只计下载/解析面（文件未落库、待人工处置）；登记裁决面隔离已计入成功，不在监控显示。</p>
          <p v-if="data.failedFiles > 0" class="state-failed">
            <i class="dot"></i>
            失败文件
            <b class="text-critical"><AnimatedNumber :value="fmtNum(data.failedFiles)" /></b>
            个（与失败明细页同源 · 待治理清单，只增不减直到人工处置，分布见左侧失败原因）
          </p>
        </section>
      </div>
    </template>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowRight } from '@element-plus/icons-vue'
import { api, usePoll, fmtNum, PAGE_POLL_MS } from '../api'
import { store } from '../store'
import { hospitalName } from '../lib/hospitals'
import { CATEGORY_COLORS, BAR_FILL } from '../theme'
import { categoryRingOption, backlogOption, dailyOption, reasonsBarOption } from '../lib/charts'
import EChart from '../components/EChart.vue'
import PageHeader from '../components/PageHeader.vue'
import AnimatedNumber from '../components/AnimatedNumber.vue'
import DataState from '../components/DataState.vue'
import StatusBadge from '../components/StatusBadge.vue'
import UsageMeter from '../components/UsageMeter.vue'

const route = useRoute()
const router = useRouter()
const hospitalList = computed(() => store.meta?.hospitals || [])
const code = ref(route.params.code || hospitalList.value[0]?.code || 'xxx1')
watch(
  () => [route.path, route.params.code],
  () => {
    if (route.path.startsWith('/hospital')) code.value = route.params.code || code.value
  },
)
const selected = computed({
  get: () => code.value,
  set: (value) => router.replace(value ? '/hospital/' + value : '/hospital'),
})
const { data, error, loading, lastUpdated, refresh } = usePoll(
  () => api('/api/hospitals/' + code.value),
  PAGE_POLL_MS,
)
// Keep the displayed hospital's identity and charts until the new response commits atomically.
const requestedName = computed(() =>
  hospitalName(code.value, hospitalList.value.find((h) => h.code === code.value)?.name),
)
const switching = computed(() => !!data.value && data.value.code !== code.value && loading.value)
watch(code, () => refresh())
const catColors = computed(() => CATEGORY_COLORS())
const categoryOpts = computed(() => categoryRingOption(data.value?.categoryCounts))
const total = computed(() =>
  data.value?.categoryCounts == null ? null : data.value.categoryCounts.reduce((sum, category) => sum + category.value, 0),
)
const categoryPercent = (value) =>
  !total.value
    ? '—'
    : value > 0 && value / total.value < 0.001
      ? '< 0.1%'
      : ((100 * value) / total.value).toFixed(1) + '%'
const backlogOpts = computed(() => backlogOption(data.value?.backlogSeries))
const dailyOpts = computed(() => dailyOption(data.value?.daily))
const reasonOpts = computed(() => reasonsBarOption(data.value?.failureReasons))
const scanPercent = computed(() =>
  data.value?.scan?.total
    ? Math.min(100, Math.max(0, (data.value.scan.done / data.value.scan.total) * 100))
    : 0,
)
const scanEta = computed(() => {
  const scan = data.value?.scan
  if (!scan?.total) return '—'
  if (scan.done >= scan.total) return '0'
  return scan.etaHours > 0 ? scan.etaHours.toFixed(1) : '—'
})
const NATURE = {
  执行中: { text: '执行中', type: 'active' },
  成功稳态: { text: '成功稳态', type: 'good' },
  可自动恢复: { text: '终态 · 可自动恢复', type: 'warning' },
  终态: { text: '终态', type: 'neutral' },
}
const STATE_NATURE = {
  已发现: '执行中',
  静默判稳中: '执行中',
  待下载: '执行中',
  下载解析中: '执行中',
  暂存待发布: '执行中',
  收尾中: '执行中',
  追加中: '执行中',
  文件已传输: '成功稳态',
  '已收尾（下载完成）': '成功稳态',
  FTP持续不可达: '可自动恢复',
  确定性解析失败: '可自动恢复',
  无影像文件: '可自动恢复',
  已隔离: '终态',
  已取消: '终态',
}
const natureOf = (name) => NATURE[STATE_NATURE[name]] || { text: '未知', type: 'neutral' }
</script>

<style scoped>
.hospital-select {
  width: 172px;
}
.hospital-switch-status {
  height: 20px;
  margin-top: -17px;
  margin-bottom: 7px;
  font-size: 11px;
  color: var(--text-muted);
}
.distribution {
  display: grid;
  grid-template-columns: 180px minmax(0, 1fr);
  align-items: center;
  gap: 22px;
}
.ring {
  position: relative;
  min-width: 0;
}
.ring-total {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  pointer-events: none;
}
.ring-total > .animated-number {
  font-size: 23px;
  font-weight: 600;
}
.ring-total > span:last-child {
  font-size: 11px;
  color: var(--text-muted);
}
.category-list {
  display: flex;
  flex-direction: column;
  gap: 20px;
}
.category-item {
  display: grid;
  grid-template-columns: minmax(70px, 1fr) auto 46px;
  align-items: center;
  gap: 10px;
  font-size: 12px;
}
.category-item > span {
  display: flex;
  align-items: center;
  gap: 7px;
  color: var(--text-secondary);
}
.category-item b {
  font-weight: 400;
  font-size: 16px;
  font-variant-numeric: tabular-nums;
}
.category-item small {
  text-align: right;
  color: var(--text-muted);
  font-size: 10px;
}
.card-footnote {
  font-size: 10px;
  color: var(--text-muted);
  margin: 10px 0 0;
}
.scan-progress {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  margin: 22px 0;
}
.scan-value {
  font-size: 47px;
  font-weight: 500;
  letter-spacing: -1px;
  color: var(--accent);
}
.scan-value small {
  font-size: 20px;
  margin-left: 4px;
}
.scan-details {
  border-top: 1px solid var(--hairline);
  padding-top: 20px;
  margin: 27px 0 0;
}
.scan-details dd {
  font-size: 23px;
}
.scan-details dd.scan-last-ok {
  font-size: 15px;
  line-height: 31px;
  font-variant-numeric: tabular-nums;
}
.detail-bottom {
  align-items: start;
}
.nature-label {
  display: inline-flex;
  gap: 6px;
  align-items: center;
  font-size: 10px;
  color: var(--text-muted);
}
.nature-active {
  color: var(--accent);
}
.nature-good {
  color: var(--good);
}
.nature-warning {
  color: var(--warning);
}
.nature-label .dot {
  width: 5px;
  height: 5px;
}
.state-card :deep(.el-table td.el-table__cell) {
  padding: 9px 0;
}
.state-failed {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 10px 0 0;
  padding-top: 10px;
  border-top: 1px solid var(--hairline);
  font-size: 11px;
  color: var(--text-muted);
}
.state-failed .dot {
  width: 5px;
  height: 5px;
  background: var(--critical);
  flex: none;
}
.state-failed b {
  font-weight: 500;
}
.empty-icon {
  font-size: 36px;
  color: var(--good);
  margin-bottom: 14px;
}
.reasons-card .empty-note {
  padding-top: 56px;
  padding-bottom: 56px;
}
@media (max-width: 1250px) {
  .distribution {
    grid-template-columns: 145px minmax(0, 1fr);
    gap: 10px;
  }
  .category-item {
    gap: 6px;
    grid-template-columns: minmax(60px, 1fr) auto;
  }
  .category-item small {
    display: none;
  }
}
@media (max-width: 1000px) {
  .grid-2 {
    grid-template-columns: 1fr;
  }
  .distribution {
    grid-template-columns: 180px minmax(0, 1fr);
  }
  .category-item {
    grid-template-columns: 1fr auto 50px;
  }
  .category-item small {
    display: block;
  }
}
@media (max-width: 440px) {
  .distribution {
    grid-template-columns: 135px minmax(0, 1fr);
  }
  .category-item {
    grid-template-columns: 1fr auto;
  }
  .category-item small {
    display: none;
  }
  .category-item b {
    font-size: 14px;
  }
  .scan-details dd {
    font-size: 20px;
  }
}
</style>
