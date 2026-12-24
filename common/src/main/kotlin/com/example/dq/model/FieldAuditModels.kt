package com.example.dq.model

import java.time.LocalDateTime

// ==================== 规则方案与配置模型 ====================

/** 校验口径模式:纯命名模式(仅命名维度计入不规范) / 命名+类型严格模式 */
enum class FieldAuditMode {
    PURE_NAMING,
    STRICT,
}

/** 辅助维度(类型/注释)在非严格模式下的处理方式 */
enum class FieldAuditSubMode {
    OFF,
    INFO_ONLY,
    ENFORCE,
}

/** 字段命名检查阶段(Stage 2b)的 AI 触发策略 */
enum class FieldNamingAiMode {
    /** 全表精扫(默认推荐) */
    FULL,
    /** 仅对疑点字段按表增强(省 Token) */
    SUSPECT,
    /** 关闭命名 AI(纯规则) */
    OFF,
}

/** 规则严重级别 */
enum class FieldRuleSeverity(val label: String, val rank: Int) {
    OK("正常", 0),
    EXEMPT("豁免", 0),
    INFO("优化提示", 1),
    WARN("建议优化", 2),
    ERROR("必须修改", 3),
}

/** 规则归属维度 */
enum class FieldRuleDimension(val label: String) {
    NAME("字段命名"),
    TYPE("数据类型"),
    COMMENT("字段注释"),
}

/** 自定义规则类型 */
enum class CustomRuleType(val label: String) {
    /** 正则匹配型(作用于字段名或注释) */
    REGEX("正则匹配"),
    /** 命名×类型联动型(黑名单优先) */
    NAME_TYPE_LINK("命名×类型联动"),
    /** AI 自然语言条文型(注入 Stage 2b Prompt) */
    AI_TEXT("AI 自然语言条文"),
}

/** 单条内置规则的用户覆盖配置(null 字段表示沿用内置默认) */
data class BuiltinRuleOverride(
    val enabled: Boolean? = null,
    val severity: String? = null,
    val params: Map<String, Any?> = emptyMap(),
    val suggestTemplate: String? = null,
    val reasonTemplate: String? = null,
)

/** 用户自定义规则(编号 U01 起,零代码配置) */
data class CustomFieldRule(
    val id: String = "",
    val name: String = "",
    val type: CustomRuleType = CustomRuleType.REGEX,
    val dimension: FieldRuleDimension = FieldRuleDimension.NAME,
    val severity: FieldRuleSeverity = FieldRuleSeverity.WARN,
    val enabled: Boolean = true,
    /** REGEX: 目标 COLUMN_NAME / COLUMN_COMMENT */
    val target: String = "COLUMN_NAME",
    /** REGEX: 正则表达式 */
    val pattern: String? = null,
    /** REGEX: true=命中即违规(默认), false=未命中即违规 */
    val matchMeansViolation: Boolean = true,
    /** REGEX: 替换表达式(可选,用于生成建议字段名) */
    val replacement: String? = null,
    /** NAME_TYPE_LINK: 触发前缀/后缀/词元 */
    val matchPrefix: List<String> = emptyList(),
    val matchSuffix: List<String> = emptyList(),
    val matchTokens: List<String> = emptyList(),
    /** NAME_TYPE_LINK: 排除后缀白名单 */
    val excludeSuffix: List<String> = emptyList(),
    /** NAME_TYPE_LINK: 禁止逻辑类型黑名单(INT/DECIMAL/FLOAT/BOOL/STRING/TEXT/DATE/DATETIME/BINARY) */
    val forbiddenTypes: List<String> = emptyList(),
    /** AI_TEXT: 交给大模型的自然语言规范条文 */
    val aiInstruction: String? = null,
    /** 怎么改建议模板 */
    val suggestTemplate: String = "",
    /** 为什么这么改依据说明 */
    val reasonTemplate: String = "",
)

