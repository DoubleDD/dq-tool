<template>
  <div class="page-card">
    <div class="toolbar">
      <Breadcrumb :items="breadcrumbItems" />
      <div class="toolbar-actions">
        <el-button :icon="Refresh" :loading="refreshing" @click="refreshTables">刷新</el-button>
        <el-dropdown trigger="click" @command="onExportCommand">
          <el-button>导出<el-icon class="el-icon--right"><ArrowDown /></el-icon></el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="current" :disabled="!tableTotal">导出当前列表</el-dropdown-item>
              <el-dropdown-item command="latest" :disabled="!hasLatestScans">导出扫描结果</el-dropdown-item>
              <el-dropdown-item command="report" :disabled="exporting">导出扫描报告</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <!-- 最新扫描结果导出弹窗宿主:无触发按钮,由下拉菜单项经 ref 唤起 -->
        <ExportButton ref="latestExportRef" hide-trigger :latest-url="latestExportUrl" />
        <el-button @click="$router.push(`/datasources/${dsId}/schemas/${encodeURIComponent(schema)}/scans${dbQuery()}`)">扫描记录</el-button>
        <template v-if="!filterTagId">
          <el-button :disabled="!selectedTables.length" :loading="collectBatchLoading" @click="collectBatch">
            人工采集{{ selectedTables.length ? `(${selectedTables.length})` : '' }}
          </el-button>
          <el-button :disabled="!selectedTables.length" :loading="batchDocLoading" @click="generateDocsBatch">
            生成描述{{ selectedTables.length ? `(${selectedTables.length})` : '' }}
          </el-button>
          <el-button :disabled="!selectedTables.length" @click="batchTagDialogVisible = true">
            批量打标{{ selectedTables.length ? `(${selectedTables.length})` : '' }}
          </el-button>
          <el-button type="primary" @click="openScanDialog">开始扫描</el-button>
        </template>
      </div>
    </div>

    <!-- 按标记筛选的只读模式提示 -->
    <el-alert v-if="filterTagId" type="warning" :closable="false" style="margin-bottom: 12px">
      <span style="margin-right: 16px">按标记「{{ filterTagName }}」筛选中 · 只读</span>
      <el-button link type="primary" @click="clearTagFilter">清除筛选</el-button>
    </el-alert>

    <!-- 数据源不可达降级提示:本次表清单来自本地 H2 缓存 -->
    <el-alert v-if="cacheFallback" type="warning" :closable="false" show-icon style="margin-bottom: 12px">
      <span>数据源当前不可达,正在展示<b>本地缓存</b>的表结构;恢复网络后点「刷新」可重新同步。</span>
    </el-alert>

    <div style="display: flex; gap: 16px; align-items: center; margin-bottom: 12px">
      <el-input v-model="keyword" placeholder="按表名或注释搜索" clearable style="width: 280px" />
      <el-select
        v-if="!filterTagId"
        v-model="selectedTagIds"
        multiple
        collapse-tags
        collapse-tags-tooltip
        clearable
        placeholder="按标记筛选"
        style="width: 240px"
      >
        <el-option v-for="tag in availableTags" :key="tag.id" :label="tag.name" :value="String(tag.id)">
          <span style="display: inline-block; width: 8px; height: 8px; border-radius: 50%; margin-right: 6px; vertical-align: middle" :style="{ background: tag.color }" />
          {{ tag.name }}
        </el-option>
      </el-select>
      <el-select v-model="dataFilter" clearable placeholder="全部表" style="width: 130px">
        <el-option label="有数据表" value="hasData" />
        <el-option label="无数据表" value="noData" />
      </el-select>
      <!-- 列设置:勾选自定义显示列,隐藏列存 localStorage,新增列默认显示 -->
      <el-popover placement="bottom-end" :width="150" trigger="click">
        <template #reference>
          <el-button :icon="Setting" style="margin-left: auto">列设置</el-button>
        </template>
        <!-- 全选:部分勾选时显示半选状态 -->
        <el-checkbox
          class="col-setting-all"
          :model-value="visibleCols.length === COLUMN_DEFS.length"
          :indeterminate="visibleCols.length > 0 && visibleCols.length < COLUMN_DEFS.length"
          @change="toggleAllCols"
        >全选</el-checkbox>
        <el-checkbox-group v-model="visibleCols" class="col-setting">
          <el-checkbox v-for="c in COLUMN_DEFS" :key="c.key" :value="c.key">{{ c.label }}</el-checkbox>
        </el-checkbox-group>
      </el-popover>
    </div>

    <el-alert v-if="tableSummary.tableCount" type="success" :closable="false" style="margin-bottom: 12px">
      <span style="margin-right: 24px">总行数: 约 {{ formatNumber(tableSummary.totalEstRows) }}</span>
      <span style="margin-right: 24px">总大小: {{ formatBytes(tableSummary.totalSizeBytes) }}</span>
      <span style="margin-right: 24px">表数量: {{ tableSummary.tableCount }}</span>
      <span style="margin-right: 24px">字段数量: {{ columnCount === null ? '-' : formatNumber(columnCount) }}</span>
      <span>
        空表数量:
        <el-link type="primary" :disabled="!tableSummary.emptyCount" @click="dataFilter = 'noData'">{{ tableSummary.emptyCount }}</el-link>
      </span>
    </el-alert>

    <!-- max-height 由视口计算:表头固定 + 纵向滚动;列宽超出容器自动出横向滚动 -->
    <div ref="tableWrapRef">
      <el-table :data="tables" v-loading="loading" border row-key="name" :max-height="tableMaxHeight" @selection-change="onSelectionChange" @sort-change="onSortChange">
      <el-table-column v-if="!filterTagId" type="selection" width="45" reserve-selection fixed="left" />
      <el-table-column type="index" label="序号" width="60" fixed="left" :index="tableIndex" />
      <el-table-column prop="name" label="表名" min-width="180" sortable="custom" show-overflow-tooltip fixed="left">
        <template #default="{ row }">
          <el-link type="primary" @click="goTableDetail(row)">{{ row.name }}</el-link>
        </template>
      </el-table-column>
      <el-table-column v-if="colVisible('comment')" key="comment" prop="comment" label="注释" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">
          <span v-if="row.comment">{{ row.comment }}</span>
          <span v-else style="color: var(--el-text-color-placeholder)">-</span>
        </template>
      </el-table-column>
      <el-table-column v-if="colVisible('tags')" key="tags" label="标记" min-width="160">
        <template #default="{ row }">
          <!-- 批量 AI 打标进行中的表:标记格前置旋转图标(任务中心同款的 is-spinning 惯例),已有标签照常展示 -->
          <el-tooltip v-if="aiTaggingTables.has(row.name)" content="AI 打标中" placement="top" :show-after="200">
            <el-icon class="ai-tag-spin tag-loading-icon"><Loading /></el-icon>
          </el-tooltip>
          <template v-if="(tableTags[row.name] || []).length">
            <el-tag
              v-for="tag in tableTags[row.name]"
              :key="tag.id"
              size="small"
              class="table-tag"
              :type="tag.kind !== 'USER' ? 'info' : undefined"
              :effect="tag.kind !== 'USER' ? 'plain' : 'dark'"
              :color="tag.kind !== 'USER' ? undefined : tag.color"
              :style="tag.kind !== 'USER' ? {} : { borderColor: tag.color }"
            >{{ tag.name }}</el-tag>
          </template>
          <span v-else style="color: var(--el-text-color-placeholder)">-</span>
        </template>
      </el-table-column>
      <el-table-column v-if="colVisible('system')" key="system" label="所属系统" min-width="120" show-overflow-tooltip>
        <template #default="{ row }">
          <span v-if="tableSystems[row.name]">{{ tableSystems[row.name] }}</span>
          <span v-else style="color: var(--el-text-color-placeholder)">-</span>
        </template>
      </el-table-column>
      <el-table-column v-if="colVisible('doc')" key="doc" label="描述" min-width="220">
        <template #header>
          <el-tooltip placement="top" :show-after="200">
            <template #content>
              <div>由大模型根据表结构(表名/字段/注释)生成的描述,比表注释更能体现表的用途</div>
              <div>生成只发送表结构元数据,不发送业务数据</div>
            </template>
            <span>描述 <el-icon style="vertical-align: -2px"><QuestionFilled /></el-icon></span>
          </el-tooltip>
        </template>
        <template #default="{ row }">
          <div class="doc-cell">
            <!-- 已有描述:刷新按钮重新生成;无描述:显示生成入口;标记筛选只读模式下隐藏生成/编辑入口 -->
            <template v-if="!filterTagId">
              <el-tooltip v-if="docs[row.name]" content="重新生成描述(基于最新表结构,覆盖现有描述)" placement="top" :show-after="200">
                <el-button link type="primary" :loading="docLoading[row.name]" @click="generateDoc(row)">
                  <el-icon v-if="!docLoading[row.name]"><Refresh /></el-icon>
                </el-button>
              </el-tooltip>
              <el-button v-else link type="primary" :loading="docLoading[row.name]" @click="generateDoc(row)">生成描述</el-button>
            </template>
            <el-tooltip v-if="docs[row.name]" :content="docs[row.name]" placement="top" :show-after="200">
              <span class="doc-text" :style="filterTagId ? 'cursor: default' : ''" @click="openDocEdit(row)">{{ docs[row.name] }}</span>
            </el-tooltip>
          </div>
        </template>
      </el-table-column>
      <el-table-column v-if="colVisible('storage')" key="storage" prop="storageInfo" label="引擎/表空间" width="130">
        <template #default="{ row }">
          <span v-if="row.storageInfo">{{ row.storageInfo }}</span>
          <span v-else style="color: var(--el-text-color-placeholder)">-</span>
        </template>
      </el-table-column>
      <el-table-column v-if="colVisible('rows')" key="rows" label="行数" width="140" sortable="custom">
        <template #header>
          <el-tooltip placement="top" :show-after="200">
            <template #content>
              <div>已全量扫描的表显示 COUNT(*) 精确值;未扫描或采样扫描的表显示元数据估算值(带"约"前缀)</div>
              <div>超过采样阈值(默认 100 万行或 10GB,可在数据源配置)的表,扫描时默认只采样统计</div>
            </template>
            <span>行数 <el-icon style="vertical-align: -2px"><QuestionFilled /></el-icon></span>
          </el-tooltip>
        </template>
        <template #default="{ row }">
          <template v-if="effectiveRows(row).value !== null && effectiveRows(row).value !== undefined">
            <span v-if="effectiveRows(row).exact">{{ formatNumber(effectiveRows(row).value) }}</span>
            <span v-else>约 {{ formatNumber(effectiveRows(row).value) }}</span>
          </template>
          <span v-else>-</span>
        </template>
      </el-table-column>
      <el-table-column v-if="colVisible('size')" key="size" label="总大小" width="140" sortable="custom">
        <template #header>
          <el-tooltip placement="top" :show-after="200">
            <template #content>
              <div>数据 + 索引占用;已扫描的表取最近一次扫描时记录的值,未扫描的表取当前元数据值</div>
            </template>
            <span>总大小 <el-icon style="vertical-align: -2px"><QuestionFilled /></el-icon></span>
          </el-tooltip>
        </template>
        <template #default="{ row }">{{ formatBytes(effectiveSize(row)) }}</template>
      </el-table-column>
      <el-table-column v-if="colVisible('scanTime')" key="scanTime" label="最近扫描时间" width="170" sortable="custom">
        <template #default="{ row }">
          <span v-if="latestScans[row.name]">{{ formatDateTime(latestScans[row.name].finishedAt) }}</span>
          <span v-else style="color: var(--el-text-color-placeholder)">-</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="320" fixed="right">
        <template #default="{ row }">
          <!-- 正在扫描:显示分段进度,点击跳到任务详情;排队中的表显示 0% -->
          <el-progress
            v-if="runningScans[row.name]"
            :percentage="scanPercent(runningScans[row.name])"
            :stroke-width="10"
            style="cursor: pointer"
            @click="goRunningJob(row)"
          />
          <template v-else-if="!filterTagId">
            <el-button link type="primary" @click="openTagDialog(row)">打标</el-button>
            <el-button link type="primary" :loading="collectLoading[row.name]" @click="toggleCollect(row)">
              {{ collectMap[row.name] ? '取消采集' : '采集' }}
            </el-button>
            <el-button link type="primary" @click="scanSingle(row)">扫描</el-button>
            <el-button link type="primary" @click="openInferDialog(row)">推导关联</el-button>
          </template>
          <span v-else style="color: var(--el-text-color-placeholder)">-</span>
        </template>
      </el-table-column>
    </el-table>
    <div class="table-pagination">
      <el-pagination
        v-model:current-page="tablePage"
        v-model:page-size="tablePageSize"
        :total="tableTotal"
        :page-sizes="[50, 100, 200, 500]"
        layout="total, sizes, prev, pager, next, jumper"
        background
        @current-change="onPageChange"
        @size-change="onPageSizeChange"
      />
    </div>
    </div>

    <!-- 开始扫描:共享扫描对话框(字段/提交逻辑全量内聚在组件内) -->
    <ScanDialog
      v-model="scanDialogVisible"
      :datasource-id="dsId"
      :schema="schema"
      :database="db"
      :fixed-table="singleTable"
      :selected-tables="selectedTables"
      :scope-tables="scopeTables"
    />

    <!-- 手动编辑表描述 -->
    <el-dialog v-model="docEditVisible" :title="`编辑描述 - ${docEditTable}`" width="560px" append-to-body :close-on-press-escape="false">
      <el-input v-model="docEditText" type="textarea" :rows="5" maxlength="2000" show-word-limit
                placeholder="输入该表的用途描述" />
      <template #footer>
        <el-button @click="docEditVisible = false">取消</el-button>
        <el-button type="primary" :loading="docEditSaving" @click="saveDocEdit">保存</el-button>
      </template>
    </el-dialog>

    <!-- 打标弹窗(勾选 + 新建标记;编辑/删除统一在「标记统计」页维护) -->
    <TableTagDialog
      v-model="tagDialogVisible"
      :ds-id="dsId"
      :schema="schema"
      :db="db"
      :table-name="tagDialogTable"
      :current-tags="tableTags[tagDialogTable] || []"
      @saved="onTagsSaved"
    />

    <!-- 批量打标弹窗(勾选多张表 → 批量打上选中标记,只增不删;可就地新建标记) -->
    <BatchTagDialog
      v-model="batchTagDialogVisible"
      :ds-id="dsId"
      :schema="schema"
      :db="db"
      :table-names="selectedTables.map((t) => t.name)"
      @saved="onBatchTagged"
    />

    <!-- 关系推导弹窗(行内「推导关联」:预选当前数据源+库+schema+表,对话框自成闭环) -->
    <RelationInferDialog
      v-model="inferDialogVisible"
      :ds-id="dsId"
      :schema="schema"
      :db="db"
      :table-name="inferDialogTable"
      @done="onInferDone"
    />
  </div>
