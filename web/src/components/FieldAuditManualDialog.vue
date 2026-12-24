<template>
  <!-- 字段规范检查:手动选择待检表(与元数据同步同款的范围选择器) -->
  <el-dialog
    :model-value="modelValue"
    title="手动选择待检表"
    width="76%"
    destroy-on-close
    :close-on-click-modal="false"
    @update:model-value="onVisibleUpdate"
  >
    <div v-loading="loadingList">
      <el-form label-width="82px" class="fa-manual-form">
        <el-form-item label="规则方案">
          <el-select v-model="selectedProfileId" style="width: 330px">
            <el-option v-for="p in profiles" :key="p.id"
              :label="`${p.name}${p.isDefault ? ' (默认)' : ''}`" :value="p.id" />
          </el-select>
          <el-input v-model="taskName" clearable style="width: 280px; margin-left: 16px"
            placeholder="任务名称（选填,默认按时间生成）" />
        </el-form-item>
      </el-form>

      <div class="fa-manual-mode">
        <span class="fa-manual-mode-label">选择范围</span>
        <el-radio-group v-model="scope">
          <el-radio value="DATASOURCE">整个数据源</el-radio>
          <el-radio value="SCHEMA">指定库/schema</el-radio>
          <el-radio value="TABLE">指定表</el-radio>
        </el-radio-group>
      </div>

      <template v-if="scope === 'DATASOURCE'">
        <div class="fa-manual-head">
          <el-checkbox :model-value="checkAll" :indeterminate="indeterminate" @change="onCheckAll">全选</el-checkbox>
          <span class="fa-manual-count">已选 {{ checked.length }} / {{ dsList.length }}</span>
        </div>
        <el-checkbox-group v-model="checked" class="fa-manual-ds-list">
          <el-checkbox v-for="row in dsList" :key="row.id" :value="row.id" class="fa-manual-ds-item">
            <span class="fa-manual-ds-main">
              <DbTypeIcon :type="row.dbType" />
              <span class="fa-manual-ds-name">{{ row.name }}</span>
              <span class="fa-manual-ds-host" :title="row.jdbcUrl">{{ hostOf(row.jdbcUrl) }}</span>
              <span v-if="row.connStatus === 'ERROR'" class="fa-manual-ds-err">{{ connKindLabel(row) }}</span>
            </span>
          </el-checkbox>
        </el-checkbox-group>
        <div class="fa-manual-tip">将检查所选数据源下的全部表(按数据源的库/schema 层级展开)。</div>
      </template>

      <template v-else-if="scope === 'SCHEMA'">
        <div class="fa-manual-picker">
          <TableMultiPicker
            v-model="pickedSchemas"
            :datasources="dsList"
            level="schema"
            label="选择库/schema"
            panel-title="已选库/schema"
            empty-text="还没有已选库/schema,请在左侧选好数据源后,点库/schema 右侧的 + 加入"
          />
        </div>
        <div class="fa-manual-tip">将检查所选库/schema 下的全部表。</div>
      </template>

      <template v-else>
        <div class="fa-manual-picker">
          <TableMultiPicker
            v-model="pickedTables"
            :datasources="dsList"
            label="选择表"
            panel-title="已选待检表"
            empty-text="还没有已选表,请在左侧选好库/schema 后,点表名右侧的 + 加入"
          />
        </div>
        <div class="fa-manual-tip">可跨数据源/库/schema 累积选择,只检查所选表。</div>
      </template>

      <el-alert type="info" :closable="false" show-icon style="margin-top: 12px"
        title="手动选择的任务不做「复核后分类」复核,所选表将直接进入字段命名规范检查。" />
    </div>

    <template #footer>
      <el-button @click="onVisibleUpdate(false)">取消</el-button>
      <el-button type="primary" :disabled="!canSubmit" :loading="submitting" @click="submit">创建任务</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from '../utils/notify'
import request, { listFieldAuditProfiles, createFieldAuditManual } from '../api'
import DbTypeIcon from './DbTypeIcon.vue'
import TableMultiPicker from './TableMultiPicker.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false }
})
const emit = defineEmits(['update:modelValue', 'created'])

const dsList = ref([])
const profiles = ref([])
const selectedProfileId = ref(null)
const taskName = ref('')
const scope = ref('TABLE')
const checked = ref([])
const pickedSchemas = ref([])
const pickedTables = ref([])
const loadingList = ref(false)
const submitting = ref(false)

