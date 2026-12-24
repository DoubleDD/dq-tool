<template>
  <div class="ai-config-wrap">
  <el-form label-width="100px" v-loading="loading || saving">
    <el-form-item label="接口地址">
      <el-input v-model="form.baseUrl" placeholder="如 https://api.deepseek.com 或 http://localhost:11434/v1" />
    </el-form-item>
    <el-form-item label="API Key">
      <el-input v-model="form.apiKey" type="password" show-password
                :placeholder="hasKey ? '已配置,留空则不修改' : '请输入 API Key'" />
    </el-form-item>
    <el-form-item label="模型">
      <el-input v-model="form.model" placeholder="如 deepseek-chat / qwen-plus" />
    </el-form-item>

    <el-form-item label="计费价格">
      <div class="price-block">
        <!-- 峰谷计价开关:关闭时只用单一价格,不区分时段 -->
        <div class="price-row">
          <span class="price-label price-label-wide">峰谷计价</span>
          <el-switch v-model="form.peakValleyEnabled" size="small" />
          <span class="price-unit">关闭后仅按单一价格计费,不区分时段</span>
        </div>

        <!-- 开启:两档价格(工作时间/非工作时间)+ 工作时间段 + 周末 -->
        <template v-if="form.peakValleyEnabled">
          <div class="price-row">
            <span class="price-label price-label-wide">工作时间(高峰)</span>
            <span class="price-cell">输入价 <el-input-number v-model="form.peakInputPrice" :min="0" :precision="2"
              :step="0.5" :controls="false" size="small" /></span>
            <span class="price-cell">输出价 <el-input-number v-model="form.peakOutputPrice" :min="0" :precision="2"
              :step="0.5" :controls="false" size="small" /></span>
            <span class="price-unit">元/百万 token</span>
          </div>
          <div class="price-row">
            <span class="price-label price-label-wide">非工作时间(谷价)</span>
            <span class="price-cell">输入价 <el-input-number v-model="form.valleyInputPrice" :min="0" :precision="2"
              :step="0.5" :controls="false" size="small" /></span>
            <span class="price-cell">输出价 <el-input-number v-model="form.valleyOutputPrice" :min="0" :precision="2"
              :step="0.5" :controls="false" size="small" /></span>
            <span class="price-unit">元/百万 token</span>
          </div>

          <div class="period-row">
            <span class="price-label price-label-wide">工作时间段</span>
            <div class="period-list">
              <div v-for="(p, i) in form.workPeriods" :key="i" class="period-item">
                <el-time-select v-model="p.start" start="00:00" end="23:30" step="00:30" size="small"
                                placeholder="开始" style="width: 108px" />
                <span class="price-unit">~</span>
                <el-time-select v-model="p.end" start="00:00" end="23:30" step="00:30" size="small"
                                placeholder="结束" style="width: 108px" />
                <el-button link type="danger" :icon="Delete" :disabled="form.workPeriods.length <= 1"
                           title="删除该时段" @click="removePeriod(i)" />
              </div>
              <el-button link type="primary" :icon="Plus" @click="addPeriod">添加时段</el-button>
            </div>
          </div>

          <div class="price-row">
            <span class="price-label price-label-wide">周末按谷价</span>
            <el-switch v-model="form.weekendValley" size="small" />
            <span class="price-unit">周六/日全天按谷价计费</span>
          </div>

          <div class="price-hint">
            工作时间段(如 09:00-12:00、14:00-18:00)内按高峰价,其余时间与周末按谷价;时间段可添加多段。
            默认价为 DeepSeek 官方价(2026-08 起,旗舰 V4-Pro):工作时间输入 9 元/输出 27 元,非工作时间输入 4.5
            元/输出 13.5 元(每百万 token);使用其他模型请按实际价格修改。
          </div>
        </template>

        <!-- 关闭:单一价格 -->
        <template v-else>
          <div class="price-row">
            <span class="price-label price-label-wide">输入价</span>
            <el-input-number v-model="form.peakInputPrice" :min="0" :precision="2" :step="0.5"
                             :controls="false" size="small" />
            <span class="price-unit">元/百万 token</span>
          </div>
          <div class="price-row">
            <span class="price-label price-label-wide">输出价</span>
            <el-input-number v-model="form.peakOutputPrice" :min="0" :precision="2" :step="0.5"
                             :controls="false" size="small" />
            <span class="price-unit">元/百万 token</span>
          </div>
          <div class="price-hint">
            按单一输入/输出价计费,不区分工作时间与周末。
            默认价为 DeepSeek 官方价(2026-08 起,旗舰 V4-Pro):输入 9 元、输出 27 元(每百万 token);
            使用其他模型请按实际价格修改。
          </div>
        </template>
      </div>
    </el-form-item>

    <el-form-item label="连接测试">
      <el-button size="small" :loading="testing" @click="test">测试连接</el-button>
      <span class="test-hint">按当前填写内容测试接口可用性(未保存也可)</span>
      <!-- 测试结果行内展示(同一行末尾),不走全局通知 -->
      <span v-if="testResult" class="test-result" :class="testResult.ok ? 'ok' : 'fail'">
        <el-icon><component :is="testResult.ok ? CircleCheck : CircleClose" /></el-icon>
        {{ testResult.message }}
      </span>
    </el-form-item>
  </el-form>
  <!-- 隐蔽入口:AI 配置区域右下角的极小圆点,点击管理「模型数据访问白名单」(仅技术支持使用) -->
  <button type="button" class="data-guard-dot" aria-label="数据访问控制" @click="openWhitelist"></button>

  <el-dialog v-model="whitelistVisible" title="模型数据访问白名单" width="560px" append-to-body>
    <div class="wl-desc">
      扫描后自动打标、比对残余对象补配、同名对象消歧在调用大模型前会校验接口地址:
      默认仅放行内网私网地址(10.0.0.0/8、172.16.0.0/12、192.168.0.0/16);本机回环可能被代理转发到公网、不算默认安全,回环与其他地址一样需登记主机名或 IP 后才允许访问数据。
    </div>
    <div class="wl-current">
      <span class="wl-label">当前接口主机:</span>
      <code class="wl-current-host">{{ currentHost || '未填写或地址无效' }}</code>
      <el-button size="small" :disabled="!currentHost" @click="addCurrentHost">加入白名单</el-button>
    </div>
    <div class="wl-add">
      <el-input v-model="whitelistInput" size="small" clearable
                placeholder="主机名或 IP,如 api.deepseek.com / 10.0.0.8 / host:8000"
                @keyup.enter="addWhitelistEntry" />
      <el-button size="small" type="primary" @click="addWhitelistEntry">添加</el-button>
    </div>
    <div class="wl-list" v-loading="whitelistLoading">
      <el-tag v-for="h in whitelistDraft" :key="h" closable @close="removeWhitelistEntry(h)">{{ h }}</el-tag>
      <span v-if="!whitelistLoading && !whitelistDraft.length" class="wl-empty">暂无白名单</span>
    </div>
    <template #footer>
      <el-button size="small" @click="whitelistVisible = false">取消</el-button>
      <el-button size="small" type="primary" :loading="whitelistSaving" @click="saveWhitelist">保存白名单</el-button>
    </template>
  </el-dialog>
  </div>
