<template>
  <div class="page-card">
    <div class="toolbar">
      <div style="display: flex; align-items: center; gap: 10px">
        <h3 style="margin: 0">字段规范检查</h3>
        <span style="font-size: 12px; color: var(--el-text-color-secondary)">
          <span v-if="defaultSource">默认数据源:{{ defaultSourceLabel }}</span>
        </span>
      </div>
      <div style="display: flex; gap: 8px; flex-wrap: wrap">
        <el-tooltip :content="defaultSource ? `默认数据源:${defaultSourceLabel}` : '尚未设置默认数据源(点击设置)'" placement="bottom">
          <el-button @click="defaultSourceVisible = true">设置默认数据源</el-button>
        </el-tooltip>
        <el-button type="primary" @click="openManual">手动选择表</el-button>
        <el-button type="primary" @click="openImport">导入审查清单</el-button>
        <el-button @click="downloadTemplate">下载双 Sheet 模版</el-button>
        <el-button @click="router.push('/field-audit/rules')">规则管理</el-button>
        <el-button :type="selection.length ? 'danger' : 'default'" :disabled="!selection.length" @click="removeBatch">
          批量删除{{ selection.length ? `(${selection.length})` : '' }}
        </el-button>
        <el-button :loading="loading" @click="load">刷新</el-button>
      </div>
    </div>

    <el-table :data="jobs" v-loading="loading" border row-key="id" @selection-change="(rows) => (selection = rows)">
      <el-table-column type="selection" width="44" />
      <el-table-column label="任务名称" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">
          <el-button link type="primary" @click="router.push(`/field-audit/${row.id}/fields`)">{{ row.name }}</el-button>
          <div style="font-size: 11px; color: var(--el-text-color-secondary)">
            方案：{{ row.profileName }}
            <span v-if="row.sourceType === 'MANUAL'"> · 手动选择</span>
            <span v-if="row.skippedNoValueCount"> · 跳过无价值 {{ row.skippedNoValueCount }} 表</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="110" align="center">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)" size="small">{{ statusText(row.status) }}</el-tag>
          <div v-if="row.status === 'RUNNING'" style="font-size: 11px; color: var(--el-text-color-secondary); margin-top: 2px">
            {{ row.doneTables }}/{{ row.totalTables }}
          </div>
        </template>
      </el-table-column>
      <el-table-column label="表进度 / 分类复核" width="210">
        <template #default="{ row }">
          <div v-if="row.sourceType === 'MANUAL'" style="font-size: 12px">
            有效 <b>{{ row.totalTables }}</b> 表
            <div style="font-size: 11px; color: var(--el-text-color-secondary); margin-top: 2px">手动选择 · 跳过分类复核</div>
          </div>
          <div v-else style="font-size: 12px">
            有效 <b>{{ row.totalTables }}</b> 表
            <span v-if="row.dsMissingTables" style="color: var(--el-color-warning)"> (缺源 {{ row.dsMissingTables }})</span>
          </div>
          <div v-if="row.sourceType !== 'MANUAL'" style="font-size: 12px; margin-top: 2px">
            <span style="color: var(--el-color-success)">准 {{ row.catAccurateCount }}</span> ·
            <span style="color: var(--el-color-danger)">不准 {{ row.catInaccurateCount }}</span>
            <span v-if="row.catAccurateCount + row.catInaccurateCount > 0" style="color: var(--el-text-color-secondary)">
              ({{ row.categoryAccuracyRate }}%)
            </span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="字段命名规范统计" width="210">
        <template #default="{ row }">
          <div style="font-size: 12px">
            共 <b>{{ row.totalFields }}</b> 字段 · 合规率 <b>{{ row.fullComplianceRate }}%</b>
          </div>
          <div style="font-size: 12px; margin-top: 2px">
            <span style="color: var(--el-color-danger)">必改 {{ row.errorFields }}</span> ·
            <span style="color: var(--el-color-warning)">建议 {{ row.warnFields }}</span> ·
            <span style="color: var(--el-color-success)">规范 {{ row.compliantFields }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="创建时间" width="168" class-name="nowrap-cell">
        <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="290" fixed="right">
        <template #default="{ row }">
          <el-button v-if="['READY', 'PENDING_DS', 'FAILED'].includes(row.status)" link type="primary"
            @click="openPrecheck(row.id)">
            {{ row.status === 'PENDING_DS' ? '配置数据源' : '启动' }}
          </el-button>
          <el-button v-if="row.sourceType !== 'MANUAL'" link type="danger"
            @click="router.push(`/field-audit/${row.id}/category-issues`)">
            分类不准({{ row.catInaccurateCount }})
          </el-button>
          <el-button link type="primary" @click="router.push(`/field-audit/${row.id}/fields`)">
            字段明细({{ row.totalFields }})
          </el-button>
          <el-dropdown trigger="click" style="margin-left: 6px" @command="(cmd) => onExportCmd(row, cmd)">
            <el-button link type="primary">导出 ▾</el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item v-if="row.sourceType !== 'MANUAL'" command="cat">Excel 1：分类不准表清单</el-dropdown-item>
                <el-dropdown-item command="fields">Excel 2：全量字段整改台账</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty description="还没有字段规范检查任务,可点击右上角「手动选择表」或「导入审查清单」" :image-size="64" />
      </template>
    </el-table>

    <!-- 导入与数据源预检弹窗 -->
    <el-dialog v-model="importVisible"
      :title="importedDetail ? (importedDetail.job.sourceType === 'MANUAL' ? '手动选择预检与启动' : '数据源匹配预检与启动') : '导入待检表清单(双 Sheet Excel)'"
      width="720px" destroy-on-close :close-on-click-modal="false">
      <template v-if="!importedDetail">
        <el-form label-width="100px">
          <el-form-item label="规则方案">
            <el-select v-model="selectedProfileId" style="width: 100%">
              <el-option v-for="p in profiles" :key="p.id" :label="`${p.name}${p.isDefault ? ' (默认)' : ''}`" :value="p.id" />
            </el-select>
          </el-form-item>
          <el-form-item label="Excel 文件">
            <el-upload :auto-upload="false" :limit="1" accept=".xlsx" :on-change="onFilePick" :on-remove="() => (uploadFile = null)">
              <el-button type="primary" plain>选择 .xlsx 文件</el-button>
              <template #tip>
                <div class="el-upload__tip">
                  需包含主清单 Sheet（含 系统/数据库IP/数据库模式/中台表名/复核后分类）与「复核后分类」说明 Sheet（分类值/说明）；「无价值」行将自动跳过。
                </div>
              </template>
            </el-upload>
          </el-form-item>
        </el-form>
        <el-alert v-if="defaultSource && defaultSource.exists" type="info" :closable="false" style="margin-bottom: 12px">
          <template #title>
            数据库IP为空的行将使用默认数据源:{{ defaultSourceLabel }}
            <el-button link type="primary" size="small" @click="defaultSourceVisible = true">修改</el-button>
          </template>
        </el-alert>
        <el-alert v-else type="warning" :closable="false" style="margin-bottom: 12px">
          <template #title>
            尚未设置默认数据源(数据库IP为空的行导入后将处于待匹配状态)
            <el-button link type="primary" size="small" @click="defaultSourceVisible = true">去设置</el-button>
          </template>
        </el-alert>
      </template>

      <template v-else>
        <el-alert type="info" :closable="false" style="margin-bottom: 12px"
          :title="importedDetail.job.sourceType === 'MANUAL'
            ? `手动选择共 ${importedDetail.job.totalTables} 张表，已匹配数据源 ${importedDetail.job.dsMatchedTables}`
            : `原始清单共 ${importedDetail.job.rawRowCount} 行 → 自动跳过「无价值」${importedDetail.job.skippedNoValueCount} 行 → 有效待检 ${importedDetail.job.totalTables} 表（已匹配数据源 ${importedDetail.job.dsMatchedTables}，待处理 ${importedDetail.job.dsMissingTables}）`" />

        <div v-if="importedDetail.missingIps?.length" style="margin-bottom: 14px">
          <div style="font-size: 13px; font-weight: 500; margin-bottom: 6px; color: var(--el-color-warning)">
            以下行未匹配到数据源:「数据库IP」为空的行请设置「默认数据源」,其余 IP 请点击「添加数据源」,保存后会自动重新匹配:
          </div>
          <el-table :data="importedDetail.missingIps" border size="small">
            <el-table-column label="数据库IP" width="160">
              <template #default="{ row }">
                <span v-if="row.dbIp">{{ row.dbIp }}</span>
                <span v-else style="color: var(--el-color-warning)">（空）</span>
              </template>
            </el-table-column>
            <el-table-column prop="tableCount" label="涉及表数" width="85" align="right" />
            <el-table-column label="涉及模式">
              <template #default="{ row }">{{ (row.schemas || []).join(', ') || '-' }}</template>
            </el-table-column>
            <el-table-column label="操作" width="140">
              <template #default="{ row }">
                <el-button v-if="!row.dbIp" type="primary" link @click="defaultSourceVisible = true">设置默认数据源</el-button>
                <el-button v-else type="primary" link @click="addDsVisible = true">添加数据源</el-button>
              </template>
            </el-table-column>
          </el-table>
        </div>

        <div v-if="importedDetail.ambiguousTables?.length" style="margin-bottom: 14px">
          <div style="font-size: 13px; font-weight: 500; margin-bottom: 6px">
            以下表同 IP 匹配到多个数据源,请手动选择绑定:
          </div>
          <el-table :data="importedDetail.ambiguousTables" border size="small" max-height="220">
            <el-table-column prop="tableEnName" label="中台表名" min-width="140" />
            <el-table-column prop="dbSchemaRaw" label="数据库模式" width="130" />
            <el-table-column label="目标数据源" min-width="220">
              <template #default="{ row }">
                <el-select v-model="bindingMap[row.id]" size="small" placeholder="请选择数据源" style="width: 100%">
                  <el-option v-for="c in row.candidateDatasources" :key="c.id"
                    :label="`${c.name} (${c.dbType} ${c.host}:${c.port}/${c.database})`" :value="c.id" />
                </el-select>
              </template>
            </el-table-column>
          </el-table>
          <div style="text-align: right; margin-top: 8px">
            <el-button size="small" type="primary" plain :loading="submitting" @click="saveAmbiguousBindings">保存绑定</el-button>
          </div>
        </div>
      </template>

      <template #footer>
        <template v-if="!importedDetail">
          <el-button @click="importVisible = false">取消</el-button>
          <el-button type="primary" :loading="submitting" :disabled="!uploadFile" @click="doUpload">上传并预检匹配</el-button>
        </template>
        <template v-else>
          <el-button @click="doRematch" :loading="submitting">重新匹配数据源</el-button>
          <el-button @click="importVisible = false">稍后再跑</el-button>
          <el-button type="primary" :loading="submitting" :disabled="importedDetail.job.dsMatchedTables === 0" @click="doStartImported">
            开始审查({{ importedDetail.job.dsMatchedTables }} 表)
          </el-button>
        </template>
      </template>
    </el-dialog>

    <FieldAuditManualDialog v-model="manualVisible" @created="onManualCreated" />
    <FieldAuditDefaultSourceDialog v-model="defaultSourceVisible" @saved="onDefaultSourceSaved" />
    <DatasourceEditDialog v-model="addDsVisible" :ds="null" @saved="doRematch" />
  </div>
</template>

<script setup>
import { computed, onActivated, onDeactivated, onMounted, onUnmounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import { ElMessage } from '../utils/notify'
import { downloadFile } from '../utils/download'
import { formatDateTime } from '../utils/format'
import {
  listFieldAuditJobs, listFieldAuditProfiles, importFieldAuditExcel,
  getFieldAuditJob, rematchFieldAuditDatasources, bindFieldAuditDatasources,
  startFieldAuditJob, deleteFieldAuditJobs, getFieldAuditDefaultSource
} from '../api'
import { watchTask } from '../stores/backgroundTasks'
import DatasourceEditDialog from '../components/DatasourceEditDialog.vue'
import FieldAuditManualDialog from '../components/FieldAuditManualDialog.vue'
import FieldAuditDefaultSourceDialog from '../components/FieldAuditDefaultSourceDialog.vue'

const router = useRouter()
const jobs = ref([])
const loading = ref(false)
const selection = ref([])
const profiles = ref([])
const selectedProfileId = ref(null)

const importVisible = ref(false)
const manualVisible = ref(false)
const defaultSourceVisible = ref(false)
const defaultSource = ref(null)
const uploadFile = ref(null)
const submitting = ref(false)
const importedDetail = ref(null)
const addDsVisible = ref(false)
const bindingMap = reactive({})

let pollTimer = null

const defaultSourceLabel = computed(() => {
  const d = defaultSource.value
  if (!d) return ''
  if (!d.exists) return '数据源已失效,请重新设置'
  const loc = d.db ? `${d.db}.${d.schema}` : d.schema
  return `${d.datasourceName || '未知数据源'} · ${loc}`
})

function statusText(s) {
  return { PENDING_DS: '待补数据源', READY: '就绪待跑', RUNNING: '审查中', PAUSED: '已暂停', DONE: '已完成', FAILED: '失败' }[s] || s
}
function statusType(s) {
  return { PENDING_DS: 'warning', READY: 'info', RUNNING: 'primary', PAUSED: 'warning', DONE: 'success', FAILED: 'danger' }[s] || 'info'
}

async function load(silent = false) {
  if (!silent) loading.value = true
  try {
    jobs.value = await listFieldAuditJobs()
    const hasRunning = jobs.value.some((j) => j.status === 'RUNNING' || j.status === 'PAUSED')
    if (hasRunning && !pollTimer) {
      pollTimer = setInterval(() => load(true), 2000)
    } else if (!hasRunning && pollTimer) {
      clearInterval(pollTimer)
      pollTimer = null
    }
  } finally {
    loading.value = false
  }
}

async function loadProfiles() {
  profiles.value = await listFieldAuditProfiles()
  const def = profiles.value.find((p) => p.isDefault) || profiles.value[0]
  if (def && !selectedProfileId.value) selectedProfileId.value = def.id
}

async function loadDefaultSource() {
  try {
    defaultSource.value = await getFieldAuditDefaultSource()
  } catch {
    // 读取失败保留已有展示,不影响任务列表
  }
}

async function onDefaultSourceSaved(view) {
  defaultSource.value = view
  // 预检弹窗中设置/清除默认数据源后,自动重新匹配全部表(含数据库IP为空的行)
  if (importVisible.value && importedDetail.value) {
    await doRematch()
  }
}

async function openImport() {
  await loadProfiles()
  uploadFile.value = null
  importedDetail.value = null
  Object.keys(bindingMap).forEach((k) => delete bindingMap[k])
  importVisible.value = true
}

function openManual() {
  manualVisible.value = true
}

function onManualCreated(detail) {
  importedDetail.value = detail
  importVisible.value = true
  load(true)
}

async function openPrecheck(jobId) {
  importedDetail.value = await getFieldAuditJob(jobId)
  Object.keys(bindingMap).forEach((k) => delete bindingMap[k])
  importVisible.value = true
}

function onFilePick(file) {
  uploadFile.value = file.raw
}

async function doUpload() {
  if (!uploadFile.value) return
  submitting.value = true
  try {
    importedDetail.value = await importFieldAuditExcel(uploadFile.value, selectedProfileId.value)
    ElMessage.success('解析完成,请核对数据源匹配状态')
    load(true)
  } finally {
    submitting.value = false
  }
}

async function doRematch() {
  if (!importedDetail.value) return
  submitting.value = true
  try {
    importedDetail.value = await rematchFieldAuditDatasources(importedDetail.value.job.id)
    load(true)
  } finally {
    submitting.value = false
  }
}

async function saveAmbiguousBindings() {
  if (!importedDetail.value) return
  const bindings = Object.entries(bindingMap)
    .filter(([, dsId]) => dsId)
    .map(([itemId, dsId]) => ({ tableItemId: Number(itemId), datasourceId: Number(dsId) }))
  if (!bindings.length) {
    ElMessage.warning('请先选择数据源')
    return
  }
  submitting.value = true
  try {
    importedDetail.value = await bindFieldAuditDatasources(importedDetail.value.job.id, bindings)
    ElMessage.success('绑定已保存')
    load(true)
  } finally {
    submitting.value = false
  }
}

async function doStartImported() {
  if (!importedDetail.value) return
  const jobId = importedDetail.value.job.id
  submitting.value = true
  try {
    await startFieldAuditJob(jobId)
    importVisible.value = false
    ElMessage.success('审查任务已启动')
    watchTask()
    load(true)
    router.push(`/field-audit/${jobId}/fields`)
  } finally {
    submitting.value = false
  }
}

async function removeBatch() {
  if (!selection.value.length) return
  await ElMessageBox.confirm(`确认删除选中的 ${selection.value.length} 个任务?(运行中的任务会自动跳过)`, '批量删除', { type: 'warning' })
  const res = await deleteFieldAuditJobs(selection.value.map((r) => r.id))
  ElMessage.success(`已删除 ${res.deleted.length} 个${res.skipped.length ? `,跳过运行中 ${res.skipped.length} 个` : ''}`)
  load()
}

function downloadTemplate() {
  downloadFile('/api/field-audit-template')
}

function onExportCmd(row, cmd) {
  if (cmd === 'cat') {
    downloadFile(`/api/field-audits/${row.id}/export-category-issues`)
  } else {
    downloadFile(`/api/field-audits/${row.id}/export-naming-ledger`)
  }
}

onMounted(() => { load(); loadDefaultSource() })
onActivated(() => { load(true); loadDefaultSource() })
onDeactivated(() => {
  if (pollTimer) { clearInterval(pollTimer); pollTimer = null }
})
onUnmounted(() => {
  if (pollTimer) { clearInterval(pollTimer); pollTimer = null }
})
</script>
