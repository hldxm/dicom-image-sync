<template>
  <div class="page">
    <PageHeader
      eyebrow="WORKSPACE / FAILURES"
      title="失败明细"
      description="从失败原因定位到具体文件，让每一条失败都有处理方向。"
      :updated-at="lastUpdated"
    />
    <section class="card failure-table">
      <div class="failure-filters">
        <div class="filter-field">
          <span class="filter-label">医院范围</span>
          <el-select
            v-model="hospital"
            :empty-values="[null, undefined]"
            placeholder="全部医院"
            aria-label="按医院筛选"
            class="hospital-filter"
            popper-class="failure-filter-menu"
          >
            <el-option label="全部医院" value="">
              <div class="filter-option">
                <span>全部医院</span>
                <span class="option-status" :class="countTone(allHospitalCount)">
                  <i class="dot"></i>
                  {{
                    allHospitalCount == null
                      ? '统计待获取'
                      : allHospitalCount > 0
                        ? '有失败 · ' + fmtNum(allHospitalCount)
                        : '无失败记录'
                  }}
                </span>
              </div>
            </el-option>
            <el-option v-for="item in hospitalOptions" :key="item.code" :label="item.name" :value="item.code">
              <div class="filter-option">
                <span>{{ item.name }}</span>
                <span class="option-status" :class="countTone(item.count)">
                  <i class="dot"></i>
                  {{
                    item.count == null
                      ? '统计待获取'
                      : item.count > 0
                        ? '有失败 · ' + fmtNum(item.count)
                        : '无失败记录'
                  }}
                </span>
              </div>
            </el-option>
          </el-select>
        </div>
        <div class="filter-field">
          <span class="filter-label">
            失败原因
          </span>
          <el-select
            v-model="reason"
            :empty-values="[null, undefined]"
            placeholder="全部失败原因"
            aria-label="按失败原因筛选"
            class="reason-filter"
            popper-class="failure-filter-menu"
          >
            <el-option label="全部失败原因" value="">
              <div class="filter-option">
                <span>全部失败原因</span>
                <span class="option-count" :class="countTone(allReasonCount)">
                  {{ fmtNum(allReasonCount) }}
                </span>
              </div>
            </el-option>
            <el-option
              v-for="item in reasonOptions"
              :key="item.value"
              :label="item.label"
              :value="item.value"
            >
              <div class="filter-option">
                <span>{{ item.label }}</span>
                <span class="option-count" :class="countTone(item.count)">{{ fmtNum(item.count) }}</span>
              </div>
            </el-option>
          </el-select>
        </div>
        <button v-if="hospital || reason" class="reset-button" @click="resetFilters">重置筛选</button>
      </div>
      <div class="failure-summary">
        <span class="summary-icon" :class="countTone(data?.total)">
          <el-icon><DocumentRemove /></el-icon>
        </span>
        <div class="summary-main">
          <div class="kpi-label">{{ filtersPending ? '上次筛选下的失败文件' : '当前筛选下的失败文件' }}</div>
          <div class="summary-result">
            <div class="kpi-value">
              <AnimatedNumber :value="fmtNum(data?.total)" />
              <small>条</small>
            </div>
            <span class="summary-scope">{{ displayedScope }}</span>
          </div>
        </div>
        <span class="summary-caption">
          <el-icon><InfoFilled /></el-icon>
          点击行首箭头查看处置指引
        </span>
      </div>
      <div class="filter-update" role="status">
        {{
          filtersPending
            ? loading
              ? '正在更新筛选结果，暂时保留上次记录…'
              : '筛选更新未完成，暂时保留上次记录，将自动重试。'
            : loading
              ? '正在同步最新数据…'
              : '医院状态按失败文件存量判断'
        }}
      </div>
      <DataState :error="error" :warnings="data?.warnings" :has-data="!!data" />
      <TableScrollRail>
        <el-table
          :data="items"
          row-key="id"
          style="width: 100%"
          :aria-busy="loading"
          :empty-text="
            loading
              ? '正在加载…'
              : error
                ? '暂时无法获取失败清单'
                : data?.warnings?.length
                  ? '数据采集不完整，请查看上方提示'
                  : '当前条件下没有失败记录'
          "
        >
          <el-table-column type="expand" width="40">
            <template #default="{ row }">
              <div class="expand-body">
                <div class="guidance-box">
                  <el-icon><Guide /></el-icon>
                  <div>
                    <strong>处置指引</strong>
                    <p>{{ guidanceOf(row.reason) }}</p>
                  </div>
                </div>
                <dl>
                  <dt>所属目录</dt>
                  <dd class="mono">{{ row.studyRoot || '—' }}</dd>
                  <dt>完整路径</dt>
                  <dd class="mono">{{ row.remotePath || '—' }}</dd>
                </dl>
                <p class="path-note">
                  路径中的点分数字串（如 1.2.840…）是 DICOM UID：医院 PACS 对检查与文件的原始命名，并非路径错误。
                </p>
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="id" label="ID" width="75" class-name="table-num" />
          <el-table-column label="医院" min-width="95">
            <template #default="{ row }">
              <router-link :to="'/hospital/' + row.hospital" class="hospital-link">
                {{ hospitalName(row.hospital) }}
              </router-link>
            </template>
          </el-table-column>
          <el-table-column label="失败原因" min-width="175">
            <template #default="{ row }">
              <span class="reason-tag">
                <i class="dot"></i>
                {{ row.reason }}
              </span>
            </template>
          </el-table-column>
          <el-table-column prop="remotePath" label="文件路径" min-width="235" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="mono file-path">{{ row.remotePath }}</span>
            </template>
          </el-table-column>
          <el-table-column label="文件大小" width="100" align="right" class-name="table-num">
            <template #default="{ row }"><AnimatedNumber :value="fmtBytes(row.sizeBytes)" /></template>
          </el-table-column>
          <el-table-column label="失败时间" width="154">
            <template #default="{ row }">
              <span :class="{ caption: !row.failedAt }">{{ row.failedAt || '尚未采集' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="重试" width="74" align="right" class-name="table-num">
            <template #default="{ row }">
              <span :class="{ 'text-warning': row.retries >= 5 }">{{ row.retries == null ? '尚未采集' : row.retries + ' 次' }}</span>
            </template>
          </el-table-column>
        </el-table>
      </TableScrollRail>
      <div class="pager-row">
        <span class="caption">每页 {{ size }} 条 · 展开记录获取处置建议</span>
        <el-pagination
          v-model:current-page="page"
          :page-size="size"
          :total="total"
          :disabled="loading || filtersPending || data?.total == null"
          layout="total, prev, pager, next"
          :pager-count="5"
          background
        />
      </div>
    </section>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { DocumentRemove, Guide, InfoFilled } from '@element-plus/icons-vue'
import { api, usePoll, fmtNum, fmtBytes, PAGE_POLL_MS } from '../api'
import { store } from '../store'
import { hospitalName as displayHospitalName } from '../lib/hospitals'
import PageHeader from '../components/PageHeader.vue'
import AnimatedNumber from '../components/AnimatedNumber.vue'
import DataState from '../components/DataState.vue'
import TableScrollRail from '../components/TableScrollRail.vue'

const route = useRoute()
const hospitalList = computed(() => store.meta?.hospitals || [])
const hospital = ref(typeof route.query.hospital === 'string' ? route.query.hospital : '')
const reason = ref('')
const page = ref(1)
const size = 20
const { data, error, loading, lastUpdated, refresh } = usePoll(
  async () => {
    const filter = { hospital: hospital.value, reason: reason.value, page: page.value }
    const qs = new URLSearchParams()
    if (hospital.value) qs.set('hospital', hospital.value)
    if (reason.value) qs.set('reason', reason.value)
    qs.set('page', page.value)
    qs.set('size', size)
    return { ...(await api('/api/failures?' + qs.toString())), filter }
  },
  PAGE_POLL_MS,
)
const items = computed(() => data.value?.items || [])
const total = computed(() => data.value?.total || 0)
const filtersPending = computed(
  () =>
    !!data.value &&
    (data.value.filter.hospital !== hospital.value ||
      data.value.filter.reason !== reason.value ||
      data.value.filter.page !== page.value),
)
const hospitalOptions = computed(() =>
  hospitalList.value.map((item) => ({
    ...item,
    count: data.value?.hospitalCounts?.find((count) => count.value === item.code)?.count,
  })),
)
const allHospitalCount = computed(() =>
  data.value?.hospitalCounts?.reduce((sum, item) => sum + item.count, 0),
)
const reasonOptions = computed(() =>
  (data.value?.reasons || []).map((label) => ({
    value: label,
    label,
    count:
      data.value?.filter.hospital === hospital.value
        ? data.value?.reasonCounts?.find((item) => item.value === label)?.count
        : undefined,
  })),
)
const allReasonCount = computed(() =>
  data.value?.filter.hospital === hospital.value
    ? data.value?.reasonCounts?.reduce((sum, item) => sum + item.count, 0)
    : undefined,
)
const countTone = (count) => (count == null ? 'count-unknown' : count > 0 ? 'count-critical' : 'count-good')
const displayedScope = computed(() => {
  const filter = data.value?.filter || { hospital: hospital.value, reason: reason.value }
  return (
    (filter.hospital ? hospitalName(filter.hospital) : '全部医院') + ' / ' + (filter.reason || '全部失败原因')
  )
})
watch([hospital, reason, page], ([h, r], [oldH, oldR]) => {
  if ((h !== oldH || r !== oldR) && page.value !== 1) {
    page.value = 1
    return
  }
  refresh()
})
watch(
  () => [route.path, route.query.hospital],
  ([, value]) => {
    if (route.path !== '/failures') return
    hospital.value = typeof value === 'string' ? value : ''
    reason.value = ''
    page.value = 1
  },
)
const resetFilters = () => {
  hospital.value = ''
  reason.value = ''
}
const hospitalName = (code) =>
  displayHospitalName(code, hospitalList.value.find((item) => item.code === code)?.name)
const GUIDANCE = {
  传输失败: '检查医院 FTP 连通性、账号权限与网络；间歇性失败系统会自动重试，持续失败需检查数据源服务器端。',
  解析失败: '多为文件损坏或非标准影像文件；抽样人工验证，反复出现时收集样本反馈上游。',
  '文件损坏（确定性）':
    '确认文件是否超限或结构异常；超限文件走扩限申请流程，内容性损坏需与上游核对原始文件。',
  '数据缺陷（SOP标识缺失）': '关键影像标识缺失，属于源端导出问题；通知医院上游补齐标识后重新推送。',
  '数据缺陷（序列标识非法）': '序列标识缺失或非法，属于源端数据问题；通知医院上游修正后重新推送。',
  '归属不明（文件可能未同步）':
    '中台无该影像成功记录＝文件本体可能未同步，属真缺口：核对源端路径与在库情况，确认无主后走人工裁决或医院重推。',
  源端已删: '医院在同步完成前删除了源文件，非系统缺陷；系统保留此记录，文件重新出现时会自动恢复下载，无需处理。',
}
const guidanceOf = (reason) => GUIDANCE[reason] || '联系系统管理员，并提供文件路径与失败时间。'
</script>

<style scoped>
.failure-table {
  padding-top: 24px;
}
.failure-filters {
  display: flex;
  align-items: flex-end;
  flex-wrap: wrap;
  gap: 16px;
  padding-bottom: 24px;
  border-bottom: 1px solid var(--hairline);
}
.filter-field {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.filter-label {
  color: var(--text-secondary);
  font-size: 12px;
}
/* 网格透传：医院名/状态分列，状态列宽由全部行的最宽描述共享决定（subgrid），
   圆点列 = 最宽描述的左缘——"圆点在左+对齐"前提下最靠右的位置 */
.filter-option {
  display: contents;
}
.option-status {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  font-weight: 400;
  flex: none;
  white-space: nowrap;
}
.option-status .dot {
  width: 5px;
  height: 5px;
}
.option-count {
  min-width: 28px;
  text-align: right;
  /* 网格列内右对齐：数字统一贴列右缘（=菜单右缘） */
  justify-self: end;
  font-variant-numeric: tabular-nums;
  font-size: 12px;
}
.count-good {
  color: var(--good);
}
.count-critical {
  color: var(--critical);
}
.count-unknown {
  color: var(--text-muted);
}
.failure-summary {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 26px 0 8px;
}
.summary-icon {
  width: 48px;
  height: 48px;
  flex-shrink: 0;
  display: grid;
  place-items: center;
  background: var(--surface-soft);
  font-size: 23px;
  border-radius: 12px;
}
.summary-icon.count-critical {
  background: var(--critical-soft);
}
.summary-icon.count-good {
  background: var(--good-soft);
}
.summary-main {
  min-width: 0;
}
.summary-result {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 6px 18px;
}
.summary-scope {
  font-size: 12px;
  color: var(--text-secondary);
}
.failure-summary .kpi-value {
  margin-top: 6px;
  font-size: 34px;
}
.summary-caption {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-left: auto;
  color: var(--text-muted);
  font-size: 11px;
}
.filter-update {
  min-height: 18px;
  margin: 0 0 18px 64px;
  font-size: 11px;
  color: var(--text-muted);
}
.hospital-filter {
  width: 264px;
}
.reason-filter {
  width: 310px;
}
.reset-button {
  border: 0;
  background: none;
  color: var(--accent);
  font-size: 12px;
  padding: 8px;
}
.reason-tag {
  color: var(--critical);
  background: var(--critical-soft);
  font-size: 10px;
  border-radius: 5px;
  padding: 5px 7px;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.reason-tag .dot {
  width: 5px;
  height: 5px;
}
.hospital-link {
  font-weight: 500;
}
.file-path {
  font-size: 11px;
  color: var(--text-secondary);
}
.expand-body {
  padding: 12px 24px 18px;
  background: var(--surface-soft);
}
.guidance-box {
  display: flex;
  gap: 12px;
  padding: 16px;
  background: var(--accent-soft);
  border-radius: 8px;
  color: var(--text-secondary);
}
.guidance-box > .el-icon {
  color: var(--accent);
  font-size: 20px;
}
.guidance-box strong {
  color: var(--accent);
  font-weight: 500;
  font-size: 12px;
}
.guidance-box p {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.8;
}
.expand-body dl {
  display: grid;
  grid-template-columns: 70px 1fr;
  gap: 9px;
  font-size: 11px;
  margin: 18px 0 0;
}
.expand-body dt {
  color: var(--text-muted);
}
.expand-body dd {
  margin: 0;
  overflow-wrap: anywhere;
  color: var(--text-secondary);
}
.path-note {
  margin: 10px 0 0;
  font-size: 11px;
  color: var(--text-muted);
}
.pager-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-top: 22px;
  gap: 16px;
  flex-wrap: wrap;
}
@media (max-width: 760px) {
  .summary-caption {
    display: none;
  }
  .filter-field {
    flex: 1 1 240px;
    min-width: 0;
  }
  .hospital-filter,
  .reason-filter {
    width: 100%;
  }
  .pager-row {
    justify-content: flex-end;
  }
  .pager-row > .caption {
    display: none;
  }
  .expand-body {
    padding: 12px;
  }
}
</style>

<style>
/* Select menus are teleported outside the page; keep enough room for status/counts. */
.failure-filter-menu .el-select-dropdown__item {
  height: 38px;
  line-height: 38px;
  /* 左右等距：医院名距左缘 = 状态/数量距右缘（覆盖默认 0 32px 0 20px） */
  padding: 0 20px;
}
/* 状态列跨行等宽：菜单列表改两列网格（名称 1fr + 状态 max-content），
   各行 li 以 subgrid 共享列宽——状态块（圆点+文字紧排）在各行左对齐成列，
   列宽自适应全部行中最宽描述，整列贴菜单右缘 */
.failure-filter-menu .el-select-dropdown__list {
  display: grid;
  grid-template-columns: minmax(0, 1fr) max-content;
}
.failure-filter-menu .el-select-dropdown__item {
  display: grid;
  grid-column: 1 / -1;
  grid-template-columns: subgrid;
  align-items: center;
  column-gap: 24px;
}
/* 选中项不加粗（数字保持常规字重，选中态以主题色区分）；
   默认对勾绝对定位贴 right:20px，会与右缘状态文字碰撞，一并隐藏 */
.failure-filter-menu .el-select-dropdown__item.is-selected {
  font-weight: 400;
}
.failure-filter-menu .el-select-dropdown__item.is-selected::after {
  content: none;
}
</style>
