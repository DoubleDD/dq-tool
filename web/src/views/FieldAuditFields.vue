<template>
  <div class="page-card fa-page">
    <FieldAuditJobHeader :job-id="jobId" :detail="detail" active-page="fields" @refresh="reloadAll" @jump-table="onJumpTable" />

    <!-- 多维筛选工具栏(页面 2:全量字段明细) -->
    <div class="fa-filter-bar">
      <el-select v-model="filters.systemName" placeholder="系统" clearable filterable style="width: 155px" @change="search">
        <el-option v-for="s in facets.systems" :key="s" :label="s" :value="s" />
      </el-select>
      <el-select v-model="filters.dbIp" placeholder="数据库IP" clearable filterable style="width: 132px" @change="search">
        <el-option v-for="ip in facets.dbIps" :key="ip" :label="ip" :value="ip" />
      </el-select>
      <el-select v-model="filters.dbSchema" placeholder="数据库模式" clearable filterable style="width: 145px" @change="search">
        <el-option v-for="sc in facets.dbSchemas" :key="sc" :label="sc" :value="sc" />
      </el-select>
      <el-select v-model="filters.reviewCategory" placeholder="分类" multiple collapse-tags clearable style="width: 115px" @change="search">
        <el-option v-for="c in facets.reviewCategories" :key="c" :label="c" :value="c" />
      </el-select>
      <el-select v-model="filters.tableName" placeholder="中台表名" clearable filterable style="width: 170px" @change="search">
        <el-option v-for="t in facets.tableNames" :key="t" :label="t" :value="t" />
      </el-select>
      <el-select v-model="filters.complianceStatus" placeholder="是否规范" clearable style="width: 120px" @change="search">
        <el-option label="规范" value="COMPLIANT" />
        <el-option label="不规范" value="NON_COMPLIANT" />
        <el-option label="规范(豁免)" value="EXEMPT" />
      </el-select>
      <el-select v-model="filters.severity" placeholder="严重级别" clearable style="width: 120px" @change="search">
        <el-option label="必须修改" value="ERROR" />
        <el-option label="建议优化" value="WARN" />
        <el-option label="优化提示" value="INFO" />
        <el-option label="正常" value="OK" />
        <el-option label="豁免" value="EXEMPT" />
      </el-select>
      <el-select v-model="filters.ruleCodes" placeholder="命中规则" multiple collapse-tags clearable filterable style="width: 150px" @change="search">
        <el-option v-for="r in facets.ruleCodes" :key="r" :label="r" :value="r" />
      </el-select>
      <el-select v-model="filters.detectSource" placeholder="检测来源" clearable style="width: 118px" @change="search">
        <el-option label="规则引擎" value="RULE" />
        <el-option label="AI语义" value="AI" />
        <el-option label="规则+AI" value="RULE_AI" />
        <el-option label="人工复核" value="MANUAL" />
        <el-option label="无违规" value="NONE" />
      </el-select>
      <el-select v-model="filters.reviewStatus" placeholder="人工复核" clearable style="width: 115px" @change="search">
        <el-option label="待处理" value="PENDING" />
        <el-option label="已采纳" value="ACCEPTED" />
        <el-option label="已修改" value="MODIFIED" />
        <el-option label="已豁免" value="EXEMPTED" />
      </el-select>
      <el-input v-model="filters.keyword" placeholder="搜字段名 / 注释 / 建议 / 原因" clearable style="width: 215px"
        @keyup.enter="search" @clear="search" />
      <el-button type="primary" @click="search">筛选</el-button>
      <el-button @click="resetFilters">重置</el-button>

      <div style="margin-left: auto">
        <el-dropdown split-button type="primary" @click="exportExcel(false)" @command="(cmd) => exportExcel(cmd === 'filtered')">
          导出全量字段 Excel
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="all">导出全量字段整改台账(Excel 2)</el-dropdown-item>
              <el-dropdown-item command="filtered">仅导出当前筛选结果(Excel 2)</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </div>

    <div ref="tableWrapRef" class="fa-table-wrap">
      <!-- max-height 取容器实际高度(ResizeObserver):表头固定 + 列表内部纵/横向滚动,横向滚动条与分页条始终留在视口内 -->
      <el-table :data="items" v-loading="loading" border row-key="id" size="small"
        :max-height="tableMaxHeight" scrollbar-always-on @sort-change="onSortChange" @row-click="openDetail">
      <el-table-column prop="systemName" label="系统" width="145" show-overflow-tooltip />
      <el-table-column prop="dbSchemaRaw" label="模式" width="120" show-overflow-tooltip />
      <el-table-column prop="reviewCategory" label="分类" width="60" align="center" />
      <el-table-column prop="tableEnName" label="中台表名" width="155" sortable="custom" show-overflow-tooltip />
      <el-table-column prop="columnName" label="字段名" width="155" sortable="custom" show-overflow-tooltip>
        <template #default="{ row }">
          <span class="fa-field-name">{{ row.columnName }}</span>
          <el-tag v-if="row.isPrimaryKey" size="small" type="warning" effect="plain" style="margin-left: 4px">PK</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="rawDataType" label="数据类型" width="125" show-overflow-tooltip />
      <el-table-column prop="columnComment" label="字段注释" width="150" show-overflow-tooltip />
      <el-table-column prop="complianceStatus" label="是否规范" width="96" align="center" sortable="custom">
        <template #default="{ row }">
          <el-tag size="small" :type="complianceType(row.complianceStatus)">{{ complianceText(row.complianceStatus) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="severity" label="严重级别" width="96" align="center" sortable="custom">
        <template #default="{ row }">
          <el-tag size="small" :type="severityType(row.severity)" effect="plain">{{ severityText(row.severity) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="命中规则" width="175" show-overflow-tooltip>
        <template #default="{ row }">
          <template v-if="row.hitRules?.length">
            <el-tag v-for="h in row.hitRules.slice(0, 3)" :key="h.id" size="small"
              :type="severityType(h.effectiveSeverity)" effect="plain" style="margin-right: 4px">
              {{ h.id }}
            </el-tag>
            <span v-if="row.hitRules.length > 3" style="font-size: 11px">+{{ row.hitRules.length - 3 }}</span>
          </template>
          <span v-else style="color: var(--el-text-color-secondary)">-</span>
        </template>
      </el-table-column>
      <el-table-column prop="suggestedName" label="建议新字段名" width="155" show-overflow-tooltip>
        <template #default="{ row }">
          <span v-if="row.suggestedName" style="font-family: monospace; color: var(--el-color-primary)">{{ row.suggestedName }}</span>
          <span v-else style="color: var(--el-text-color-secondary)">-</span>
        </template>
      </el-table-column>
      <el-table-column prop="suggestedComment" label="建议注释" width="190" show-overflow-tooltip>
        <template #default="{ row }">
          <span v-if="row.suggestedComment">{{ row.suggestedComment }}</span>
          <span v-else style="color: var(--el-text-color-secondary)">-</span>
        </template>
      </el-table-column>
      <el-table-column prop="changeAdvice" label="怎么改" min-width="200" show-overflow-tooltip />
      <el-table-column prop="reason" label="为什么这么改" min-width="240" show-overflow-tooltip />
      <el-table-column label="操作" width="76" fixed="right" @click.stop>
        <template #default="{ row }">
          <el-button v-if="needsFieldReview(row)" link type="primary" @click.stop="openDetail(row)">复核</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty description="当前筛选条件下没有字段记录" :image-size="60" />
      </template>
      </el-table>
    </div>

    <div class="pager-row">
      <el-pagination v-model:current-page="page" v-model:page-size="size" :total="total"
        :page-sizes="[20, 50, 100, 200]" layout="total, sizes, prev, pager, next, jumper"
        @current-change="loadList" @size-change="search" />
    </div>

    <!-- 字段详情与人工复核抽屉 -->
    <el-drawer v-model="drawerVisible" title="字段诊断详情与人工复核" size="540px">
      <template v-if="activeField">
        <el-descriptions :column="2" border size="small" style="margin-bottom: 14px">
          <el-descriptions-item label="系统" :span="2">{{ activeField.systemName }}</el-descriptions-item>
          <el-descriptions-item label="库/模式">{{ activeField.dbIp }} / {{ activeField.dbSchemaRaw }}</el-descriptions-item>
          <el-descriptions-item label="中台表名">{{ activeField.tableEnName }}</el-descriptions-item>
          <el-descriptions-item label="字段名"><b>{{ activeField.columnName }}</b></el-descriptions-item>
          <el-descriptions-item label="数据类型">{{ activeField.rawDataType }} ({{ activeField.logicalType }})</el-descriptions-item>
          <el-descriptions-item label="字段注释" :span="2">{{ activeField.columnComment || '(无)' }}</el-descriptions-item>
          <el-descriptions-item v-if="activeField.suggestedComment" label="建议注释" :span="2">
            <span style="color: var(--el-color-primary)">{{ activeField.suggestedComment }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="是否规范">
            <el-tag size="small" :type="complianceType(activeField.complianceStatus)">{{ complianceText(activeField.complianceStatus) }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="严重级别">
            <el-tag size="small" :type="severityType(activeField.severity)">{{ severityText(activeField.severity) }}</el-tag>
          </el-descriptions-item>
        </el-descriptions>

        <div v-if="activeField.hitRules?.length" style="margin-bottom: 14px">
          <div style="font-size: 13px; font-weight: 500; margin-bottom: 6px">命中规则明细</div>
          <div v-for="h in activeField.hitRules" :key="h.id" class="fa-rule-item">
            <el-tag size="small" :type="severityType(h.effectiveSeverity)">{{ h.id }} {{ h.name }}</el-tag>
            <span style="font-size: 11px; color: var(--el-text-color-secondary)">来源: {{ h.source }} · 维度: {{ h.dimension }}</span>
          </div>
        </div>

        <div style="margin-bottom: 14px">
          <div style="font-size: 13px; font-weight: 500; margin-bottom: 4px">为什么这么改</div>
          <div class="fa-reason-box">{{ activeField.reason || '-' }}</div>
        </div>

        <el-divider>人工复核</el-divider>
        <el-form label-width="100px" size="small">
          <el-form-item label="复核结论">
            <el-radio-group v-model="reviewForm.reviewStatus">
              <el-radio value="ACCEPTED">采纳建议</el-radio>
              <el-radio value="MODIFIED">手工修改</el-radio>
              <el-radio value="EXEMPTED">标记豁免</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item v-if="reviewForm.reviewStatus !== 'EXEMPTED'" label="建议新字段名">
            <el-input v-model="reviewForm.suggestedName" placeholder="如 customer_sign_date" />
          </el-form-item>
          <el-form-item v-if="reviewForm.reviewStatus !== 'EXEMPTED'" label="建议注释">
            <el-input v-model="reviewForm.suggestedComment" type="textarea" :rows="2"
              placeholder="字段注释候选，可自行修改或清空" />
          </el-form-item>
          <el-form-item v-if="reviewForm.reviewStatus !== 'EXEMPTED'" label="怎么改">
            <el-input v-model="reviewForm.changeAdvice" type="textarea" :rows="3" />
          </el-form-item>
          <el-form-item v-if="reviewForm.reviewStatus === 'EXEMPTED'" label="沉淀白名单">
            <div>
              <el-checkbox v-model="reviewForm.addToWhitelist">同时加入到当前规则方案的白名单</el-checkbox>
              <div v-if="reviewForm.addToWhitelist" style="margin-top: 4px">
                <el-radio-group v-model="reviewForm.whitelistGlobal">
                  <el-radio :value="false">仅本表 ({{ activeField.tableEnName }}.{{ activeField.columnName }})</el-radio>
                  <el-radio :value="true">全局字段 ({{ activeField.columnName }})</el-radio>
                </el-radio-group>
              </div>
            </div>
          </el-form-item>
          <el-form-item label="复核备注">
            <el-input v-model="reviewForm.remark" type="textarea" :rows="2" />
          </el-form-item>
          <el-form-item>
            <el-button type="primary" :loading="savingReview" @click="submitFieldReview">保存复核结果</el-button>
          </el-form-item>
        </el-form>
      </template>
    </el-drawer>
  </div>
</template>

<script setup>
import { computed, nextTick, onActivated, onDeactivated, onMounted, onUnmounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from '../utils/notify'
import { downloadFile } from '../utils/download'
import { getFieldAuditJob, queryFieldAuditFields, reviewFieldAuditField } from '../api'
import FieldAuditJobHeader from '../components/FieldAuditJobHeader.vue'

const route = useRoute()
const jobId = computed(() => Number(route.params.id))

const detail = ref(null)
const items = ref([])
const total = ref(0)
const page = ref(1)
const size = ref(50)
const loading = ref(false)
const facets = ref({ systems: [], dbIps: [], dbSchemas: [], reviewCategories: [], tableNames: [], ruleCodes: [] })

// 表格最大高度直接取外层容器实际高度(ResizeObserver):统计卡片/进度条显隐、筛选栏换行、窗口缩放都会自动重算
const tableWrapRef = ref(null)
const tableMaxHeight = ref(480)
let tableWrapRO = null
function updateTableMaxHeight() {
  const h = tableWrapRef.value?.clientHeight
  if (h) tableMaxHeight.value = Math.floor(h)
}

const filters = reactive({
  systemName: '',
  dbIp: '',
  dbSchema: '',
  reviewCategory: [],
  tableName: String(route.query.tableName || ''),
  complianceStatus: '',
  severity: '',
  ruleCodes: [],
  detectSource: '',
  reviewStatus: '',
  keyword: '',
  sortBy: '',
  sortDir: ''
})

const drawerVisible = ref(false)
const activeField = ref(null)
const savingReview = ref(false)
const reviewForm = reactive({
  reviewStatus: 'ACCEPTED',
  suggestedName: '',
  suggestedComment: '',
  changeAdvice: '',
  remark: '',
  addToWhitelist: false,
  whitelistGlobal: false
})

let pollTimer = null

function complianceText(s) {
  return { COMPLIANT: '规范', NON_COMPLIANT: '不规范', EXEMPT: '规范(豁免)' }[s] || s
}
function complianceType(s) {
  return { COMPLIANT: 'success', NON_COMPLIANT: 'danger', EXEMPT: 'info' }[s] || 'info'
}
function severityText(s) {
  return { ERROR: '必须修改', WARN: '建议优化', INFO: '优化提示', OK: '正常', EXEMPT: '豁免' }[s] || s
}
function severityType(s) {
  return { ERROR: 'danger', WARN: 'warning', INFO: 'info', OK: 'success', EXEMPT: 'info' }[s] || 'info'
}

/** 规范且正常(无任何待处理提示)的行不需要人工复核,不显示复核入口 */
function needsFieldReview(row) {
  return !(row.complianceStatus === 'COMPLIANT' && row.severity === 'OK')
}

function buildFilterParams(includePage = true) {
  const p = {}
  if (filters.systemName) p.systemName = filters.systemName
  if (filters.dbIp) p.dbIp = filters.dbIp
  if (filters.dbSchema) p.dbSchema = filters.dbSchema
  if (filters.reviewCategory?.length) p.reviewCategory = filters.reviewCategory.join(',')
  if (filters.tableName) p.tableName = filters.tableName
  if (filters.complianceStatus) p.complianceStatus = filters.complianceStatus
  if (filters.severity) p.severity = filters.severity
  if (filters.ruleCodes?.length) p.ruleCodes = filters.ruleCodes.join(',')
  if (filters.detectSource) p.detectSource = filters.detectSource
  if (filters.reviewStatus) p.reviewStatus = filters.reviewStatus
  if (filters.keyword?.trim()) p.keyword = filters.keyword.trim()
  if (filters.sortBy) { p.sortBy = filters.sortBy; p.sortDir = filters.sortDir }
  if (includePage) { p.page = page.value; p.size = size.value }
  return p
}

async function loadDetail(silent = false) {
  detail.value = await getFieldAuditJob(jobId.value, silent)
  const st = detail.value?.job?.status
  if ((st === 'RUNNING' || st === 'PAUSED') && !pollTimer) {
    pollTimer = setInterval(async () => {
      await loadDetail(true)
      await loadList(true)
    }, 2000)
  } else if (st !== 'RUNNING' && st !== 'PAUSED' && pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

async function loadList(silent = false) {
  if (!silent) loading.value = true
  try {
    const res = await queryFieldAuditFields(jobId.value, buildFilterParams(true))
    items.value = res.items || []
    total.value = res.total || 0
    if (res.facets) facets.value = res.facets
  } finally {
    loading.value = false
  }
}

async function reloadAll() {
  await Promise.all([loadDetail(), loadList()])
}

function search() {
  page.value = 1
  loadList()
}

function onJumpTable(tableName) {
  filters.tableName = tableName
  search()
}

function resetFilters() {
  filters.systemName = ''
  filters.dbIp = ''
  filters.dbSchema = ''
  filters.reviewCategory = []
  filters.tableName = ''
  filters.complianceStatus = ''
  filters.severity = ''
  filters.ruleCodes = []
  filters.detectSource = ''
  filters.reviewStatus = ''
  filters.keyword = ''
  filters.sortBy = ''
  filters.sortDir = ''
  search()
}

function onSortChange({ prop, order }) {
  filters.sortBy = order ? prop : ''
  filters.sortDir = order === 'descending' ? 'desc' : 'asc'
  loadList()
}

function openDetail(row) {
  activeField.value = row
  reviewForm.reviewStatus = row.reviewStatus && row.reviewStatus !== 'PENDING' ? row.reviewStatus : 'ACCEPTED'
  reviewForm.suggestedName = row.suggestedName || ''
  reviewForm.suggestedComment = row.suggestedComment || ''
  reviewForm.changeAdvice = row.changeAdvice || ''
  reviewForm.remark = row.reviewRemark || ''
  reviewForm.addToWhitelist = false
  reviewForm.whitelistGlobal = false
  drawerVisible.value = true
}

async function submitFieldReview() {
  savingReview.value = true
  try {
    await reviewFieldAuditField(jobId.value, activeField.value.id, { ...reviewForm })
    ElMessage.success('字段复核结果已保存')
    drawerVisible.value = false
    await reloadAll()
  } finally {
    savingReview.value = false
  }
}

function exportExcel(filteredOnly) {
  const qs = filteredOnly ? new URLSearchParams(buildFilterParams(false)).toString() : ''
  const path = `/api/field-audits/${jobId.value}/export-naming-ledger${qs ? '?' + qs : ''}`
  downloadFile(path)
}

onMounted(() => {
  reloadAll()
  updateTableMaxHeight()
  tableWrapRO = new ResizeObserver(updateTableMaxHeight)
  if (tableWrapRef.value) tableWrapRO.observe(tableWrapRef.value)
})
onActivated(() => {
  reloadAll()
  nextTick(updateTableMaxHeight)
})
onDeactivated(() => { if (pollTimer) { clearInterval(pollTimer); pollTimer = null } })
onUnmounted(() => {
  if (pollTimer) { clearInterval(pollTimer); pollTimer = null }
  tableWrapRO?.disconnect()
  tableWrapRO = null
})
</script>

<style scoped>
/* 卡片高度锁成 el-main 可视高度(减上下 20px 外边距),列表吃掉剩余高度并在内部滚动;min-height 兜底过矮窗口 */
.fa-page {
  display: flex;
  flex-direction: column;
  box-sizing: border-box;
  height: calc(100% - 40px);
  min-height: 480px;
}
.fa-field-name {
  font-family: monospace;
  font-weight: 700;
  color: var(--el-text-color-primary);
}
.fa-filter-bar {
  flex-shrink: 0;
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  margin-bottom: 12px;
}
.fa-table-wrap {
  flex: 1;
  min-height: 0;
  overflow: hidden;
}
.pager-row {
  flex-shrink: 0;
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}
.fa-rule-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 8px;
  border-radius: 4px;
  background: var(--el-fill-color-lighter);
  margin-bottom: 6px;
}
.fa-reason-box {
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  font-size: 13px;
  line-height: 1.6;
  white-space: pre-wrap;
}
</style>