</template>

<script setup>
/**
 * AI 大模型接口配置表单(「系统设置」页使用)。
 * GET/PUT /api/ai-config;apiKey 明文不回传,仅 hasKey 标记。
 * 计费价格按「工作时间(高峰)/ 非工作时间(谷价)」两档,工作时间段可多段(元素 "HH:mm-HH:mm")。
 * 由父级调 load() 拉取、save() 保存(返回是否成功);保存成功 emit('saved')。
 */
import { computed, reactive, ref } from 'vue'
import { ElMessage } from '../utils/notify'
import { Delete, Plus, CircleCheck, CircleClose } from '@element-plus/icons-vue'
import request from '../api'

const emit = defineEmits(['saved'])
const loading = ref(false)
const saving = ref(false)
const testing = ref(false)
const hasKey = ref(false)
// 最近一次连接测试的行内结果:{ ok, message };null 表示尚未测试
const testResult = ref(null)
// 隐蔽白名单弹窗状态(仅在点击右下角小圆点后加载/展示)
const whitelistVisible = ref(false)
const whitelistLoading = ref(false)
const whitelistSaving = ref(false)
const whitelistInput = ref('')
const whitelistDraft = ref([])
const form = reactive({
  baseUrl: '',
  apiKey: '',
  model: '',
  peakValleyEnabled: true,
  peakInputPrice: 9,
  peakOutputPrice: 27,
  valleyInputPrice: 4.5,
  valleyOutputPrice: 13.5,
  workPeriods: [{ start: '09:00', end: '12:00' }, { start: '14:00', end: '18:00' }],
  weekendValley: true
})