const checkAll = computed(() => dsList.value.length > 0 && checked.value.length === dsList.value.length)
const indeterminate = computed(() => checked.value.length > 0 && checked.value.length < dsList.value.length)

const canSubmit = computed(() => {
  if (scope.value === 'DATASOURCE') return checked.value.length > 0
  if (scope.value === 'SCHEMA') return pickedSchemas.value.length > 0
  return pickedTables.value.length > 0
})

function onCheckAll(val) {
  checked.value = val ? dsList.value.map((r) => r.id) : []
}

function hostOf(jdbcUrl) {
  const m = (jdbcUrl || '').match(/(?:@\/\/|:\/\/)([^/:;?]+)/)
  return m ? m[1] : ''
}

function connKindLabel(row) {
  if (row.connKind === 'UNREACHABLE') return '网络不可达'
  if (row.connKind === 'AUTH') return '认证失败'
  return '连接失败'
}

function onVisibleUpdate(v) {
  emit('update:modelValue', v)
}

async function submit() {
  if (!canSubmit.value || submitting.value) return
  submitting.value = true
  try {
    const payload = {
      name: taskName.value.trim() || null,
      profileId: selectedProfileId.value,
      scope: scope.value,
      datasourceIds: [],
      schemas: [],
      tables: []
    }
    if (scope.value === 'DATASOURCE') {
      payload.datasourceIds = [...new Set(checked.value.map(Number))]
    } else if (scope.value === 'SCHEMA') {
      payload.schemas = pickedSchemas.value.map((s) => ({
        datasourceId: Number(s.datasourceId),
        db: s.db || null,
        schema: s.schema
      }))
    } else {
      payload.tables = pickedTables.value.map((t) => ({
        datasourceId: Number(t.datasourceId),
        db: t.db || null,
        schema: t.schema,
        table: t.table
      }))
    }
    const detail = await createFieldAuditManual(payload)
    ElMessage.success(`已创建手动选择任务,共 ${detail?.job?.totalTables ?? 0} 张表`)
    emit('created', detail)
    emit('update:modelValue', false)
  } finally {
    submitting.value = false
  }
}

watch(() => props.modelValue, async (v) => {
  if (!v) return
  scope.value = 'TABLE'
  taskName.value = ''
  checked.value = []
  pickedSchemas.value = []
  pickedTables.value = []
  loadingList.value = true
  try {
    const [ds, ps] = await Promise.all([request.get('/datasources'), listFieldAuditProfiles()])
    dsList.value = ds || []
    profiles.value = ps || []
    const def = profiles.value.find((p) => p.isDefault) || profiles.value[0]
    if (!profiles.value.some((p) => p.id === selectedProfileId.value)) {
      selectedProfileId.value = def?.id ?? null
    }
  } finally {
    loadingList.value = false
  }
}, { immediate: true })
</script>

<style scoped>
.fa-manual-form {
  margin-bottom: 2px;
}
.fa-manual-mode {
  display: flex;
  align-items: center;
  gap: 10px;
  padding-bottom: 10px;
}
.fa-manual-mode-label {
  font-size: 13px;
  color: var(--el-text-color-regular);
}
.fa-manual-picker {
  height: calc(60vh - 280px);
  min-height: 300px;
  display: flex;
  flex-direction: column;
}
.fa-manual-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--el-border-color-extra-light);
}
.fa-manual-count {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.fa-manual-ds-list {
  display: flex;
  flex-direction: column;
  max-height: 340px;
  overflow-y: auto;
}
.fa-manual-ds-item {
  width: 100%;
  height: auto;
  margin-right: 0;
  padding: 6px 0;
}
.fa-manual-ds-item :deep(.el-checkbox__label) {
  flex: 1;
  overflow: hidden;
}
.fa-manual-ds-main {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  max-width: 100%;
}
.fa-manual-ds-name {
  color: var(--el-text-color-primary);
  font-weight: 600;
  white-space: nowrap;
}
.fa-manual-ds-host {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.fa-manual-ds-err {
  color: var(--el-color-danger);
  font-size: 12px;
  white-space: nowrap;
}
.fa-manual-tip {
  margin-top: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