/** 词典、公共字段模板与白名单配置 */
data class FieldAuditDicts(
    /** 公共审计字段模板名:MODERN / ALIBABA / GOV_CLASSIC / CUSTOM */
    val auditTemplate: String = "MODERN",
    /** 期望的公共审计字段(创建时间/更新时间/逻辑删除) */
    val auditCreateField: String = "created_at",
    val auditUpdateField: String = "updated_at",
    val auditDeleteField: String = "is_deleted",
    /** 行业通用缩写白名单(不触发 A02/R19) */
    val allowedAbbreviations: List<String> = emptyList(),
    /** 行业国标/行标白名单字段(待定预留扩展位,如水利 SL 323) */
    val industryStandardFields: List<String> = emptyList(),
    /** 同义词组(供 C02 跨表一致性检测,每组第一个为推荐词) */
    val synonymGroups: List<List<String>> = emptyList(),
    /** 全局忽略系统/框架表(支持 * 后缀通配) */
    val ignoredTables: List<String> = emptyList(),
    /** 全局豁免字段名(忽略大小写) */
    val whitelistedFields: List<String> = emptyList(),
    /** 表级豁免字段(格式 table.column,忽略大小写) */
    val whitelistedTableFields: List<String> = emptyList(),
)

/** AI Prompt 模板微调(为空则使用系统内置模板) */
data class FieldAuditPromptOverrides(
    /** Stage 1 分类复核附加要求/系统提示词覆盖(必须保留占位或作为附加指令) */
    val categoryExtraPrompt: String? = null,
    /** Stage 2b 字段命名审查附加要求 */
    val namingExtraPrompt: String? = null,
)

/** 规则方案完整配置体(序列化为 field_audit_profile.config_json 及任务快照 rules_snapshot_json) */
data class FieldAuditProfileConfig(
    val auditMode: FieldAuditMode = FieldAuditMode.PURE_NAMING,
    val typeRuleMode: FieldAuditSubMode = FieldAuditSubMode.INFO_ONLY,
    val commentRuleMode: FieldAuditSubMode = FieldAuditSubMode.INFO_ONLY,
    val pureTypeRulesEnabled: Boolean = true,
    val namingAiMode: FieldNamingAiMode = FieldNamingAiMode.FULL,
    /** 命名风格覆盖:AUTO(随方言) / LOWER_SNAKE / UPPER_SNAKE */
    val namingStyle: String = "AUTO",
    /** 前置跳过分类值(导入阶段直接忽略,默认 ["无价值"]) */
    val skipCategories: List<String> = listOf("无价值"),
    /** 内置规则覆盖(key = 规则编号 R01/R02/.../T01/C01/A01) */
    val builtinOverrides: Map<String, BuiltinRuleOverride> = emptyMap(),
    /** 用户新增自定义规则 */
    val customRules: List<CustomFieldRule> = emptyList(),
    /** 词典与白名单 */
    val dicts: FieldAuditDicts = FieldAuditDicts(),
    /** Prompt 模板微调 */
    val prompts: FieldAuditPromptOverrides = FieldAuditPromptOverrides(),
)

/** 规则方案实体 */
data class FieldAuditProfile(
    val id: Long,
    val name: String,
    val description: String?,
    val isBuiltin: Boolean,
    val isDefault: Boolean,
    val config: FieldAuditProfileConfig,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
)

/** 前端规则管理页展示的单条内置规则完整视图(合并默认定义 + 用户覆盖) */
data class BuiltinRuleEffectiveView(
    val id: String,
    val name: String,
    val group: String,
    val stage: String,
    val dimension: FieldRuleDimension,
    val enabled: Boolean,
    val defaultEnabled: Boolean,
    val severity: FieldRuleSeverity,
    val defaultSeverity: FieldRuleSeverity,
    val params: Map<String, Any?>,
    val defaultParams: Map<String, Any?>,
    val suggestTemplate: String,
    val defaultSuggestTemplate: String,
    val reasonTemplate: String,
    val defaultReasonTemplate: String,
    val customized: Boolean,
)

/** 规则方案详情响应(附带合并后的全部内置规则视图) */
data class FieldAuditProfileDetail(
    val profile: FieldAuditProfile,
    val builtinRules: List<BuiltinRuleEffectiveView>,
)

/** 新建/更新规则方案请求 */
data class FieldAuditProfileRequest(
    val name: String = "",
    val description: String? = null,
    val isDefault: Boolean = false,
    val config: FieldAuditProfileConfig = FieldAuditProfileConfig(),
)

/** 规则在线试跑请求 */
data class FieldAuditDryRunRequest(
    val dbType: String = "MYSQL",
    val tableName: String = "demo_table",
    val columnName: String = "",
    val rawDataType: String = "varchar(64)",
    val columnComment: String? = null,
    val isPrimaryKey: Boolean = false,
    /** 可选传入未保存的临时配置进行试跑 */
    val config: FieldAuditProfileConfig? = null,
)

