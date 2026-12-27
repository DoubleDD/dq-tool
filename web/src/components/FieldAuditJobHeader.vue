<template>
  <div class="fa-header-wrap">
    <div class="fa-top-bar">
      <div class="fa-title-area">
        <el-button link @click="router.push('/field-audit')">← 返回任务列表</el-button>
        <h3 class="fa-title">{{ job?.name || `任务 #${jobId}` }}</h3>
        <el-tag v-if="job" :type="statusType(job.status)" size="small">{{ statusText(job.status) }}</el-tag>
        <el-tag v-if="isManual" type="info" size="small">手动选择</el-tag>
        <span v-if="job" class="fa-meta">规则方案：{{ job.profileName }}</span>
        <span v-if="job && job.skippedNoValueCount > 0" class="fa-meta">
          (已自动跳过「无价值」{{ job.skippedNoValueCount }} 表)
        </span>
      </div>
      <div class="fa-actions">
        <el-button v-if="detail?.missingIps?.length || detail?.ambiguousTables?.length"
          type="warning" plain size="small" @click="dsDrawerVisible = true">
          待处理数据源({{ (detail?.missingIps?.length || 0) + (detail?.ambiguousTables?.length || 0) }})
        </el-button>
        <el-button v-if="job && ['READY', 'PENDING_DS', 'FAILED'].includes(job.status)"
          type="primary" size="small" :loading="acting" @click="doStart">开始审查</el-button>
        <el-button v-if="job?.status === 'RUNNING'" type="warning" size="small" :loading="acting" @click="doPause">暂停</el-button>
        <el-button v-if="job?.status === 'PAUSED'" type="primary" size="small" :loading="acting" @click="doResume">恢复</el-button>
        <el-button v-if="job?.status === 'DONE'" size="small" :loading="acting" @click="doReevaluate">按最新规则重评</el-button>
        <el-button size="small" @click="openTablesDrawer">表级汇总</el-button>
        <el-button size="small" @click="openConsistencyDrawer">
          跨表一致性<span v-if="detail?.consistencyCount">({{ detail.consistencyCount }})</span>
        </el-button>
        <el-button size="small" @click="emit('refresh')">刷新</el-button>
      </div>
    </div>

    <!-- 进行中进度条 -->
    <div v-if="job && (job.status === 'RUNNING' || job.status === 'PAUSED')" class="fa-progress-bar">
      <div class="fa-progress-text">
        <span>{{ job.stage || '执行中...' }}</span>
        <span>{{ job.doneTables }} / {{ job.totalTables }} 表 ({{ progressPct }}%)</span>
      </div>
      <el-progress :percentage="progressPct" :stroke-width="8" :status="job.status === 'PAUSED' ? 'warning' : undefined" />
    </div>
    <el-alert v-if="job?.status === 'FAILED' && job.errorMessage" type="error" :closable="false"
      :title="'任务异常：' + job.errorMessage" style="margin-bottom: 10px" />

    <!-- 漏斗统计卡片 -->
    <div v-if="job" class="fa-stats-grid">
      <div class="fa-stat-card">
        <div class="fa-stat-label">有效待检表</div>
        <div class="fa-stat-val">{{ job.totalTables }}</div>
        <div class="fa-stat-sub">已匹配 {{ job.dsMatchedTables }} · 缺源 {{ job.dsMissingTables }}</div>
      </div>
      <div v-if="!isManual" class="fa-stat-card fa-stat-ok">
        <div class="fa-stat-label">分类复核「准」</div>
        <div class="fa-stat-val">{{ job.catAccurateCount }}</div>
        <div class="fa-stat-sub">分类准确率 {{ job.categoryAccuracyRate }}%</div>
      </div>
      <div v-if="!isManual" class="fa-stat-card fa-stat-err" style="cursor: pointer" @click="goPage('category-issues')">
        <div class="fa-stat-label">分类复核「不准」</div>
        <div class="fa-stat-val">{{ job.catInaccurateCount }}</div>
        <div class="fa-stat-sub">已跳过命名检查 · 单独导出</div>
      </div>
      <div class="fa-stat-card" style="cursor: pointer" @click="goPage('fields')">
        <div class="fa-stat-label">全量检测字段</div>
        <div class="fa-stat-val">{{ job.totalFields }}</div>
        <div class="fa-stat-sub">规范 {{ job.compliantFields }} · 豁免 {{ job.exemptFields }}</div>
      </div>
      <div class="fa-stat-card fa-stat-warn">
        <div class="fa-stat-label">不规范字段</div>
        <div class="fa-stat-val">{{ job.errorFields + job.warnFields }}</div>
        <div class="fa-stat-sub">必须修改 {{ job.errorFields }} · 建议优化 {{ job.warnFields }}</div>
      </div>
      <div class="fa-stat-card fa-stat-ok">
        <div class="fa-stat-label">字段合规率</div>
        <div class="fa-stat-val">{{ job.fullComplianceRate }}%</div>
        <div class="fa-stat-sub">底线合规率 {{ job.baselineComplianceRate }}%</div>
      </div>
    </div>

    <!-- 双核心页面切换条(与两份独立 Excel 一一对应) -->
    <div class="fa-nav-tabs">
      <div v-if="!isManual" :class="['fa-nav-tab', { active: activePage === 'category-issues' }]" @click="goPage('category-issues')">
        分类不准表清单
        <el-tag size="small" type="danger" effect="plain" style="margin-left: 6px">{{ job?.catInaccurateCount ?? 0 }}</el-tag>
      </div>
      <div :class="['fa-nav-tab', { active: activePage === 'fields' }]" @click="goPage('fields')">
        全量字段明细
        <el-tag size="small" type="primary" effect="plain" style="margin-left: 6px">{{ job?.totalFields ?? 0 }}</el-tag>
      </div>
    </div>

    <!-- 抽屉:表级汇总 -->
    <el-drawer v-model="tablesDrawerVisible" title="表级汇总与匹配状态(逐行对照输入清单)" size="82%">
      <el-table :data="tableRows" v-loading="tablesLoading" border size="small" max-height="calc(100vh - 120px)" scrollbar-always-on>
        <el-table-column prop="sourceRowNo" label="序号" width="65" />
        <el-table-column prop="systemName" label="系统" min-width="150" show-overflow-tooltip />
        <el-table-column prop="dbIp" label="数据库IP" width="125" />
        <el-table-column prop="dbSchemaRaw" label="数据库模式" width="140" show-overflow-tooltip />
        <el-table-column prop="tableEnName" label="中台表名" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">
            <el-button v-if="row.categoryResult === 'ACCURATE' || row.categoryResult === 'MANUAL'" link type="primary"
              @click="jumpToTableFields(row.tableEnName)">
              {{ row.tableEnName }}
            </el-button>
            <span v-else>{{ row.tableEnName }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="tableCnName" label="表中文名" min-width="140" show-overflow-tooltip />
        <el-table-column v-if="!isManual" prop="reviewCategory" label="原分类" width="75" align="center" />
        <el-table-column v-if="!isManual" label="分类复核" width="90" align="center">
          <template #default="{ row }">
            <el-tag v-if="row.categoryResult === 'ACCURATE'" type="success" size="small">准</el-tag>
            <el-tag v-else-if="row.categoryResult === 'INACCURATE'" type="danger" size="small">不准 → {{ row.suggestedCategory }}</el-tag>
            <el-tag v-else-if="row.categoryResult === 'ERROR'" type="warning" size="small">异常</el-tag>
            <el-tag v-else type="info" size="small">{{ row.categoryResult }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="匹配/扫描状态" width="130">
          <template #default="{ row }">{{ matchStatusText(row) }}</template>
        </el-table-column>
        <el-table-column prop="fieldTotal" label="字段数" width="70" align="right" />
        <el-table-column prop="fieldError" label="必改" width="65" align="right" />
        <el-table-column prop="fieldWarn" label="建议" width="65" align="right" />
        <el-table-column label="备注/异常" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.matchError || row.namingError || row.categoryReason || '-' }}</template>
        </el-table-column>
      </el-table>
    </el-drawer>

    <!-- 抽屉:跨表一致性问题(C01~C03) -->
    <el-drawer v-model="consistencyDrawerVisible" title="跨表一致性问题(C01~C03)" size="78%">
      <el-table :data="consistencyRows" v-loading="consistencyLoading" border size="small" max-height="calc(100vh - 120px)" scrollbar-always-on>
        <el-table-column prop="systemName" label="系统" width="160" show-overflow-tooltip />
        <el-table-column prop="dbSchemaRaw" label="数据库模式" width="140" />
        <el-table-column prop="ruleId" label="规则" width="75" />
        <el-table-column prop="ruleName" label="规则名称" width="150" />
        <el-table-column label="级别" width="90">
          <template #default="{ row }">
            <el-tag :type="row.severity === 'ERROR' ? 'danger' : 'warning'" size="small">
              {{ row.severity === 'ERROR' ? '必须修改' : '建议优化' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="conceptOrColumn" label="涉及字段/概念" width="150" />
        <el-table-column prop="tableCount" label="表数" width="65" align="right" />
        <el-table-column prop="detailText" label="差异详情" min-width="220" show-overflow-tooltip />
        <el-table-column prop="suggestion" label="统一建议" min-width="200" show-overflow-tooltip />
      </el-table>
    </el-drawer>

    <!-- 抽屉:缺失/多源数据源处理(就地新增数据源) -->
    <el-drawer v-model="dsDrawerVisible" title="待处理数据源" size="640px">
      <div v-if="detail?.missingIps?.length" style="margin-bottom: 20px">
        <div class="fa-sub-head">以下行未匹配到数据源,请先处理后点击「重新匹配」:</div>
        <el-table :data="detail.missingIps" border size="small">
          <el-table-column label="数据库IP" width="140">
            <template #default="{ row }">
              <span v-if="row.dbIp">{{ row.dbIp }}</span>
              <span v-else style="color: var(--el-color-warning)">（空）</span>
            </template>
          </el-table-column>
          <el-table-column prop="tableCount" label="涉及表数" width="85" align="right" />
          <el-table-column label="涉及模式">
            <template #default="{ row }">{{ (row.schemas || []).join(', ') || '-' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="130">
            <template #default="{ row }">
              <el-button v-if="!row.dbIp" type="primary" link @click="defaultSourceVisible = true">设置默认数据源</el-button>
              <el-button v-else type="primary" link @click="openAddDs(row.dbIp)">添加数据源</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <div v-if="detail?.ambiguousTables?.length" style="margin-bottom: 16px">
        <div class="fa-sub-head">以下表同 IP 命中多个数据源,请下拉选择目标数据源并保存绑定:</div>
        <el-table :data="detail.ambiguousTables" border size="small">
          <el-table-column prop="tableEnName" label="表名" min-width="140" />
          <el-table-column prop="dbSchemaRaw" label="模式" width="130" />
          <el-table-column label="选择数据源" min-width="200">
            <template #default="{ row }">
              <el-select v-model="bindingMap[row.id]" placeholder="请选择数据源" size="small" style="width: 100%">
                <el-option v-for="c in row.candidateDatasources" :key="c.id"
                  :label="`${c.name} (${c.dbType} ${c.host}:${c.port}/${c.database})`" :value="c.id" />
              </el-select>
            </template>
          </el-table-column>
        </el-table>
        <div style="margin-top: 10px; text-align: right">
          <el-button type="primary" size="small" :loading="acting" @click="saveBindings">保存绑定</el-button>
        </div>
      </div>
      <div style="text-align: right; margin-top: 12px">
        <el-button type="primary" plain :loading="acting" @click="doRematch">重新匹配全部数据源</el-button>
      </div>
    </el-drawer>

    <FieldAuditDefaultSourceDialog v-model="defaultSourceVisible" @saved="onDefaultSourceSaved" />
    <DatasourceEditDialog v-model="addDsVisible" :ds="null" @saved="onDsSaved" />
  </div>
</template>

<script setup>
import { computed, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import { ElMessage } from '../utils/notify'
import {
  startFieldAuditJob, pauseFieldAuditJob, resumeFieldAuditJob,
  rematchFieldAuditDatasources, bindFieldAuditDatasources,
  reevaluateFieldAuditJob, listFieldAuditTables, listFieldAuditConsistency
} from '../api'
import { watchTask } from '../stores/backgroundTasks'
import DatasourceEditDialog from './DatasourceEditDialog.vue'
import FieldAuditDefaultSourceDialog from './FieldAuditDefaultSourceDialog.vue'

const props = defineProps({
  jobId: { type: [Number, String], required: true },
  detail: { type: Object, default: null },
  activePage: { type: String, required: true } // 'category-issues' | 'fields'
})
const emit = defineEmits(['refresh', 'jump-table'])

const router = useRouter()
const acting = ref(false)
const tablesDrawerVisible = ref(false)
const tablesLoading = ref(false)
const tableRows = ref([])
const consistencyDrawerVisible = ref(false)
const consistencyLoading = ref(false)
const consistencyRows = ref([])
const dsDrawerVisible = ref(false)
const addDsVisible = ref(false)
const defaultSourceVisible = ref(false)
const bindingMap = reactive({})

const job = computed(() => props.detail?.job || null)
const isManual = computed(() => job.value?.sourceType === 'MANUAL')
const progressPct = computed(() => {
  if (!job.value?.totalTables) return 0
  return Math.min(100, Math.round((job.value.doneTables / job.value.totalTables) * 100))
})

function statusText(s) {
  return { PENDING_DS: '待补数据源', READY: '就绪待跑', RUNNING: '审查中', PAUSED: '已暂停', DONE: '已完成', FAILED: '失败' }[s] || s
}
function statusType(s) {
  return { PENDING_DS: 'warning', READY: 'info', RUNNING: 'primary', PAUSED: 'warning', DONE: 'success', FAILED: 'danger' }[s] || 'info'
}
function matchStatusText(row) {
  if (row.matchStatus === 'DS_MISSING') return '数据源未匹配'
  if (row.matchStatus === 'DS_AMBIGUOUS') return '多源待确认'
  if (row.matchStatus === 'TABLE_NOT_FOUND') return '表不存在'
  if (row.matchStatus === 'CONN_ERROR') return '连接/读取失败'
  if (row.matchStatus === 'DUPLICATE_SKIPPED') return '重复跳过'
  if (row.categoryResult === 'INACCURATE') return '分类不准(已跳过)'
  if (row.namingStatus === 'DONE') return '已完成命名检查'
  return row.namingStatus || '待执行'
}

function goPage(page) {
  if (page === props.activePage) return
  router.push(`/field-audit/${props.jobId}/${page}`)
}

async function doStart() {
  acting.value = true
  try {
    await startFieldAuditJob(props.jobId)
    ElMessage.success('已启动后台审查任务')
    watchTask()
    emit('refresh')
  } finally {
    acting.value = false
  }
}

async function doPause() {
  acting.value = true
  try {
    await pauseFieldAuditJob(props.jobId)
    emit('refresh')
  } finally {
    acting.value = false
  }
}

async function doResume() {
  acting.value = true
  try {
    await resumeFieldAuditJob(props.jobId)
    watchTask()
    emit('refresh')
  } finally {
    acting.value = false
  }
}

async function doReevaluate() {
  await ElMessageBox.confirm('将使用当前最新规则方案重新评估所有分类「准」表的确定性规则(不重复连库、不重复调分类 AI),继续吗?', '按最新规则重评', { type: 'info' })
  acting.value = true
  try {
    await reevaluateFieldAuditJob(props.jobId)
    ElMessage.success('已按最新规则完成重评')
    emit('refresh')
  } finally {
    acting.value = false
  }
}

async function openTablesDrawer() {
  tablesDrawerVisible.value = true
  tablesLoading.value = true
  try {
    tableRows.value = await listFieldAuditTables(props.jobId)
  } finally {
    tablesLoading.value = false
  }
}

function jumpToTableFields(tableEnName) {
  tablesDrawerVisible.value = false
  if (props.activePage === 'fields') {
    emit('jump-table', tableEnName)
  } else {
    router.push({ path: `/field-audit/${props.jobId}/fields`, query: { tableName: tableEnName } })
  }
}

async function openConsistencyDrawer() {
  consistencyDrawerVisible.value = true
  consistencyLoading.value = true
  try {
    consistencyRows.value = await listFieldAuditConsistency(props.jobId)
  } finally {
    consistencyLoading.value = false
  }
}

function openAddDs() {
  addDsVisible.value = true
}

async function onDsSaved() {
  await doRematch()
}

async function onDefaultSourceSaved() {
  await doRematch()
}

async function doRematch() {
  acting.value = true
  try {
    await rematchFieldAuditDatasources(props.jobId)
    ElMessage.success('已重新匹配数据源')
    emit('refresh')
  } finally {
    acting.value = false
  }
}

async function saveBindings() {
  const bindings = Object.entries(bindingMap)
    .filter(([, dsId]) => dsId)
    .map(([itemId, dsId]) => ({ tableItemId: Number(itemId), datasourceId: Number(dsId) }))
  if (!bindings.length) {
    ElMessage.warning('请先选择需要绑定的数据源')
    return
  }
  acting.value = true
  try {
    await bindFieldAuditDatasources(props.jobId, bindings)
    ElMessage.success('数据源绑定已保存')
    emit('refresh')
  } finally {
    acting.value = false
  }
}
</script>

<style scoped>
.fa-header-wrap {
  flex-shrink: 0;
  margin-bottom: 12px;
}
.fa-top-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.fa-title-area {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.fa-title {
  margin: 0;
  font-size: 16px;
}
.fa-meta {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.fa-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.fa-progress-bar {
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  margin-bottom: 10px;
}
.fa-progress-text {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  color: var(--el-text-color-regular);
  margin-bottom: 6px;
}
.fa-stats-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 10px;
  margin-bottom: 12px;
}
.fa-stat-card {
  padding: 10px 12px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--el-bg-color-overlay);
}
.fa-stat-label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.fa-stat-val {
  font-size: 20px;
  font-weight: 600;
  margin: 2px 0;
}
.fa-stat-sub {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
.fa-stat-ok .fa-stat-val { color: var(--el-color-success); }
.fa-stat-err .fa-stat-val { color: var(--el-color-danger); }
.fa-stat-warn .fa-stat-val { color: var(--el-color-warning); }
.fa-nav-tabs {
  display: flex;
  gap: 4px;
  border-bottom: 2px solid var(--el-border-color-lighter);
}
.fa-nav-tab {
  padding: 8px 16px;
  cursor: pointer;
  font-size: 14px;
  font-weight: 500;
  color: var(--el-text-color-regular);
  border-bottom: 2px solid transparent;
  margin-bottom: -2px;
  display: flex;
  align-items: center;
}
.fa-nav-tab:hover {
  color: var(--el-color-primary);
}
.fa-nav-tab.active {
  color: var(--el-color-primary);
  border-bottom-color: var(--el-color-primary);
}
.fa-sub-head {
  font-size: 13px;
  color: var(--el-text-color-regular);
  margin-bottom: 8px;
}
</style>
