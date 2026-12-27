<template>
  <div class="page-card fa-page">
    <FieldAuditJobHeader :job-id="jobId" :detail="detail" active-page="category-issues" @refresh="reloadAll" />

    <!-- 多维筛选工具栏(页面 1:分类不准表清单) -->
    <div class="fa-filter-bar">
      <el-select v-model="filters.systemName" placeholder="系统" clearable filterable style="width: 170px" @change="search">
        <el-option v-for="s in facets.systems" :key="s" :label="s" :value="s" />
      </el-select>
      <el-select v-model="filters.dbIp" placeholder="数据库IP" clearable filterable style="width: 140px" @change="search">
        <el-option v-for="ip in facets.dbIps" :key="ip" :label="ip" :value="ip" />
      </el-select>
      <el-select v-model="filters.dbSchema" placeholder="数据库模式" clearable filterable style="width: 150px" @change="search">
        <el-option v-for="sc in facets.dbSchemas" :key="sc" :label="sc" :value="sc" />
      </el-select>
      <el-select v-model="filters.reviewCategory" placeholder="原复核后分类" multiple collapse-tags clearable style="width: 150px" @change="search">
        <el-option v-for="c in facets.reviewCategories" :key="c" :label="c" :value="c" />
      </el-select>
      <el-select v-model="filters.suggestedCategory" placeholder="建议分类" multiple collapse-tags clearable style="width: 145px" @change="search">
        <el-option v-for="c in facets.suggestedCategories" :key="c" :label="c" :value="c" />
      </el-select>
      <el-select v-model="filters.catReviewStatus" placeholder="人工复核" clearable style="width: 130px" @change="search">
        <el-option label="待处理" value="PENDING" />
        <el-option label="同意调整" value="ACCEPTED" />
        <el-option label="维持原分类" value="KEPT_ORIGINAL" />
      </el-select>
      <el-input v-model="filters.keyword" placeholder="搜表名 / 中文名 / 判定理由" clearable style="width: 220px"
        @keyup.enter="search" @clear="search" />
      <el-button type="primary" @click="search">筛选</el-button>
      <el-button @click="resetFilters">重置</el-button>

      <div style="margin-left: auto">
        <el-dropdown split-button type="danger" @click="exportExcel(false)" @command="(cmd) => exportExcel(cmd === 'filtered')">
          导出分类不准表 Excel
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="all">导出全部不准表(Excel 1)</el-dropdown-item>
              <el-dropdown-item command="filtered">仅导出当前筛选结果(Excel 1)</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </div>

    <div ref="tableWrapRef" class="fa-table-wrap">
      <!-- max-height 取容器实际高度(ResizeObserver):表头固定 + 列表内部纵/横向滚动,横向滚动条与分页条始终留在视口内 -->
      <el-table :data="items" v-loading="loading" border row-key="id"
        :max-height="tableMaxHeight" scrollbar-always-on @sort-change="onSortChange">
      <el-table-column prop="sourceRowNo" label="序号" width="66" />
      <el-table-column prop="systemName" label="系统" width="160" sortable="custom" show-overflow-tooltip />
      <el-table-column prop="dbIp" label="数据库IP" width="128" />
      <el-table-column prop="dbSchemaRaw" label="数据库模式" width="135" show-overflow-tooltip />
      <el-table-column prop="tableEnName" label="中台表名" min-width="165" sortable="custom" show-overflow-tooltip />
      <el-table-column label="表中文名" min-width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ row.tableCnName || row.dbTableComment || '-' }}</template>
      </el-table-column>
      <el-table-column prop="reviewCategory" label="原分类" width="76" align="center" sortable="custom">
        <template #default="{ row }">
          <el-tag size="small" type="info">{{ row.reviewCategory }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="复核结果" width="84" align="center">
        <template #default>
          <el-tag size="small" type="danger">不准</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="suggestedCategory" label="建议分类" width="90" align="center" sortable="custom">
        <template #default="{ row }">
          <el-tag size="small" type="warning">{{ row.suggestedCategory }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="categoryReason" label="判定理由" min-width="260" show-overflow-tooltip />
      <el-table-column prop="columnsSummary" label="表字段摘要" min-width="200" show-overflow-tooltip />
      <el-table-column label="人工复核" width="96" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="row.catReviewStatus === 'ACCEPTED' ? 'success' : 'info'">
            {{ catReviewText(row.catReviewStatus) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="100" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openReview(row)">人工复核</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty description="当前筛选条件下没有分类不准的表" :image-size="60" />
      </template>
      </el-table>
    </div>

    <div class="pager-row">
      <el-pagination v-model:current-page="page" v-model:page-size="size" :total="total"
        :page-sizes="[20, 50, 100, 200]" layout="total, sizes, prev, pager, next, jumper"
        @current-change="loadList" @size-change="search" />
    </div>

    <!-- 人工复核/改判弹窗 -->
    <el-dialog v-model="reviewVisible" title="分类复核与人工改判" width="560px" destroy-on-close>
      <el-form v-if="editingRow" label-width="100px">
        <el-form-item label="目标表">
          <span><b>{{ editingRow.tableEnName }}</b> ({{ editingRow.tableCnName || editingRow.dbTableComment || '无中文名' }})</span>
        </el-form-item>
        <el-form-item label="原复核后分类">
          <el-tag type="info">{{ editingRow.reviewCategory }}</el-tag>
          <span style="margin: 0 8px">→ AI 建议：</span>
          <el-tag type="warning">{{ editingRow.suggestedCategory }}</el-tag>
        </el-form-item>
        <el-form-item label="AI 判定理由">
          <div style="font-size: 12px; color: var(--el-text-color-regular); line-height: 1.5">{{ editingRow.categoryReason }}</div>
        </el-form-item>
        <el-form-item label="表字段摘要">
          <div style="font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.5">{{ editingRow.columnsSummary || '-' }}</div>
        </el-form-item>
        <el-form-item label="人工结论">
          <el-radio-group v-model="reviewForm.reviewStatus">
            <el-radio value="ACCEPTED">同意调整分类</el-radio>
            <el-radio value="KEPT_ORIGINAL">维持原分类(改判为「准」)</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="reviewForm.reviewStatus === 'ACCEPTED'" label="最终建议分类">
          <el-select v-model="reviewForm.suggestedCategory" style="width: 180px">
            <el-option v-for="c in detail?.job?.categories || []" :key="c.value" :label="c.value" :value="c.value" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="reviewForm.reviewStatus === 'KEPT_ORIGINAL'" label="补跑命名检查">
          <el-checkbox v-model="reviewForm.rerunNaming">改判为「准」后立即补跑该表的字段命名规范检查</el-checkbox>
        </el-form-item>
        <el-form-item label="复核备注">
          <el-input v-model="reviewForm.remark" type="textarea" :rows="2" placeholder="可选填写复核说明" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="reviewVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingReview" @click="submitReview">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, nextTick, onActivated, onDeactivated, onMounted, onUnmounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from '../utils/notify'
import { downloadFile } from '../utils/download'
import { getFieldAuditJob, queryFieldAuditCategoryIssues, reviewFieldAuditCategory } from '../api'
import FieldAuditJobHeader from '../components/FieldAuditJobHeader.vue'

const route = useRoute()
const jobId = computed(() => Number(route.params.id))

const detail = ref(null)
const items = ref([])
const total = ref(0)
const page = ref(1)
const size = ref(50)
const loading = ref(false)
const facets = ref({ systems: [], dbIps: [], dbSchemas: [], reviewCategories: [], suggestedCategories: [] })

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
  suggestedCategory: [],
  catReviewStatus: '',
  keyword: '',
  sortBy: '',
  sortDir: ''
})

const reviewVisible = ref(false)
const editingRow = ref(null)
const savingReview = ref(false)
const reviewForm = reactive({ reviewStatus: 'ACCEPTED', suggestedCategory: '', remark: '', rerunNaming: true })

let pollTimer = null

function catReviewText(s) {
  return { PENDING: '待处理', ACCEPTED: '同意调整', KEPT_ORIGINAL: '维持原分类' }[s] || s
}

function buildFilterParams(includePage = true) {
  const p = {}
  if (filters.systemName) p.systemName = filters.systemName
  if (filters.dbIp) p.dbIp = filters.dbIp
  if (filters.dbSchema) p.dbSchema = filters.dbSchema
  if (filters.reviewCategory?.length) p.reviewCategory = filters.reviewCategory.join(',')
  if (filters.suggestedCategory?.length) p.suggestedCategory = filters.suggestedCategory.join(',')
  if (filters.catReviewStatus) p.catReviewStatus = filters.catReviewStatus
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
    const res = await queryFieldAuditCategoryIssues(jobId.value, buildFilterParams(true))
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

function resetFilters() {
  filters.systemName = ''
  filters.dbIp = ''
  filters.dbSchema = ''
  filters.reviewCategory = []
  filters.suggestedCategory = []
  filters.catReviewStatus = ''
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

function openReview(row) {
  editingRow.value = row
  reviewForm.reviewStatus = row.catReviewStatus === 'KEPT_ORIGINAL' ? 'KEPT_ORIGINAL' : 'ACCEPTED'
  reviewForm.suggestedCategory = row.suggestedCategory || ''
  reviewForm.remark = row.catReviewRemark || ''
  reviewForm.rerunNaming = true
  reviewVisible.value = true
}

async function submitReview() {
  savingReview.value = true
  try {
    await reviewFieldAuditCategory(jobId.value, editingRow.value.id, { ...reviewForm })
    ElMessage.success('复核结果已保存')
    reviewVisible.value = false
    await reloadAll()
  } finally {
    savingReview.value = false
  }
}

function exportExcel(filteredOnly) {
  const qs = filteredOnly ? new URLSearchParams(buildFilterParams(false)).toString() : ''
  const path = `/api/field-audits/${jobId.value}/export-category-issues${qs ? '?' + qs : ''}`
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
</style>