/** 单条命中规则记录 */
data class FieldHitRule(
    val id: String,
    val name: String,
    val dimension: String,
    val severity: String,
    val effectiveSeverity: String,
    val source: String, // RULE / AI / CUSTOM
)

/** 规则在线试跑结果 */
data class FieldAuditDryRunResult(
    val complianceStatus: String,
    val severity: String,
    val logicalType: String,
    val hitRules: List<FieldHitRule>,
    val suggestedName: String?,
    val changeAdvice: String,
    val reason: String,
)

// ==================== 任务、分类与字段明细模型 ====================

/** 导入 Excel 中「复核后分类」Sheet 的单条分类定义 */
data class FieldAuditCategoryDef(
    val value: String = "",
    val description: String = "",
)

/** 候选数据源摘要(同 IP 命中多源时供前端下拉消歧) */
data class CandidateDatasource(
    val id: Long,
    val name: String,
    val dbType: String,
    val host: String,
    val port: Int,
    val database: String,
)

/** 任务主记录 */
data class FieldAuditJob(
    val id: Long,
    val name: String,
    val sourceFileName: String,
    val sourceFileRelPath: String?,
    val profileId: Long?,
    val profileName: String,
    val categories: List<FieldAuditCategoryDef>,
    val status: String,
    val stage: String?,
    val rawRowCount: Int,
    val skippedNoValueCount: Int,
    val totalTables: Int,
    val doneTables: Int,
    val dsMatchedTables: Int,
    val dsMissingTables: Int,
    val catAccurateCount: Int,
    val catInaccurateCount: Int,
    val catErrorCount: Int,
    val totalFields: Int,
    val compliantFields: Int,
    val errorFields: Int,
    val warnFields: Int,
    val exemptFields: Int,
    val errorMessage: String?,
    val createdAt: LocalDateTime,
    val startedAt: LocalDateTime?,
    val finishedAt: LocalDateTime?,
    /** 任务来源:EXCEL=双 Sheet 清单导入(默认), MANUAL=手动选择数据源/库/表 */
    val sourceType: String = "EXCEL",
) {
    /** 分类准确率(0~100) */
    val categoryAccuracyRate: Double
        get() {
            val denom = catAccurateCount + catInaccurateCount
            return if (denom == 0) 0.0 else Math.round(catAccurateCount * 1000.0 / denom) / 10.0
        }

    /** 底线合规率(无 ERROR / 参与检测字段数, 0~100) */
    val baselineComplianceRate: Double
        get() {
            val active = totalFields - exemptFields
            return if (active <= 0) 100.0 else Math.round((active - errorFields) * 1000.0 / active) / 10.0
        }

    /** 完全合规率(规范字段数 / 参与检测字段数, 0~100) */
    val fullComplianceRate: Double
        get() {
            val active = totalFields - exemptFields
            return if (active <= 0) 100.0 else Math.round(compliantFields * 1000.0 / active) / 10.0
        }
}

/** 后台任务中心活跃任务摘要 */
data class FieldAuditActiveView(
    val id: Long,
    val name: String,
    val status: String,
    val stage: String?,
    val doneTables: Int,
    val totalTables: Int,
    val catAccurateCount: Int,
    val catInaccurateCount: Int,
    val startedAt: LocalDateTime?,
    val sourceType: String = "EXCEL",
)

/** 清单表级明细 */
data class FieldAuditTableItem(
    val id: Long,
    val jobId: Long,
    val rowOrder: Int,
    val sourceRowNo: String?,
    val systemName: String,
    val dbIp: String,
    val dbSchemaRaw: String,
    val tableEnName: String,
    val tableCnName: String?,
    val tableRowCountRaw: String?,
    val tableColCountRaw: String?,
    val initCategory: String?,
    val reviewCategory: String,
    val extraCols: Map<String, String> = emptyMap(),
    val datasourceId: Long?,
    val datasourceName: String?,
    val dbType: String?,
    val resolvedDb: String?,
    val resolvedSchema: String?,
    val actualTableName: String?,
    val dbTableComment: String?,
    val matchStatus: String,
    val matchError: String?,
    val candidateDatasources: List<CandidateDatasource> = emptyList(),
    val categoryResult: String,
    val suggestedCategory: String?,
    val categoryReason: String?,
    val columnsSummary: String?,
    val catReviewStatus: String,
    val catReviewRemark: String?,
    val namingStatus: String,
    val namingError: String?,
    val fieldTotal: Int,
    val fieldCompliant: Int,
    val fieldError: Int,
    val fieldWarn: Int,
    val fieldExempt: Int,
)