/** 从接口地址/域名输入中提取规范化主机名(去协议、端口、路径、方括号;小写) */
function extractHost(raw) {
  const text = String(raw || '').trim()
  if (!text) return ''
  try {
    const uri = new URL(/^[a-z][a-z0-9+.-]*:\/\//i.test(text) ? text : 'http://' + text)
    return (uri.hostname || '').replace(/^\[|\]$/g, '').toLowerCase()
  } catch {
    return ''
  }
}

const currentHost = computed(() => extractHost(form.baseUrl))

async function openWhitelist() {
  whitelistInput.value = ''
  whitelistVisible.value = true
  whitelistLoading.value = true
  try {
    const res = await request.get('/ai-config/data-whitelist')
    whitelistDraft.value = Array.isArray(res?.hosts) ? [...res.hosts] : []
  } catch {
    whitelistVisible.value = false
  } finally {
    whitelistLoading.value = false
  }
}

function addWhitelistEntry() {
  const raw = whitelistInput.value.trim()
  if (!raw) return
  const host = extractHost(raw)
  if (!host) {
    ElMessage.warning('请输入有效的主机名或 IP')
    return
  }
  if (!whitelistDraft.value.includes(host)) whitelistDraft.value.push(host)
  whitelistInput.value = ''
}

function addCurrentHost() {
  if (!currentHost.value) return
  if (!whitelistDraft.value.includes(currentHost.value)) whitelistDraft.value.push(currentHost.value)
}

function removeWhitelistEntry(host) {
  whitelistDraft.value = whitelistDraft.value.filter((h) => h !== host)
}

async function saveWhitelist() {
  whitelistSaving.value = true
  try {
    const res = await request.put('/ai-config/data-whitelist', { hosts: whitelistDraft.value })
    whitelistDraft.value = Array.isArray(res?.hosts) ? [...res.hosts] : []
    whitelistVisible.value = false
    ElMessage.success('白名单已保存')
  } finally {
    whitelistSaving.value = false
  }
}

async function load() {
  loading.value = true
  try {
    const cfg = await request.get('/ai-config')
    form.baseUrl = cfg.baseUrl || ''
    form.model = cfg.model || ''
    form.apiKey = '' // 明文不回传,留空表示不修改
    hasKey.value = !!cfg.hasKey
    // 价格字段为合并默认值后的有效值(未配置时即 DeepSeek 默认价)
    form.peakValleyEnabled = cfg.peakValleyEnabled ?? true
    form.peakInputPrice = cfg.peakInputPrice ?? 9
    form.peakOutputPrice = cfg.peakOutputPrice ?? 27
    form.valleyInputPrice = cfg.valleyInputPrice ?? 4.5
    form.valleyOutputPrice = cfg.valleyOutputPrice ?? 13.5
    form.weekendValley = cfg.weekendValley ?? true
    form.workPeriods = (cfg.workPeriods || []).map((p) => {
      const [s, e] = String(p).split('-')
      return { start: s || '09:00', end: e || '18:00' }
    })
    if (!form.workPeriods.length) form.workPeriods.push({ start: '09:00', end: '18:00' })
  } finally {
    loading.value = false
  }
}

async function save() {
  if (!form.baseUrl.trim() || !form.model.trim()) {
    ElMessage.warning('接口地址和模型不能为空')
    return false
  }
  if (!hasKey.value && !form.apiKey.trim()) {
    ElMessage.warning('请填写 API Key')
    return false
  }
  saving.value = true
  try {
    await request.put('/ai-config', {
      baseUrl: form.baseUrl,
      apiKey: form.apiKey,
      model: form.model,
      peakValleyEnabled: form.peakValleyEnabled,
      peakInputPrice: form.peakInputPrice,
      peakOutputPrice: form.peakOutputPrice,
      valleyInputPrice: form.valleyInputPrice,
      valleyOutputPrice: form.valleyOutputPrice,
      workPeriods: form.workPeriods.map((p) => `${p.start}-${p.end}`),
      weekendValley: form.weekendValley
    })
    ElMessage.success('已保存')
    emit('saved')
    return true
  } finally {
    saving.value = false
  }
}

function addPeriod() {
  form.workPeriods.push({ start: '09:00', end: '18:00' })
}
function removePeriod(i) {
  form.workPeriods.splice(i, 1)
}

/** 测试连接:按当前表单值(未保存也可)调用 POST /api/ai-config/test;结果(含失败)行内展示,不弹全局通知 */
async function test() {
  testResult.value = null
  if (!form.baseUrl.trim() || !form.model.trim()) {
    testResult.value = { ok: false, message: '接口地址和模型不能为空' }
    return
  }
  if (!hasKey.value && !form.apiKey.trim()) {
    testResult.value = { ok: false, message: '请填写 API Key' }
    return
  }
  testing.value = true
  try {
    const res = await request.post('/ai-config/test',
      { baseUrl: form.baseUrl, apiKey: form.apiKey, model: form.model },
      { _silent: true })
    testResult.value = { ok: true, message: res.message || '连接成功' }
  } catch (err) {
    testResult.value = { ok: false, message: err.response?.data?.message || err.message || '连接失败' }
  } finally {
    testing.value = false
  }
}

defineExpose({ load, save, test })
</script>

<style scoped>
.ai-config-wrap {
  position: relative;
}
/* 非常不起眼:几乎与背景同色的小圆点,只有知道位置的运维/技术支持会点到 */
.data-guard-dot {
  position: absolute;
  right: 4px;
  bottom: -10px;
  width: 9px;
  height: 9px;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: var(--el-border-color);
  opacity: 0.18;
  cursor: default;
  transition: opacity 0.2s;
}
.data-guard-dot:hover,
.data-guard-dot:focus-visible {
  opacity: 0.8;
  cursor: pointer;
}
.wl-desc {
  font-size: 13px;
  line-height: 1.7;
  color: var(--el-text-color-regular);
  margin-bottom: 14px;
}
.wl-current {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
  font-size: 13px;
}
.wl-label {
  color: var(--el-text-color-secondary);
  white-space: nowrap;
}
.wl-current-host {
  flex: 1;
  min-width: 0;
  padding: 4px 8px;
  border-radius: 4px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.wl-add {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
}
.wl-list {
  min-height: 72px;
  max-height: 220px;
  overflow-y: auto;
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 8px;
  padding: 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
}
.wl-empty {
  font-size: 12px;
  color: var(--el-text-color-placeholder);
}
.test-hint {
  margin-left: 8px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.test-result {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-left: 8px;
  font-size: 12px;
}
.test-result.ok {
  color: var(--el-color-success);
}
.test-result.fail {
  color: var(--el-color-danger);
}
.price-block {
  width: 100%;
}
.price-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
  margin-bottom: 10px;
}
.price-label {
  font-size: 13px;
  color: var(--el-text-color-regular);
  white-space: nowrap;
}
.price-label-wide {
  min-width: 96px;
}
.price-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--el-text-color-regular);
  white-space: nowrap;
}
.price-unit {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  white-space: nowrap;
}
.period-row {
  display: flex;
  align-items: flex-start;
  gap: 8px 12px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.period-row .price-label-wide {
  line-height: 30px;
  min-width: 96px;
}
.period-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.period-item {
  display: flex;
  align-items: center;
  gap: 6px;
}
.price-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.7;
  background: var(--el-fill-color-lighter);
  border-radius: 6px;
  padding: 8px 10px;
  margin-top: 4px;
}
</style>