</template>

<script setup>
import { computed, nextTick, onActivated, onDeactivated, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from '../utils/notify'
import { ArrowDown, Loading, QuestionFilled, Refresh, Setting } from '@element-plus/icons-vue'
import request, { submitReportExport } from '../api'
import TableTagDialog from '../components/TableTagDialog.vue'
import BatchTagDialog from '../components/BatchTagDialog.vue'
import RelationInferDialog from '../components/RelationInferDialog.vue'
import ScanDialog from '../components/ScanDialog.vue'
import Breadcrumb from '../components/Breadcrumb.vue'
import ExportButton from '../components/ExportButton.vue'
import { ensureDsName, getDsName, syncTab } from '../stores/tabs'
import { backgroundTasks } from '../stores/backgroundTasks'
import { formatBytes, formatDateTime, formatNumber } from '../utils/format'
import { cellText, exportListToExcel } from '../utils/listExport'

const route = useRoute()
const router = useRouter()
const dsId = route.params.id
const schema = route.params.schema
const db = route.query.db || ''

const tables = ref([])
const loading = ref(false)
// 手动刷新表结构缓存中状态
const refreshing = ref(false)
// 本次表清单是否来自「数据源不可达降级读本地缓存」(响应头 X-Dq-Cache-Fallback)
const cacheFallback = ref(false)
// Word 报告导出中状态(只导出当前库;导出校验在后台任务内进行,失败原因见「报告列表」页签)
const exporting = ref(false)

/** 导出当前库的 Word 数据调研报告(异步任务,单库范围;提交后到「报告列表」页查看) */
async function exportReport() {
  exporting.value = true
  try {
    await submitReportExport(dsId, db, [schema])
    ElMessage.success('导出任务已提交,可在「报告列表」页签查看进度')
  } catch {
    // 提交失败由响应拦截器弹窗
  } finally {
    exporting.value = false
  }
}

/** 导出当前过滤后的表列表 Excel(列与页面一致,行数/大小取值口径同表格展示) */
async function exportExcel() {
  const headers = ['表名', '注释', '标记', '所属系统', '描述', '引擎/表空间', '行数', '总大小', '最近扫描时间']
  try {
    // 服务端分页后前端只有当前页;导出当前筛选的全部行要单独向后端要 allItems(仍应用 keyword/标记/数据筛选/排序)
    const base = `/datasources/${dsId}/schemas/${encodeURIComponent(schema)}`
    const resp = await request.get(`${base}/tables-page?${tablePageQuery({ all: true })}`, { _raw: true })
    const allRows = resp.data?.items || []
    const rows = allRows.map((t) => {
      const er = effectiveRows(t)
      const latest = latestScans.value[t.name]
      return [
        cellText(t.name),
        cellText(t.comment),
        (tableTags.value[t.name] || []).map((tag) => tag.name).join(', '),
        cellText(tableSystems.value[t.name]),
        cellText(docs.value[t.name]),
        cellText(t.storageInfo),
        er.value === null || er.value === undefined ? '' : (er.exact ? '' : '约 ') + formatNumber(er.value),
        formatBytes(effectiveSize(t)),
        latest ? formatDateTime(latest.finishedAt) : ''
      ]
    })
    exportListToExcel(`表列表-${schemaLabel.value}`, headers, rows, '表列表')
  } catch {
    // 导出失败由响应拦截器统一提示
  }
}

/** 导出下拉:当前列表(页面所见行)/扫描结果(每表最新 DONE 快照,弹窗选列)/扫描报告(Word 调研报告) */
function onExportCommand(cmd) {
  if (cmd === 'current') {
    exportExcel()
  } else if (cmd === 'latest') {
    latestExportRef.value?.open()
  } else if (cmd === 'report') {
    exportReport()
  }
}
// schema 下所有基表的字段总数(业务库元数据查询,失败时显示 -)
const columnCount = ref(null)
const keyword = ref('')
// 表列表前端分页:2万+表时 Element Plus 一次性渲染全部行会卡死,只把当前页交给 el-table
const tablePage = ref(1)
const tablePageSize = ref(100)
const COLUMN_COUNT_SKIP_LIMIT = 5000

// 可自定义显示列(表名/序号/操作列固定显示);存隐藏列而非可见列,新增列对老用户默认显示
const COLUMN_DEFS = [
  { key: 'comment', label: '注释' },
  { key: 'tags', label: '标记' },
  { key: 'system', label: '所属系统' },
  { key: 'doc', label: '描述' },
  { key: 'storage', label: '引擎/表空间' },
  { key: 'rows', label: '行数' },
  { key: 'size', label: '总大小' },
  { key: 'scanTime', label: '最近扫描时间' }
]
const HIDDEN_COLS_KEY = 'tables.hiddenColumns'
// 读取本地保存的隐藏列;无保存记录时默认隐藏「所属系统」列(该功能暂缓,数据仍在采集,可在列设置开启)
function loadHiddenCols() {
  const raw = localStorage.getItem(HIDDEN_COLS_KEY)
  if (raw === null) return ['system']
  try {
    const saved = JSON.parse(raw)
    if (Array.isArray(saved)) {
      const all = COLUMN_DEFS.map((c) => c.key)
      return saved.filter((k) => all.includes(k))
    }
  } catch { /* 本地缓存损坏按默认处理 */ }
  return ['system']
}
const hiddenCols = ref(loadHiddenCols())
watch(hiddenCols, (v) => localStorage.setItem(HIDDEN_COLS_KEY, JSON.stringify(v)), { deep: true })
// 列设置弹层的勾选值 = 全部列减去隐藏列
const visibleCols = computed({
  get: () => COLUMN_DEFS.map((c) => c.key).filter((k) => !hiddenCols.value.includes(k)),
  set: (v) => { hiddenCols.value = COLUMN_DEFS.map((c) => c.key).filter((k) => !v.includes(k)) }
})
const colVisible = (key) => !hiddenCols.value.includes(key)
// 全选/全不选
const toggleAllCols = (checked) => {
  visibleCols.value = checked ? COLUMN_DEFS.map((c) => c.key) : []
}

// 表格最大高度 = 视口高 - 表格顶部位置 - 底部留白,配合 max-height 实现表头固定 + 纵向滚动
const tableWrapRef = ref(null)
const tableMaxHeight = ref(600)
function updateTableMaxHeight() {
  const top = tableWrapRef.value?.getBoundingClientRect().top
  if (top) tableMaxHeight.value = Math.max(300, Math.floor(window.innerHeight - top - 16))
}
// 本地标记多选筛选:选中的标记 id(字符串数组),OR 逻辑--任一命中即展示
const selectedTagIds = ref([])
const selectedTables = ref([])
// 每张表最近一次 DONE 扫描的信息(表名 -> { jobId, finishedAt, totalRows, sizeBytes, sampled }),
// 有值的表名渲染为链接;非采样表的 totalRows 为精确行数,优先于元数据估算展示
const latestScans = ref({})
// 是否有任一表的最新 DONE 扫描数据:无数据时禁用「导出扫描结果」按钮(后端同样以 409 拦截)
const hasLatestScans = computed(() => Object.keys(latestScans.value).length > 0)
// 最新扫描结果导出 URL:每表最近一次表级 DONE 快照,跨任务,不依赖指定任务记录
const latestExportUrl = computed(
  () => `/api/datasources/${dsId}/schemas/${encodeURIComponent(schema)}/export-latest${dbQuery()}`)
// 「导出扫描结果」弹窗组件引用(hideTrigger 模式,由导出下拉菜单项唤起)
const latestExportRef = ref(null)
// 运行中任务里每张未完成表的分段进度(表名 -> { jobId, status, doneChunks, totalChunks })
const runningScans = ref({})
// AI 生成的表说明(表名 -> 说明文字),本地 H2 查询
const docs = ref({})
// 行内「说明」按钮的生成中状态(表名 -> bool)
const docLoading = ref({})
const batchDocLoading = ref(false)
// 手动编辑描述弹窗
const docEditVisible = ref(false)
const docEditTable = ref('')
const docEditText = ref('')
const docEditSaving = ref(false)

// 整个库的表→标记 map(表名 -> [{id,name,color,kind}]),含系统驱动的空表/备份表标记
const tableTags = ref({})
// 当前库下已使用的标记列表(从 tableTags 提取去重,按 id 排序),供标记筛选下拉
const availableTags = computed(() => {
  const seen = new Map()
  for (const tags of Object.values(tableTags.value)) {
    for (const tag of tags) {
      if (!seen.has(tag.id)) seen.set(tag.id, tag)
    }
  }
  return [...seen.values()].sort((a, b) => a.id - b.id)
})
// 打标弹窗
const tagDialogVisible = ref(false)
const tagDialogTable = ref('')

// 整个库的表→所属系统 map(表名 -> 系统名),独立于标记体系;列默认隐藏,可在「列设置」开启
const tableSystems = ref({})
// 批量打标弹窗
const batchTagDialogVisible = ref(false)

// 关系推导弹窗(行内「推导关联」按钮唤起,预选该表)
const inferDialogVisible = ref(false)
const inferDialogTable = ref('')

function openInferDialog(row) {
  inferDialogTable.value = row.name
  inferDialogVisible.value = true
}

// 推导完成:对话框已提示候选数,此处引导去 ER 图页确认
function onInferDone(job) {
  ElMessage.success(`推导完成,发现 ${job.foundCount} 条候选关系,可在「ER 关系」页签确认`)
}

// 本库已采集表 map:表名 -> 采集记录 id(行内「采集/取消采集」按钮状态)
const collectMap = ref({})
// 行内采集按钮的提交中状态(表名 -> bool);批量采集提交中状态
const collectLoading = ref({})
const collectBatchLoading = ref(false)

// 采集请求项:四元组定位一张表(数据源+库+schema+表名),注释做快照
function collectItem(row) {
  return {
    datasourceId: /^\d+$/.test(String(dsId)) ? Number(dsId) : dsId,
    dbName: db || null,
    schemaName: schema,
    tableName: row.name,
    tableComment: row.comment || null
  }
}

// 行内「采集/取消采集」切换:取消按记录 id 删除,采集走批量接口(单表即一项)
async function toggleCollect(row) {
  const id = collectMap.value[row.name]
  collectLoading.value[row.name] = true
  try {
    if (id) {
      await request.delete(`/manual-collects/${id}`)
      const next = { ...collectMap.value }
      delete next[row.name]
      collectMap.value = next
      ElMessage.success(`已取消采集「${row.name}」`)
    } else {
      await request.post('/manual-collects', { items: [collectItem(row)] })
      ElMessage.success(`已采集「${row.name}」,可在「人工采集」页签查看`)
      await reloadCollectMap()
    }
  } finally {
    collectLoading.value[row.name] = false
  }
}

// 批量采集勾选的表:后端幂等,已存在的跳过计数
async function collectBatch() {
  collectBatchLoading.value = true
  try {
    const res = await request.post('/manual-collects', { items: selectedTables.value.map(collectItem) })
    ElMessage.success(`人工采集完成:新增 ${res.added} 张,已存在跳过 ${res.skipped} 张`)
    await reloadCollectMap()
  } finally {
    collectBatchLoading.value = false
  }
}

// 重拉本库采集 map(表名 -> 记录 id),失败静默维持旧值
async function reloadCollectMap() {
  const base = `/datasources/${dsId}/schemas/${encodeURIComponent(schema)}`
  collectMap.value = await request.get(`${base}/manual-collects${dbQuery()}`).catch(() => ({}))
}

// 按标记筛选的只读模式:路由 query 带 tagId 时只显示打了该标记的表,并禁用所有操作类交互
const filterTagId = computed(() => (route.query.tagId ? String(route.query.tagId) : ''))
const filterTagName = computed(() => route.query.tagName || '')

// 清除标记筛选:回到无 tagId 的路由
function clearTagFilter() {
  router.push({ path: route.path, query: db ? { db } : {} })
}

function openTagDialog(row) {
  tagDialogTable.value = row.name
  tagDialogVisible.value = true
}

// 打标保存成功:回填该表最新标记数组
function onTagsSaved(tags) {
  tableTags.value[tagDialogTable.value] = tags
}

// 批量打标成功:重拉本库打标 map(批量接口只返回计数)
async function onBatchTagged() {
  const base = `/datasources/${dsId}/schemas/${encodeURIComponent(schema)}`
  tableTags.value = await request.get(`${base}/table-tags${dbQuery()}`).catch(() => ({}))
}

// 批量 AI 打标进行中的表名集合(并集):全局后台任务跟踪器(1s 轮询 ai-tag kind)里
// 匹配本页 数据源/库/schema 的任务合并;PENDING 排队中的表同样算「打标中」
const aiTaggingTables = computed(() => {
  const set = new Set()
  for (const t of backgroundTasks.list) {
    if (t.kind !== 'ai-tag') continue
    if (String(t.datasourceId) !== String(dsId) || (t.dbName || '') !== db || t.schemaName !== schema) continue
    for (const name of t.tableNames || []) set.add(name)
  }
  return set
})

// 打标中的表全部终态(集合从非空变空)时重拉本库打标 map 显示最新标签;
// 只在确实经历过打标中任务时触发(初载 0→N 不触发,N→0 才触发),他库任务不影响本页集合
watch(() => aiTaggingTables.value.size, (now, prev) => {
  if (prev > 0 && now === 0) onBatchTagged()
})

const scanDialogVisible = ref(false)
// 行内"扫描"按钮带出的单表目标;为空则按勾选/全库走(字段/提交逻辑内聚在 ScanDialog 组件,打开时组件自行重置默认值)
const singleTable = ref('')

// 行数取值:非采样的最新完成扫描给的是 COUNT(*) 精确值,优先于元数据估算;
// 采样表的 totalRows 只是采样行数,不能当作全表行数,仍用估算值
function effectiveRows(row) {
  const s = latestScans.value[row.name]
  if (s && !s.sampled && s.totalRows !== null && s.totalRows !== undefined) {
    return { value: s.totalRows, exact: true }
  }
  return { value: row.estRows, exact: false }
}

// 大小取值:已扫描的表用最近一次扫描时记录的快照(比当前元数据更接近扫描口径),否则用元数据
function effectiveSize(row) {
  const s = latestScans.value[row.name]
  return s && s.sizeBytes !== null && s.sizeBytes !== undefined ? s.sizeBytes : row.sizeBytes
}

// 数据筛选:'' 全部 / hasData 有数据(有效行数>0) / noData 无数据(有效行数为 0 或未知)
const dataFilter = ref('')
// 服务端分页状态:当前页数据 tables 仅当前页,总数/汇总来自后端 table-page 响应
const tableTotal = ref(0)
const tableSummary = ref({ tableCount: 0, totalEstRows: 0, totalSizeBytes: 0, emptyCount: 0 })

// 当前扫描范围内的表:单表 > 勾选 > 全库(全库不再持全量数组 -> null,ScanDialog 不显示大小上限跳过数)
const scopeTables = computed(() => {
  if (singleTable.value) return tables.value.filter((t) => t.name === singleTable.value)
  return selectedTables.value.length ? selectedTables.value : null
})

// 排序改为服务端 sort 参数,在全量筛选结果上排完再分页(sortable="custom")
const tableSort = ref({ key: '', order: '' })
function onSortChange({ column, order }) {
  tableSort.value = { key: column?.key || column?.property || '', order: order || '' }
  tablePage.value = 1
  fetchTablePage()
}

// 构造服务端分页请求参数:搜索/数据筛选/标记筛选/排序全部下推,前端不再持有全量表
function tablePageQuery({ all = false } = {}) {
  const p = new URLSearchParams()
  if (db) p.set('db', db)
  p.set('page', String(tablePage.value))
  p.set('pageSize', String(tablePageSize.value))
  const kw = keyword.value.trim()
  if (kw) p.set('keyword', kw)
  if (dataFilter.value) p.set('dataFilter', dataFilter.value)
  if (filterTagId.value) p.set('filterTagId', filterTagId.value)
  for (const id of selectedTagIds.value) p.append('tagIds', String(id))
  if (tableSort.value.order) {
    p.set('sort', tableSort.value.key || 'name')
    p.set('order', tableSort.value.order === 'descending' ? 'desc' : 'asc')
  }
  if (all) p.set('all', 'true')
  return p.toString()
}

let tablePageSeq = 0
async function fetchTablePage(refresh = false, loadGuard = null) {
  const seq = ++tablePageSeq
  loading.value = true
  try {
    const base = `/datasources/${dsId}/schemas/${encodeURIComponent(schema)}`
    const resp = await request.get(`${base}/tables-page?${tablePageQuery()}${refresh ? '&refresh=true' : ''}`, { _raw: true })
    if (seq !== tablePageSeq || (loadGuard !== null && loadGuard !== loadSeq)) return
    const d = resp.data || {}
    tables.value = d.items || []
    tableTotal.value = d.total || 0
    tableSummary.value = {
      tableCount: d.tableCount || 0,
      totalEstRows: d.totalEstRows || 0,
      totalSizeBytes: d.totalSizeBytes || 0,
      emptyCount: d.emptyCount || 0
    }
    if (d.page && d.page !== tablePage.value) tablePage.value = d.page
    cacheFallback.value = resp.headers?.['x-dq-cache-fallback'] === 'true'
  } finally {
    if (seq === tablePageSeq) loading.value = false
  }
}

function tableIndex(i) {
  return (tablePage.value - 1) * tablePageSize.value + i + 1
}

function onPageChange() { fetchTablePage() }
function onPageSizeChange() { tablePage.value = 1; fetchTablePage() }

// 过滤/搜索走服务端:改动条件回第1页再请求;关键词防抖 300ms
let keywordTimer = null
watch(keyword, () => {
  if (keywordTimer) clearTimeout(keywordTimer)
  keywordTimer = setTimeout(() => { tablePage.value = 1; fetchTablePage() }, 300)
})
watch([dataFilter, selectedTagIds, filterTagId], () => { tablePage.value = 1; fetchTablePage() }, { deep: true })

// 递增加载序号:表清单刷新与单独回源的字段总数都可能并发回来,只认最新一轮
let loadSeq = 0

async function load(refresh = false) {
  const seq = ++loadSeq
  loading.value = true
  cacheFallback.value = false
  columnCount.value = null
  tablePage.value = 1
  try {
    const base = `/datasources/${dsId}/schemas/${encodeURIComponent(schema)}`
    // refresh=true 时表清单强制从业务库拉最新结构并覆盖本地缓存;其余数据为本地 H2/实时查询,不受 refresh 影响
    const q = dbQuery()
    // 最新扫描映射/表说明查的是本地 H2,失败时仅影响表名是否可点与说明展示,不阻塞表列表
    const [latest, tableDocs, tagMap, collects, systemMap] = await Promise.all([
      request.get(`${base}/latest-scan-jobs${q}`).catch(() => ({})),
      request.get(`${base}/table-docs${q}`).catch(() => ({})),
      request.get(`${base}/table-tags${q}`).catch(() => ({})),
      request.get(`${base}/manual-collects${q}`).catch(() => ({})),
      request.get(`${base}/table-systems${q}`).catch(() => ({}))
    ])
    if (seq !== loadSeq) return
    latestScans.value = latest || {}
    docs.value = tableDocs || {}
    tableTags.value = tagMap || {}
    collectMap.value = collects || {}
    tableSystems.value = systemMap || {}
    // 服务端分页:只取当前页 items 和整库汇总,2万+表不再把全量 JSON 传给前端
    await fetchTablePage(refresh, seq)
    if (seq !== loadSeq) return
    // 字段总数需业务库元数据(DPA 还要拉整库字段),是可选统计:独立回源、静默失败,
    // 不阻塞表清单渲染;超时/失败就显示 -,不再弹「操作失败」盖住已加载的表
    // 2万+表时字段总数要整库 returnColumn=true,会拖垮后端;大 schema 不做这个可选统计,显示 -
    if (tableSummary.value.tableCount <= COLUMN_COUNT_SKIP_LIMIT) {
      request.get(`${base}/column-count${q}${refresh ? (q ? '&' : '?') + 'refresh=true' : ''}`, { _silent: true })
        .then((count) => { if (seq === loadSeq) columnCount.value = count })
        .catch(() => {})
    }
  } finally {
    if (seq === loadSeq) {
      loading.value = false
      // 数据到位后布局可能变化(汇总条出现),重算表格最大高度
      nextTick(updateTableMaxHeight)
    }
  }
}

/** 手动刷新:从业务库拉最新表结构并覆盖本地缓存;数据源不可达时后端降级返回本地缓存 */
async function refreshTables() {
  refreshing.value = true
  try {
    await load(true)
    if (cacheFallback.value) {
      ElMessage.warning('数据源当前不可达,已保留本地缓存的表结构')
    } else {
      ElMessage.success('已从数据源刷新表结构缓存')
    }
  } finally {
    refreshing.value = false
  }
}

// 轮询运行中扫描进度(本地 H2 查询,开销极小);没有运行中任务时也低频探一次,能发现别处发起的扫描
let pollTimer = null
async function fetchRunning() {
  const base = `/datasources/${dsId}/schemas/${encodeURIComponent(schema)}`
  runningScans.value = await request.get(`${base}/running-scans${dbQuery()}`).catch(() => ({}))
}

function startPolling() {
  stopPolling()
  pollTimer = setInterval(fetchRunning, 2000)
}

function stopPolling() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

// 表级分段进度百分比
function scanPercent(s) {
  if (!s.totalChunks) return 0
  return Math.min(100, Math.round((s.doneChunks / s.totalChunks) * 100))
}

// 点击进度条跳到正在扫描的任务详情
function goRunningJob(row) {
  router.push(`/scans/${runningScans.value[row.name].jobId}?schema=${encodeURIComponent(db ? `${db}.${schema}` : schema)}`)
}

// 行内"扫描"按钮:只扫这一张表
function scanSingle(row) {
  singleTable.value = row.name
  scanDialogVisible.value = true
}

// 生成单表 AI 说明;大模型响应较慢,单请求超时放宽到 130s(后端读超时 120s)
async function generateDoc(row) {
  docLoading.value[row.name] = true
  try {
    const base = `/datasources/${dsId}/schemas/${encodeURIComponent(schema)}`
    const res = await request.post(`${base}/tables/${encodeURIComponent(row.name)}/doc${dbQuery()}`, null, { timeout: 130000 })
    docs.value[row.name] = res.description
    ElMessage.success(`已生成「${row.name}」的表说明`)
  } finally {
    docLoading.value[row.name] = false
  }
}

// 打开手动编辑描述弹窗(标记筛选只读模式下不可编辑)
function openDocEdit(row) {
  if (filterTagId.value) return
  docEditTable.value = row.name
  docEditText.value = docs.value[row.name] || ''
  docEditVisible.value = true
}

// 保存手动编辑的描述
async function saveDocEdit() {
  const text = docEditText.value.trim()
  if (!text) {
    ElMessage.warning('描述不能为空')
    return
  }
  docEditSaving.value = true
  try {
    const base = `/datasources/${dsId}/schemas/${encodeURIComponent(schema)}`
    await request.put(`${base}/tables/${encodeURIComponent(docEditTable.value)}/doc${dbQuery()}`, { description: text })
    docs.value[docEditTable.value] = text
    docEditVisible.value = false
    ElMessage.success('已保存')
  } finally {
    docEditSaving.value = false
  }
}

// 批量生成勾选的表说明:并发 2 逐表调单表接口,单表失败不影响其他
async function generateDocsBatch() {
  const queue = [...selectedTables.value]
  batchDocLoading.value = true
  let ok = 0
  let fail = 0
  async function worker() {
    while (queue.length) {
      const row = queue.shift()
      try {
        const base = `/datasources/${dsId}/schemas/${encodeURIComponent(schema)}`
        const res = await request.post(`${base}/tables/${encodeURIComponent(row.name)}/doc${dbQuery()}`, null, { timeout: 130000 })
        docs.value[row.name] = res.description
        ok++
      } catch {
        fail++ // 单表错误消息已由拦截器弹出
      }
    }
  }
  try {
    await Promise.all([worker(), worker()])
    ElMessage.success(`表说明生成完成:成功 ${ok} 张,失败 ${fail} 张`)
  } finally {
    batchDocLoading.value = false
  }
}

// 排序用:该表最近扫描完成时间的毫秒值,未扫描过排最前
function latestScanTime(row) {
  const t = latestScans.value[row.name]?.finishedAt
  return t ? new Date(t).getTime() : 0
}

// ---------- 面包屑 ----------
const dsName = computed(() => getDsName(dsId) || `数据源 ${dsId}`)
const schemaLabel = computed(() => (db ? `${db}.${schema}` : schema))
const breadcrumbItems = computed(() => [
  { label: dsName.value, to: `/datasources/${dsId}/schemas` },
  { label: schemaLabel.value }
])

function dbQuery() {
  return db ? `?db=${encodeURIComponent(db)}` : ''
}

function onSelectionChange(rows) {
  selectedTables.value = rows
}

// 点击表名统一进入字段明细页:已扫描带 jobId(展示扫描统计),未扫描仅结构
function goTableDetail(row) {
  const s = latestScans.value[row.name]
  const base = `/datasources/${dsId}/schemas/${encodeURIComponent(schema)}/tables/${encodeURIComponent(row.name)}${dbQuery()}`
  router.push(s ? `${base}${dbQuery() ? '&' : '?'}jobId=${s.jobId ?? s}` : base)
}

function openScanDialog() {
  singleTable.value = ''
  scanDialogVisible.value = true
}

// 首次挂载标记:onActivated 在首次挂载后也会触发,避免与 onMounted 重复加载
const mounted = ref(false)

onMounted(async () => {
  await load()
  mounted.value = true
  fetchRunning()
  startPolling()
  window.addEventListener('resize', updateTableMaxHeight)
  // 数据源名兜底解析:刷新/直达 URL 无 ?name= 时也能恢复真名,并刷新页签标题
  ensureDsName(dsId).then(() => syncTab(route))
})

// 页签下钻时是失活而非卸载:停掉轮询,回来时重载表列表(行数/大小/最近扫描/表说明)并恢复轮询
onActivated(() => {
  if (!mounted.value) return // 首次挂载由 onMounted 处理
  load()
  fetchRunning()
  startPolling()
})

onDeactivated(stopPolling)

onUnmounted(() => {
  stopPolling()
  window.removeEventListener('resize', updateTableMaxHeight)
})
</script>

<style scoped>
/* 工具栏按钮组:flex + gap 统一间距,并清掉 el-button 相邻默认 margin(el-dropdown 不吃该规则导致间距不一) */
.toolbar-actions {
  display: flex;
  gap: 12px;
  align-items: center;
}
.toolbar-actions :deep(.el-button) {
  margin-left: 0;
}
.table-pagination {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}
.table-tag {
  margin: 0 4px 2px 0;
}
/* 批量 AI 打标进行中:标记列前置旋转图标(与头栏后台任务指示器同款旋转动画) */
.tag-loading-icon {
  vertical-align: -2px;
  margin-right: 4px;
  color: var(--el-color-primary);
}
.tag-loading-icon.ai-tag-spin {
  animation: dq-ai-tag-spin 1.2s linear infinite;
}
@keyframes dq-ai-tag-spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}
/* 列设置弹层:复选框纵向排列 */
.col-setting {
  display: flex;
  flex-direction: column;
}
/* 全选行与列表之间加分隔线 */
.col-setting-all {
  width: 100%;
  border-bottom: 1px solid var(--el-border-color-lighter);
  padding-bottom: 4px;
  margin-bottom: 4px;
}
.doc-cell {
  display: flex;
  align-items: center;
  gap: 4px;
}
.doc-text {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  cursor: pointer;
}
</style>
