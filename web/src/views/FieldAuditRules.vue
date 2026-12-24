<template>
  <div class="page-card">
    <div class="toolbar">
      <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
        <el-button link @click="router.push('/field-audit')">← 返回任务列表</el-button>
        <h3 style="margin: 0">字段规范规则管理</h3>
        <el-select v-model="currentId" style="width: 240px" @change="loadDetail">
          <el-option v-for="p in profiles" :key="p.id"
            :label="`${p.name}${p.isDefault ? ' (默认)' : ''}${p.isBuiltin ? ' [内置]' : ''}`" :value="p.id" />
        </el-select>
      </div>
      <div style="display: flex; gap: 8px; flex-wrap: wrap">
        <el-button @click="dryRunVisible = true">在线试跑测试</el-button>
        <el-button @click="openNewProfile">新建方案</el-button>
        <el-button @click="exportProfileJson">导出 JSON</el-button>
        <el-upload :show-file-list="false" :auto-upload="false" accept=".json" :on-change="onImportJson" style="display: inline-flex">
          <el-button>导入 JSON</el-button>
        </el-upload>
        <el-button type="warning" plain @click="resetAll">恢复内置默认</el-button>
        <el-button v-if="profile && !profile.isBuiltin && !profile.isDefault" type="danger" plain @click="removeCurrent">删除方案</el-button>
        <el-button type="primary" :loading="saving" @click="saveProfile">保存规则方案</el-button>
      </div>
    </div>

    <el-tabs v-if="cfg" v-model="activeTab">
      <!-- Tab 1: 全局口径与开关 -->
      <el-tab-pane label="全局口径与开关" name="global">
        <el-form label-width="160px" style="max-width: 760px">
          <el-form-item label="方案名称">
            <el-input v-model="profileForm.name" />
          </el-form-item>
          <el-form-item label="方案说明">
            <el-input v-model="profileForm.description" type="textarea" :rows="2" />
          </el-form-item>
          <el-form-item label="设为默认方案">
            <el-switch v-model="profileForm.isDefault" :disabled="profile?.isDefault" />
          </el-form-item>
          <el-form-item label="校验口径模式">
            <el-radio-group v-model="cfg.auditMode">
              <el-radio value="PURE_NAMING">纯命名模式(仅命名违规计入「不规范」,类型/注释按下方配置降级)</el-radio>
              <el-radio value="STRICT">命名+类型严格模式(命名与有害类型一并计入「不规范」)</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item v-if="cfg.auditMode === 'PURE_NAMING'" label="类型联动规则处理">
            <el-radio-group v-model="cfg.typeRuleMode">
              <el-radio value="INFO_ONLY">仅作优化提示(不拉低命名合规率)</el-radio>
              <el-radio value="ENFORCE">计入不规范</el-radio>
              <el-radio value="OFF">关闭类型校验</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item v-if="cfg.auditMode === 'PURE_NAMING'" label="注释规则处理">
            <el-radio-group v-model="cfg.commentRuleMode">
              <el-radio value="INFO_ONLY">仅作优化提示</el-radio>
              <el-radio value="ENFORCE">计入不规范</el-radio>
              <el-radio value="OFF">关闭注释校验</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="纯类型健康度(T01~T03)">
            <el-switch v-model="cfg.pureTypeRulesEnabled" />
          </el-form-item>
          <el-form-item label="命名阶段 AI 策略">
            <el-radio-group v-model="cfg.namingAiMode">
              <el-radio value="FULL">全表精扫(推荐,全面识别拼音/缩写/名实不符)</el-radio>
              <el-radio value="SUSPECT">疑点增强(省 Token)</el-radio>
              <el-radio value="OFF">关闭命名 AI(纯规则)</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="命名风格">
            <el-select v-model="cfg.namingStyle" style="width: 280px">
              <el-option label="自动随方言(Oracle/达梦允大写蛇形,其余小写)" value="AUTO" />
              <el-option label="强制全小写蛇形(lower_snake_case)" value="LOWER_SNAKE" />
              <el-option label="强制全大写蛇形(UPPER_SNAKE_CASE)" value="UPPER_SNAKE" />
            </el-select>
          </el-form-item>
          <el-form-item label="前置跳过分类值">
            <div style="width: 100%">
              <el-select v-model="cfg.skipCategories" multiple filterable allow-create default-first-option
                placeholder="输入需直接跳过的分类值(如 无价值)" style="width: 100%" />
              <div style="font-size: 12px; color: var(--el-text-color-secondary); margin-top: 4px">
                命中这些「复核后分类」值的行在导入时直接跳过,不查数据源、不连库、不调大模型、不导出。
              </div>
            </div>
          </el-form-item>
        </el-form>
      </el-tab-pane>

      <!-- Tab 2: 内置规则调参 -->
      <el-tab-pane label="内置规则调参" name="builtin">
        <div style="display: flex; gap: 8px; margin-bottom: 10px">
          <el-select v-model="groupFilter" placeholder="按分组筛选" clearable style="width: 180px">
            <el-option v-for="g in ruleGroups" :key="g" :label="g" :value="g" />
          </el-select>
          <el-input v-model="ruleSearch" placeholder="搜规则号/名称" clearable style="width: 220px" />
        </div>
        <el-table :data="filteredBuiltinRules" border size="small">
          <el-table-column prop="id" label="编号" width="74" />
          <el-table-column prop="name" label="规则名称" width="185" />
          <el-table-column prop="group" label="分组" width="120" />
          <el-table-column label="维度" width="85" align="center">
            <template #default="{ row }">{{ dimLabel(row.dimension) }}</template>
          </el-table-column>
          <el-table-column label="启用" width="70" align="center">
            <template #default="{ row }">
              <el-switch :model-value="row.enabled" size="small" @change="(v) => setBuiltinField(row, 'enabled', v)" />
            </template>
          </el-table-column>
          <el-table-column label="严重级别" width="125">
            <template #default="{ row }">
              <el-select :model-value="row.severity" size="small" @change="(v) => setBuiltinField(row, 'severity', v)">
                <el-option label="必须修改(ERROR)" value="ERROR" />
                <el-option label="建议优化(WARN)" value="WARN" />
                <el-option label="优化提示(INFO)" value="INFO" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column prop="suggestTemplate" label="怎么改模板" min-width="200" show-overflow-tooltip />
          <el-table-column label="操作" width="145" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" @click="openEditBuiltin(row)">调参/话术</el-button>
              <el-button v-if="row.customized" link type="warning" @click="resetSingleRule(row.id)">恢复默认</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <!-- Tab 3: 用户自定义规则 -->
      <el-tab-pane :label="`自定义规则 (${cfg.customRules.length})`" name="custom">
        <div style="margin-bottom: 10px">
          <el-button type="primary" size="small" @click="openCustomDialog(null)">+ 新增自定义规则</el-button>
          <span style="margin-left: 10px; font-size: 12px; color: var(--el-text-color-secondary)">
            支持零代码新建「正则匹配」「命名×类型联动」「AI 自然语言条文」三种规则,改完记得点击右上角「保存规则方案」。
          </span>
        </div>
        <el-table :data="cfg.customRules" border size="small">
          <el-table-column prop="id" label="编号" width="76" />
          <el-table-column prop="name" label="规则名称" width="175" />
          <el-table-column label="类型" width="135">
            <template #default="{ row }">
              <el-tag size="small" effect="plain">{{ customTypeLabel(row.type) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="启用" width="70" align="center">
            <template #default="{ row }"><el-switch v-model="row.enabled" size="small" /></template>
          </el-table-column>
          <el-table-column label="级别" width="95">
            <template #default="{ row }">{{ row.severity }}</template>
          </el-table-column>
          <el-table-column label="规则内容" min-width="240" show-overflow-tooltip>
            <template #default="{ row }">
              <span v-if="row.type === 'REGEX'">正则({{ row.target }}): {{ row.pattern }}</span>
              <span v-else-if="row.type === 'NAME_TYPE_LINK'">禁型 {{ (row.forbiddenTypes || []).join('/') }}</span>
              <span v-else>{{ row.aiInstruction }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="120" fixed="right">
            <template #default="{ row, $index }">
              <el-button link type="primary" @click="openCustomDialog(row, $index)">编辑</el-button>
              <el-button link type="danger" @click="cfg.customRules.splice($index, 1)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <!-- Tab 4: 词典、白名单与 Prompt -->
      <el-tab-pane label="词典、白名单与 Prompt" name="dicts">
        <el-form label-width="155px" style="max-width: 820px">
          <el-form-item label="公共审计字段模板">
            <el-radio-group v-model="cfg.dicts.auditTemplate" @change="applyAuditPreset">
              <el-radio-button value="MODERN">现代通用(created_at)</el-radio-button>
              <el-radio-button value="ALIBABA">阿里系(gmt_create)</el-radio-button>
              <el-radio-button value="GOV_CLASSIC">传统政务(create_time)</el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="标准审计字段">
            <div style="display: flex; gap: 8px; width: 100%">
              <el-input v-model="cfg.dicts.auditCreateField" placeholder="创建时间字段" />
              <el-input v-model="cfg.dicts.auditUpdateField" placeholder="更新时间字段" />
              <el-input v-model="cfg.dicts.auditDeleteField" placeholder="逻辑删除字段" />
            </div>
          </el-form-item>
          <el-form-item label="合法缩写白名单">
            <el-input v-model="abbrText" type="textarea" :rows="3" placeholder="逗号分隔,如 id, url, ip, dept, sku" />
          </el-form-item>
          <el-form-item label="行业国标字段白名单">
            <el-input v-model="industryText" type="textarea" :rows="2" placeholder="可选预留扩展(逗号分隔,如水利 SL 323 的 stcd, tm, drp, addvcd)" />
          </el-form-item>
          <el-form-item label="忽略系统/框架表">
            <el-input v-model="ignoredTablesText" type="textarea" :rows="2" placeholder="逗号分隔,支持 * 后缀通配,如 qrtz_*, act_*" />
          </el-form-item>
          <el-form-item label="全局豁免字段白名单">
            <el-input v-model="whiteFieldsText" type="textarea" :rows="2" placeholder="逗号分隔,忽略大小写,如 birthday, dr, ts" />
          </el-form-item>
          <el-form-item label="表级豁免白名单">
            <el-input v-model="whiteTableFieldsText" type="textarea" :rows="2" placeholder="逗号分隔,格式 table.column" />
          </el-form-item>
          <el-divider>AI Prompt 模板微调(附加要求,不破坏系统 JSON 契约)</el-divider>
          <el-form-item label="分类复核附加 Prompt">
            <el-input v-model="cfg.prompts.categoryExtraPrompt" type="textarea" :rows="3"
              placeholder="可选:给 Stage 1 分类复核大模型补充全局判断口径" />
          </el-form-item>
          <el-form-item label="命名审查附加 Prompt">
            <el-input v-model="cfg.prompts.namingExtraPrompt" type="textarea" :rows="3"
              placeholder="可选:给 Stage 2b 字段命名审查大模型补充全局命名要求" />
          </el-form-item>
        </el-form>
      </el-tab-pane>
    </el-tabs>

    <!-- 编辑内置规则参数/话术弹窗 -->
    <el-dialog v-model="builtinEditVisible" :title="`调整内置规则：${editingBuiltin?.id} ${editingBuiltin?.name}`" width="600px" destroy-on-close>
      <el-form v-if="editingBuiltin" label-width="110px">
        <el-form-item label="怎么改模板">
          <el-input v-model="builtinEditForm.suggestTemplate" type="textarea" :rows="2" />
        </el-form-item>
        <el-form-item label="为什么这么改">
          <el-input v-model="builtinEditForm.reasonTemplate" type="textarea" :rows="3" />
        </el-form-item>
        <el-form-item v-if="Object.keys(editingBuiltin.defaultParams || {}).length" label="规则参数(JSON)">
          <el-input v-model="builtinEditForm.paramsJson" type="textarea" :rows="6" style="font-family: monospace" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="builtinEditVisible = false">取消</el-button>
        <el-button type="primary" @click="applyBuiltinEdit">应用到方案</el-button>
      </template>
    </el-dialog>

    <!-- 新增/编辑自定义规则弹窗 -->
    <el-dialog v-model="customDialogVisible" :title="customEditIndex >= 0 ? '编辑自定义规则' : '新增自定义规则'" width="620px" destroy-on-close>
      <el-form label-width="120px">
        <el-form-item label="规则名称" required>
          <el-input v-model="customForm.name" placeholder="如 禁止 f_ 遗留前缀" />
        </el-form-item>
        <el-form-item label="规则类型">
          <el-radio-group v-model="customForm.type">
            <el-radio value="REGEX">正则匹配</el-radio>
            <el-radio value="NAME_TYPE_LINK">命名×类型联动</el-radio>
            <el-radio value="AI_TEXT">AI 自然语言条文</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="归属维度 / 级别">
          <div style="display: flex; gap: 8px">
            <el-select v-model="customForm.dimension" style="width: 140px">
              <el-option label="字段命名" value="NAME" />
              <el-option label="数据类型" value="TYPE" />
              <el-option label="字段注释" value="COMMENT" />
            </el-select>
            <el-select v-model="customForm.severity" style="width: 150px">
              <el-option label="必须修改(ERROR)" value="ERROR" />
              <el-option label="建议优化(WARN)" value="WARN" />
              <el-option label="优化提示(INFO)" value="INFO" />
            </el-select>
          </div>
        </el-form-item>

        <template v-if="customForm.type === 'REGEX'">
          <el-form-item label="匹配目标">
            <el-radio-group v-model="customForm.target">
              <el-radio value="COLUMN_NAME">字段名</el-radio>
              <el-radio value="COLUMN_COMMENT">字段注释</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="正则表达式" required>
            <el-input v-model="customForm.pattern" placeholder="如 ^f_" />
          </el-form-item>
          <el-form-item label="触发逻辑">
            <el-radio-group v-model="customForm.matchMeansViolation">
              <el-radio :value="true">匹配成功即违规</el-radio>
              <el-radio :value="false">不匹配即违规</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="替换建议(可选)">
            <el-input v-model="customForm.replacement" placeholder="正则替换表达式(留空不自动改名)" />
          </el-form-item>
        </template>

        <template v-else-if="customForm.type === 'NAME_TYPE_LINK'">
          <el-form-item label="触发后缀(逗号)">
            <el-input v-model="customForm.matchSuffixText" placeholder="如 _area, _length" />
          </el-form-item>
          <el-form-item label="触发前缀(逗号)">
            <el-input v-model="customForm.matchPrefixText" placeholder="可选" />
          </el-form-item>
          <el-form-item label="触发词元(逗号)">
            <el-input v-model="customForm.matchTokensText" placeholder="可选" />
          </el-form-item>
          <el-form-item label="排除后缀白名单">
            <el-input v-model="customForm.excludeSuffixText" placeholder="防误报,如 _desc, _unit, _code" />
          </el-form-item>
          <el-form-item label="禁止逻辑类型" required>
            <el-select v-model="customForm.forbiddenTypes" multiple style="width: 100%">
              <el-option v-for="t in LOGICAL_TYPES" :key="t" :label="t" :value="t" />
            </el-select>
          </el-form-item>
        </template>

        <template v-else>
          <el-form-item label="中文规范条文" required>
            <el-input v-model="customForm.aiInstruction" type="textarea" :rows="4"
              placeholder="直接写给大模型的规范条文,如:所有表示水文测站编码的字段统一命名为 station_code" />
          </el-form-item>
        </template>

        <el-form-item label="怎么改模板">
          <el-input v-model="customForm.suggestTemplate" placeholder="整改建议文案" />
        </el-form-item>
        <el-form-item label="为什么这么改">
          <el-input v-model="customForm.reasonTemplate" type="textarea" :rows="2" placeholder="风险与依据说明" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="customDialogVisible = false">取消</el-button>
        <el-button type="primary" @click="applyCustomRule">确定</el-button>
      </template>
    </el-dialog>

    <!-- 新建方案弹窗 -->
    <el-dialog v-model="newProfileVisible" title="新建规则方案(基于当前方案复制)" width="460px" destroy-on-close>
      <el-form label-width="90px">
        <el-form-item label="方案名称" required><el-input v-model="newProfileForm.name" /></el-form-item>
        <el-form-item label="方案说明"><el-input v-model="newProfileForm.description" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="newProfileVisible = false">取消</el-button>
        <el-button type="primary" @click="doCreateProfile">创建</el-button>
      </template>
    </el-dialog>

    <!-- 在线试跑沙箱抽屉 -->
    <el-drawer v-model="dryRunVisible" title="规则在线试跑沙箱(即时验证当前配置)" size="460px">
      <el-form label-width="90px" size="small">
        <el-form-item label="数据库方言">
          <el-select v-model="dryReq.dbType" style="width: 100%">
            <el-option v-for="t in ['MYSQL', 'POSTGRESQL', 'ORACLE', 'DM', 'SQLSERVER', 'KINGBASE', 'OCEANBASE', 'HIGHGO', 'DPA']"
              :key="t" :label="t" :value="t" />
          </el-select>
        </el-form-item>
        <el-form-item label="测试表名"><el-input v-model="dryReq.tableName" /></el-form-item>
        <el-form-item label="测试字段名" required><el-input v-model="dryReq.columnName" placeholder="如 userName / kehu_date / order" /></el-form-item>
        <el-form-item label="数据类型"><el-input v-model="dryReq.rawDataType" placeholder="如 varchar(64) / double / NUMBER(12,2)" /></el-form-item>
        <el-form-item label="字段注释"><el-input v-model="dryReq.columnComment" placeholder="如 客户签约日期" /></el-form-item>
        <el-form-item label="是否主键"><el-switch v-model="dryReq.isPrimaryKey" /></el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="dryRunning" @click="runDryTest">立即试跑</el-button>
        </el-form-item>
      </el-form>

      <div v-if="dryRes" class="fa-dry-result">
        <div><b>是否规范：</b>{{ dryRes.complianceStatus }} ({{ dryRes.severity }}) · 逻辑类型 {{ dryRes.logicalType }}</div>
        <div style="margin-top: 6px"><b>命中规则：</b>{{ dryRes.hitRules?.length ? dryRes.hitRules.map((h) => `${h.id}-${h.name}(${h.effectiveSeverity})`).join('; ') : '无' }}</div>
        <div style="margin-top: 6px"><b>建议新字段名：</b>{{ dryRes.suggestedName || '-' }}</div>
        <div style="margin-top: 6px"><b>怎么改：</b>{{ dryRes.changeAdvice }}</div>
        <div style="margin-top: 6px; white-space: pre-wrap"><b>为什么这么改：</b>{{ dryRes.reason }}</div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import { ElMessage } from '../utils/notify'
import { downloadFile } from '../utils/download'
import {
  listFieldAuditProfiles, getFieldAuditProfile, createFieldAuditProfile,
  updateFieldAuditProfile, deleteFieldAuditProfile, resetFieldAuditProfile,
  dryRunFieldAuditProfile, importFieldAuditProfile
} from '../api'

const router = useRouter()
const LOGICAL_TYPES = ['INT', 'DECIMAL', 'FLOAT', 'BOOL', 'STRING', 'TEXT', 'DATE', 'DATETIME', 'BINARY']

const profiles = ref([])
const currentId = ref(null)
const profile = ref(null)
const builtinRules = ref([])
const cfg = ref(null)
const profileForm = reactive({ name: '', description: '', isDefault: false })
const activeTab = ref('global')
const saving = ref(false)

const groupFilter = ref('')
const ruleSearch = ref('')

// 逗号文本绑定词典
const abbrText = ref('')
const industryText = ref('')
const ignoredTablesText = ref('')
const whiteFieldsText = ref('')
const whiteTableFieldsText = ref('')

const builtinEditVisible = ref(false)
const editingBuiltin = ref(null)
const builtinEditForm = reactive({ suggestTemplate: '', reasonTemplate: '', paramsJson: '{}' })

const customDialogVisible = ref(false)
const customEditIndex = ref(-1)
const customForm = reactive({
  id: '', name: '', type: 'REGEX', dimension: 'NAME', severity: 'WARN', enabled: true,
  target: 'COLUMN_NAME', pattern: '', matchMeansViolation: true, replacement: '',
  matchPrefixText: '', matchSuffixText: '', matchTokensText: '', excludeSuffixText: '',
  forbiddenTypes: [], aiInstruction: '', suggestTemplate: '', reasonTemplate: ''
})

const newProfileVisible = ref(false)
const newProfileForm = reactive({ name: '', description: '' })

const dryRunVisible = ref(false)
const dryRunning = ref(false)
const dryReq = reactive({ dbType: 'MYSQL', tableName: 'oms_order', columnName: 'userName', rawDataType: 'varchar(64)', columnComment: '用户名', isPrimaryKey: false })
const dryRes = ref(null)

const ruleGroups = computed(() => [...new Set(builtinRules.value.map((r) => r.group))])
const filteredBuiltinRules = computed(() => {
  const kw = ruleSearch.value.trim().toLowerCase()
  return builtinRules.value.filter((r) => {
    if (groupFilter.value && r.group !== groupFilter.value) return false
    if (kw && !r.id.toLowerCase().includes(kw) && !r.name.toLowerCase().includes(kw)) return false
    return true
  })
})

function dimLabel(d) { return { NAME: '字段命名', TYPE: '数据类型', COMMENT: '字段注释' }[d] || d }
function customTypeLabel(t) { return { REGEX: '正则匹配', NAME_TYPE_LINK: '命名×类型联动', AI_TEXT: 'AI 自然语言' }[t] || t }

function splitCsv(text) {
  return (text || '').split(/[,，\n]/).map((s) => s.trim()).filter(Boolean)
}

function hydrateDictTexts() {
  const d = cfg.value?.dicts || {}
  abbrText.value = (d.allowedAbbreviations || []).join(', ')
  industryText.value = (d.industryStandardFields || []).join(', ')
  ignoredTablesText.value = (d.ignoredTables || []).join(', ')
  whiteFieldsText.value = (d.whitelistedFields || []).join(', ')
  whiteTableFieldsText.value = (d.whitelistedTableFields || []).join(', ')
}

function flushDictTexts() {
  if (!cfg.value) return
  cfg.value.dicts.allowedAbbreviations = splitCsv(abbrText.value)
  cfg.value.dicts.industryStandardFields = splitCsv(industryText.value)
  cfg.value.dicts.ignoredTables = splitCsv(ignoredTablesText.value)
  cfg.value.dicts.whitelistedFields = splitCsv(whiteFieldsText.value)
  cfg.value.dicts.whitelistedTableFields = splitCsv(whiteTableFieldsText.value)
}

function applyAuditPreset(preset) {
  if (preset === 'MODERN') {
    cfg.value.dicts.auditCreateField = 'created_at'
    cfg.value.dicts.auditUpdateField = 'updated_at'
    cfg.value.dicts.auditDeleteField = 'is_deleted'
  } else if (preset === 'ALIBABA') {
    cfg.value.dicts.auditCreateField = 'gmt_create'
    cfg.value.dicts.auditUpdateField = 'gmt_modified'
    cfg.value.dicts.auditDeleteField = 'is_deleted'
  } else if (preset === 'GOV_CLASSIC') {
    cfg.value.dicts.auditCreateField = 'create_time'
    cfg.value.dicts.auditUpdateField = 'update_time'
    cfg.value.dicts.auditDeleteField = 'del_flag'
  }
}

async function loadList() {
  profiles.value = await listFieldAuditProfiles()
  if (!currentId.value || !profiles.value.some((p) => p.id === currentId.value)) {
    const def = profiles.value.find((p) => p.isDefault) || profiles.value[0]
    currentId.value = def?.id || null
  }
  if (currentId.value) await loadDetail()
}

async function loadDetail() {
  if (!currentId.value) return
  const res = await getFieldAuditProfile(currentId.value)
  profile.value = res.profile
  builtinRules.value = res.builtinRules || []
  cfg.value = JSON.parse(JSON.stringify(res.profile.config))
  profileForm.name = res.profile.name
  profileForm.description = res.profile.description || ''
  profileForm.isDefault = !!res.profile.isDefault
  hydrateDictTexts()
}

function ensureOverride(ruleId) {
  if (!cfg.value.builtinOverrides) cfg.value.builtinOverrides = {}
  if (!cfg.value.builtinOverrides[ruleId]) {
    cfg.value.builtinOverrides[ruleId] = { enabled: null, severity: null, params: {}, suggestTemplate: null, reasonTemplate: null }
  }
  return cfg.value.builtinOverrides[ruleId]
}

function setBuiltinField(row, field, val) {
  row[field] = val
  row.customized = true
  ensureOverride(row.id)[field] = val
}

function openEditBuiltin(row) {
  editingBuiltin.value = row
  builtinEditForm.suggestTemplate = row.suggestTemplate || ''
  builtinEditForm.reasonTemplate = row.reasonTemplate || ''
  builtinEditForm.paramsJson = JSON.stringify(row.params || {}, null, 2)
  builtinEditVisible.value = true
}

function applyBuiltinEdit() {
  const row = editingBuiltin.value
  let parsedParams = {}
  if (Object.keys(row.defaultParams || {}).length) {
    try {
      parsedParams = JSON.parse(builtinEditForm.paramsJson || '{}')
    } catch (e) {
      ElMessage.error('规则参数 JSON 格式错误: ' + e.message)
      return
    }
  }
  const ov = ensureOverride(row.id)
  ov.suggestTemplate = builtinEditForm.suggestTemplate
  ov.reasonTemplate = builtinEditForm.reasonTemplate
  ov.params = parsedParams
  row.suggestTemplate = builtinEditForm.suggestTemplate
  row.reasonTemplate = builtinEditForm.reasonTemplate
  row.params = parsedParams
  row.customized = true
  builtinEditVisible.value = false
}

function openCustomDialog(row, idx = -1) {
  customEditIndex.value = idx
  if (row) {
    Object.assign(customForm, {
      id: row.id || '', name: row.name || '', type: row.type || 'REGEX',
      dimension: row.dimension || 'NAME', severity: row.severity || 'WARN', enabled: row.enabled !== false,
      target: row.target || 'COLUMN_NAME', pattern: row.pattern || '', matchMeansViolation: row.matchMeansViolation !== false,
      replacement: row.replacement || '',
      matchPrefixText: (row.matchPrefix || []).join(', '),
      matchSuffixText: (row.matchSuffix || []).join(', '),
      matchTokensText: (row.matchTokens || []).join(', '),
      excludeSuffixText: (row.excludeSuffix || []).join(', '),
      forbiddenTypes: [...(row.forbiddenTypes || [])],
      aiInstruction: row.aiInstruction || '',
      suggestTemplate: row.suggestTemplate || '',
      reasonTemplate: row.reasonTemplate || ''
    })
  } else {
    Object.assign(customForm, {
      id: '', name: '', type: 'REGEX', dimension: 'NAME', severity: 'WARN', enabled: true,
      target: 'COLUMN_NAME', pattern: '', matchMeansViolation: true, replacement: '',
      matchPrefixText: '', matchSuffixText: '', matchTokensText: '', excludeSuffixText: '',
      forbiddenTypes: [], aiInstruction: '', suggestTemplate: '', reasonTemplate: ''
    })
  }
  customDialogVisible.value = true
}

function applyCustomRule() {
  if (!customForm.name.trim()) {
    ElMessage.warning('请填写规则名称')
    return
  }
  const item = {
    id: customForm.id,
    name: customForm.name.trim(),
    type: customForm.type,
    dimension: customForm.dimension,
    severity: customForm.severity,
    enabled: customForm.enabled,
    target: customForm.target,
    pattern: customForm.pattern || null,
    matchMeansViolation: customForm.matchMeansViolation,
    replacement: customForm.replacement || null,
    matchPrefix: splitCsv(customForm.matchPrefixText),
    matchSuffix: splitCsv(customForm.matchSuffixText),
    matchTokens: splitCsv(customForm.matchTokensText),
    excludeSuffix: splitCsv(customForm.excludeSuffixText),
    forbiddenTypes: customForm.forbiddenTypes,
    aiInstruction: customForm.aiInstruction || null,
    suggestTemplate: customForm.suggestTemplate || '',
    reasonTemplate: customForm.reasonTemplate || ''
  }
  if (customEditIndex.value >= 0) {
    cfg.value.customRules[customEditIndex.value] = item
  } else {
    cfg.value.customRules.push(item)
  }
  customDialogVisible.value = false
}

async function saveProfile() {
  flushDictTexts()
  saving.value = true
  try {
    const res = await updateFieldAuditProfile(currentId.value, {
      name: profileForm.name,
      description: profileForm.description,
      isDefault: profileForm.isDefault,
      config: cfg.value
    })
    profile.value = res.profile
    builtinRules.value = res.builtinRules || []
    cfg.value = JSON.parse(JSON.stringify(res.profile.config))
    hydrateDictTexts()
    await listFieldAuditProfiles().then((list) => { profiles.value = list })
    ElMessage.success('规则方案已保存')
  } finally {
    saving.value = false
  }
}

async function resetSingleRule(ruleId) {
  const res = await resetFieldAuditProfile(currentId.value, ruleId)
  profile.value = res.profile
  builtinRules.value = res.builtinRules || []
  cfg.value = JSON.parse(JSON.stringify(res.profile.config))
  ElMessage.success(`规则 ${ruleId} 已恢复默认`)
}

async function resetAll() {
  await ElMessageBox.confirm('确认将该方案全部配置恢复为系统内置默认吗?', '恢复默认', { type: 'warning' })
  const res = await resetFieldAuditProfile(currentId.value)
  profile.value = res.profile
  builtinRules.value = res.builtinRules || []
  cfg.value = JSON.parse(JSON.stringify(res.profile.config))
  hydrateDictTexts()
  ElMessage.success('已恢复为内置默认规则')
}

function openNewProfile() {
  newProfileForm.name = `${profileForm.name} - 副本`
  newProfileForm.description = profileForm.description
  newProfileVisible.value = true
}

async function doCreateProfile() {
  flushDictTexts()
  const res = await createFieldAuditProfile({
    name: newProfileForm.name,
    description: newProfileForm.description,
    isDefault: false,
    config: cfg.value
  })
  newProfileVisible.value = false
  currentId.value = res.profile.id
  await loadList()
  ElMessage.success('新规则方案已创建')
}

async function removeCurrent() {
  await ElMessageBox.confirm(`确认删除方案「${profile.value.name}」?`, '删除方案', { type: 'warning' })
  await deleteFieldAuditProfile(currentId.value)
  currentId.value = null
  await loadList()
  ElMessage.success('方案已删除')
}

function exportProfileJson() {
  downloadFile(`/api/field-audit-profiles/${currentId.value}/export`)
}

async function onImportJson(file) {
  const res = await importFieldAuditProfile(file.raw)
  currentId.value = res.profile.id
  await loadList()
  ElMessage.success(`已导入规则方案「${res.profile.name}」`)
}

async function runDryTest() {
  flushDictTexts()
  dryRunning.value = true
  try {
    dryRes.value = await dryRunFieldAuditProfile(currentId.value, { ...dryReq, config: cfg.value })
  } finally {
    dryRunning.value = false
  }
}

onMounted(loadList)
</script>

<style scoped>
.fa-dry-result {
  margin-top: 14px;
  padding: 12px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  font-size: 13px;
  line-height: 1.6;
}
</style>
