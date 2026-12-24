<template>
  <!-- 字段规范检查:默认数据源设置(全局单条,仅一个数据源的某个库/schema) -->
  <el-dialog
    :model-value="modelValue"
    title="默认数据源设置"
    width="80%"
    destroy-on-close
    :close-on-click-modal="false"
    @update:model-value="onVisibleUpdate"
  >
    <div v-loading="loading">
      <el-alert
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 12px"
        title="只能设置一个数据源的某一个库/schema。Excel 清单中「数据库IP」为空的行,按「中台表名」在此默认数据源的该库/schema 下查找对应表做规范检查;数据库IP 不为空的行仍按现有 IP 匹配逻辑处理。"
      />

      <div class="fa-default-current">
        <span>当前设置:</span>
        <template v-if="current && current.exists">
          <el-tag size="small" effect="plain">{{ current.dbType || '-' }}</el-tag>
          <b>{{ current.datasourceName }}</b>
          <span>·</span>
          <b>{{ locOf(current) }}</b>
        </template>
        <el-tag v-else-if="current" type="danger" size="small">
          已设置的数据源 #{{ current.datasourceId }} 不存在,请重新选择
        </el-tag>
        <span v-else class="fa-default-none">尚未设置</span>
      </div>

      <div class="fa-default-picker">
        <TableMultiPicker
          v-model="picked"
          :datasources="dsList"
          level="schema"
          label="库/schema"
          panel-title="已选默认库/schema"
          empty-text="还没有已选库/schema,请在左侧选好数据源后,点库/schema 右侧的 + 加入"
          :validate-add="validateAdd"
          :panel-width="300"
        />
      </div>

      <div class="fa-default-tip">
        只能设置一个库/schema:已选一项后如需更换,请先点右侧「删除」移除后再重新选择。
      </div>
    </div>

    <template #footer>
      <el-button v-if="current" type="danger" plain :loading="submitting" @click="clear">清除默认数据源</el-button>
      <el-button @click="onVisibleUpdate(false)">取消</el-button>
      <el-button type="primary" :disabled="!picked.length" :loading="submitting" @click="save">保存设置</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { ElMessage } from '../utils/notify'
import request, {
  getFieldAuditDefaultSource, saveFieldAuditDefaultSource, clearFieldAuditDefaultSource
} from '../api'
import TableMultiPicker from './TableMultiPicker.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false }
})
const emit = defineEmits(['update:modelValue', 'saved'])

const dsList = ref([])
const current = ref(null)
const picked = ref([])
const loading = ref(false)
const submitting = ref(false)

function locOf(d) {
  return d.db ? `${d.db}.${d.schema}` : d.schema
}

function validateAdd() {
  if (picked.value.length >= 1) return '默认数据源只能设置一个库/schema,请先移除已选中的一项'
  return undefined
}

function onVisibleUpdate(v) {
  emit('update:modelValue', v)
}

async function save() {
  if (!picked.value.length || submitting.value) return
  const t = picked.value[0]
  submitting.value = true
  try {
    const view = await saveFieldAuditDefaultSource({
      datasourceId: Number(t.datasourceId),
      db: t.db || null,
      schema: t.schema
    })
    current.value = view
    ElMessage.success('默认数据源设置已保存')
    emit('saved', view)
    emit('update:modelValue', false)
  } finally {
    submitting.value = false
  }
}

async function clear() {
  try {
    await ElMessageBox.confirm(
      '清除后,数据库IP为空的行将处于待匹配状态,需重新设置默认数据源后「重新匹配数据源」。确认清除?',
      '清除默认数据源',
      { type: 'warning', confirmButtonText: '清除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await clearFieldAuditDefaultSource()
    current.value = null
    picked.value = []
    ElMessage.success('默认数据源已清除')
    emit('saved', null)
    emit('update:modelValue', false)
  } finally {
    submitting.value = false
  }
}

watch(() => props.modelValue, async (v) => {
  if (!v) return
  loading.value = true
  try {
    const [ds, cur] = await Promise.all([request.get('/datasources'), getFieldAuditDefaultSource()])
    dsList.value = ds || []
    current.value = cur || null
    picked.value = cur && cur.exists
      ? [{ datasourceId: cur.datasourceId, db: cur.db || '', schema: cur.schema }]
      : []
  } finally {
    loading.value = false
  }
}, { immediate: true })
</script>

<style scoped>
.fa-default-current {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 10px;
  font-size: 13px;
  color: var(--el-text-color-regular);
  flex-wrap: wrap;
}
.fa-default-none {
  color: var(--el-text-color-secondary);
}
.fa-default-picker {
  height: calc(60vh - 300px);
  min-height: 300px;
  display: flex;
  flex-direction: column;
}
/* 两栏(schema 终态单选)时放宽数据源栏,避免数据源名称被截断 */
.fa-default-picker :deep(.cascade.cols-2 .col-ds) {
  flex: 0 0 36%;
}
.fa-default-tip {
  margin-top: 10px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