/** 全量字段明细 */
data class FieldAuditFieldItem(
    val id: Long,
    val jobId: Long,
    val tableItemId: Long,
    val ordinalPosition: Int,
    val sourceRowNo: String?,
    val systemName: String,
    val dbIp: String,
    val dbSchemaRaw: String,
    val reviewCategory: String,
    val tableEnName: String,
    val tableCnName: String?,
    val columnName: String,
    val rawDataType: String?,
    val logicalType: String?,
    val colLength: Int?,
    val colPrecision: Int?,
    val colScale: Int?,
    val isPrimaryKey: Boolean,
    val columnComment: String?,
    val complianceStatus: String,
    val severity: String,
    val detectSource: String,
    val hitRules: List<FieldHitRule>,
    val hitRuleCodes: String?,
    val suggestedName: String?,
    val changeAdvice: String?,
    val reason: String?,
    val reviewStatus: String,
    val reviewRemark: String?,
    /** 字段注释为空时 AI 给出的注释候选(仅作参考,可人工修改) */
    val suggestedComment: String? = null,
)

/** 跨表一致性问题 */
data class FieldAuditConsistencyItem(
    val id: Long,
    val jobId: Long,
    val systemName: String,
    val dbIp: String,
    val dbSchemaRaw: String,
    val ruleId: String,
    val ruleName: String,
    val severity: String,
    val conceptOrColumn: String,
    val tableCount: Int,
    val tables: List<String>,
    val detailText: String,
    val suggestion: String,
    val reason: String,
)

/** 按系统维度的概览统计 */
data class SystemAuditStat(
    val systemName: String,
    val totalTables: Int,
    val catAccurate: Int,
    val catInaccurate: Int,
    val totalFields: Int,
    val compliantFields: Int,
    val errorFields: Int,
    val warnFields: Int,
    val exemptFields: Int,
)

/** 规则命中 TOP 榜 */
data class RuleHitStat(
    val ruleId: String,
    val ruleName: String,
    val severity: String,
    val count: Int,
)

/** 缺失数据源的 IP 汇总(导入预检向导展示) */
data class MissingIpSummary(
    val dbIp: String,
    val tableCount: Int,
    val schemas: List<String>,
)

/** 任务详情综合响应 */
data class FieldAuditJobDetail(
    val job: FieldAuditJob,
    val rulesSnapshot: FieldAuditProfileConfig,
    val systemStats: List<SystemAuditStat>,
    val ruleTopStats: List<RuleHitStat>,
    val missingIps: List<MissingIpSummary>,
    val ambiguousTables: List<FieldAuditTableItem>,
    val consistencyCount: Int,
)

/** 页面 1(分类不准表清单)筛选条件 */
data class CategoryIssueFilter(
    val systemName: String? = null,
    val dbIp: String? = null,
    val dbSchema: String? = null,
    val reviewCategory: List<String> = emptyList(),
    val suggestedCategory: List<String> = emptyList(),
    val catReviewStatus: String? = null,
    val keyword: String? = null,
    val sortBy: String? = null,
    val sortDir: String? = null,
    val page: Int = 1,
    val size: Int = 50,
)

/** 页面 1 下拉可选项 */
data class CategoryIssueFacets(
    val systems: List<String>,
    val dbIps: List<String>,
    val dbSchemas: List<String>,
    val reviewCategories: List<String>,
    val suggestedCategories: List<String>,
)

/** 页面 1 分页结果 */
data class CategoryIssuePage(
    val total: Long,
    val items: List<FieldAuditTableItem>,
    val facets: CategoryIssueFacets,
)

/** 页面 2(全量字段明细)筛选条件 */
data class FieldItemFilter(
    val systemName: String? = null,
    val dbIp: String? = null,
    val dbSchema: String? = null,
    val reviewCategory: List<String> = emptyList(),
    val tableName: String? = null,
    val complianceStatus: String? = null,
    val severity: String? = null,
    val ruleCodes: List<String> = emptyList(),
    val detectSource: String? = null,
    val reviewStatus: String? = null,
    val keyword: String? = null,
    val sortBy: String? = null,
    val sortDir: String? = null,
    val page: Int = 1,
    val size: Int = 50,
)

/** 页面 2 下拉可选项 */
data class FieldItemFacets(
    val systems: List<String>,
    val dbIps: List<String>,
    val dbSchemas: List<String>,
    val reviewCategories: List<String>,
    val tableNames: List<String>,
    val ruleCodes: List<String>,
)

/** 页面 2 分页结果 */
data class FieldItemPage(
    val total: Long,
    val items: List<FieldAuditFieldItem>,
    val facets: FieldItemFacets,
)

/** 手工绑定数据源请求 */
data class DatasourceBindingItem(
    val tableItemId: Long = 0,
    val datasourceId: Long = 0,
)

data class DatasourceBindingsRequest(
    val bindings: List<DatasourceBindingItem> = emptyList(),
)

/** 手动选择待检表:库/schema 粒度引用 */
data class FieldAuditSchemaRef(
    val datasourceId: Long = 0,
    val db: String? = null,
    val schema: String = "",
)

/** 手动选择待检表:表粒度引用 */
data class FieldAuditTableRef(
    val datasourceId: Long = 0,
    val db: String? = null,
    val schema: String = "",
    val table: String = "",
)

/**
 * 手动选择待检表创建任务请求。
 * scope: DATASOURCE=整个数据源(用 datasourceIds) / SCHEMA=指定库/schema(用 schemas) / TABLE=指定表(用 tables)。
 */
data class FieldAuditManualRequest(
    val name: String? = null,
    val profileId: Long? = null,
    val scope: String = "TABLE",
    val datasourceIds: List<Long> = emptyList(),
    val schemas: List<FieldAuditSchemaRef> = emptyList(),
    val tables: List<FieldAuditTableRef> = emptyList(),
)

/** 字段规范检查默认数据源设置(全局单条,一个数据源的某个库/schema) */
data class FieldAuditDefaultSourceSetting(
    val datasourceId: Long = 0,
    val db: String? = null,
    val schema: String = "",
    val updatedAt: LocalDateTime? = null,
)

/** 默认数据源设置视图(带数据源实时名称/类型;exists=false 表示原数据源已被删除) */
data class FieldAuditDefaultSourceView(
    val datasourceId: Long,
    val datasourceName: String? = null,
    val dbType: String? = null,
    val db: String? = null,
    val schema: String,
    val exists: Boolean = true,
    val updatedAt: LocalDateTime? = null,
)

/** 默认数据源设置查询响应(未设置时 configured=false,source 为空) */
data class FieldAuditDefaultSourceState(
    val configured: Boolean = false,
    val source: FieldAuditDefaultSourceView? = null,
)

/** 保存默认数据源设置请求(选择器给出的数据源 + 库/schema,一次只能一个) */
data class FieldAuditDefaultSourceRequest(
    val datasourceId: Long = 0,
    val db: String? = null,
    val schema: String = "",
)

/** 人工复核/改判分类请求 */
data class CategoryReviewRequest(
    /** ACCEPTED(同意调整) / KEPT_ORIGINAL(维持原分类并改判为「准」) / PENDING */
    val reviewStatus: String = "ACCEPTED",
    val suggestedCategory: String? = null,
    val remark: String? = null,
    /** 改判为维持原分类(准)时,是否立即补跑该表的字段命名规范检查 */
    val rerunNaming: Boolean = false,
)

/** 人工复核字段请求 */
data class FieldReviewRequest(
    /** ACCEPTED(采纳) / MODIFIED(手工修改) / EXEMPTED(标记豁免) / PENDING */
    val reviewStatus: String = "ACCEPTED",
    val suggestedName: String? = null,
    val changeAdvice: String? = null,
    /** 建议字段注释候选;null=保持原值,空串=清空 */
    val suggestedComment: String? = null,
    val remark: String? = null,
    /** 标记豁免时是否同步沉淀到当前规则方案的白名单 */
    val addToWhitelist: Boolean = false,
    /** true=全局字段白名单, false=表级(table.column)白名单 */
    val whitelistGlobal: Boolean = false,
)

/** 批量删除任务请求/结果 */
data class FieldAuditDeleteRequest(
    val ids: List<Long> = emptyList(),
)

data class FieldAuditDeleteResult(
    val deleted: List<Long>,
    val skipped: List<Long>,
)
