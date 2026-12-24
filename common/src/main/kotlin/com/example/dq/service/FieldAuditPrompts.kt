package com.example.dq.service

import com.example.dq.model.*
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/**
 * 表分类复核(Stage 1)与字段命名语义审查(Stage 2b)的 Prompt 组装与防幻觉响应解析(纯函数,便于单测)。
 */
object FieldAuditPrompts {

    private val mapper = jacksonObjectMapper()

    /** Stage 1 分类复核结构化解析结果 */
    data class CategoryJudgment(
        val judgment: String, // 准 / 不准
        val suggestedCategory: String?,
        val reason: String,
    )

    /** Stage 2b 单字段 AI 审查解析结果 */
    data class FieldAiSuggestion(
        val columnName: String,
        val aiRules: List<String>,
        val suggestedName: String?,
        val suggestedType: String?,
        val suggestedComment: String?,
        val changeSummary: String?,
        val reason: String?,
    )

    // ==================== Stage 1: 复核后分类准确性判断 ====================

    /** 构造 Stage 1 系统提示词:动态注入「复核后分类」Sheet 的全部(分类值, 说明) */
    fun buildCategorySystemPrompt(
        categories: List<FieldAuditCategoryDef>,
        extraPrompt: String? = null,
    ): String {
        val sb = StringBuilder()
        sb.append("你是资深数据治理与数据库架构专家。请严格依据下方给定的「复核后分类」标准说明,判断目标数据表当前的「复核后分类」是否准确。\n\n")
        sb.append("【复核后分类标准说明】\n")
        for (c in categories) {
            sb.append("- 分类值「").append(c.value).append("」: ").append(c.description).append('\n')
        }
        sb.append("\n【输出铁律】\n")
        sb.append("1. 只输出合法 JSON 对象,禁止输出 Markdown 代码块标记或任何多余解释文字。\n")
        sb.append("2. judgment 字段只能是 \"准\" 或 \"不准\" 二选一。\n")
        sb.append("3. 当 judgment 为 \"不准\" 时,suggested_category 必填,必须从上述合法分类值(")
            .append(categories.joinToString("/") { it.value })
            .append(")中选择一个,且不能等于原复核后分类。\n")
        sb.append("4. 当 judgment 为 \"准\" 时,suggested_category 设为 null。\n")
        sb.append("5. reason 用简洁中文说明判定依据(指出表结构特征如何对应分类说明)。\n")
        if (!extraPrompt.isNullOrBlank()) {
            sb.append("\n【用户附加判定要求】\n").append(extraPrompt.trim()).append('\n')
        }
        sb.append("\n输出 JSON 格式示例:\n")
        sb.append("""{"judgment":"不准","suggested_category":"A","reason":"该表包含测站基础属性字段,符合 A 类定义而非 C 类"}""")
        return sb.toString()
    }

    /** 构造 Stage 1 用户提示词:表元信息 + 全量字段结构(最多 80 列) */
    fun buildCategoryUserPrompt(
        table: FieldAuditTableItem,
        columns: List<ColumnMeta>,
        retryHint: String? = null,
    ): String {
        val sb = StringBuilder()
        sb.append("请复核以下数据表的分类是否准确:\n")
        sb.append("- 所属系统: ").append(table.systemName).append('\n')
        sb.append("- 数据库模式: ").append(table.dbSchemaRaw).append('\n')
        sb.append("- 表名: ").append(table.tableEnName).append('\n')
        val cn = table.tableCnName?.takeIf { it.isNotBlank() } ?: table.dbTableComment?.takeIf { it.isNotBlank() }
        if (cn != null) sb.append("- 表中文名/表注释: ").append(cn).append('\n')
        if (!table.tableRowCountRaw.isNullOrBlank()) sb.append("- 表数据量: ").append(table.tableRowCountRaw).append('\n')
        if (!table.initCategory.isNullOrBlank()) sb.append("- 初步分类: ").append(table.initCategory).append('\n')
        sb.append("- 当前待复核的「复核后分类」: ").append(table.reviewCategory).append('\n')
        sb.append("- 表字段清单(共 ").append(columns.size).append(" 列):\n")
        val limit = minOf(columns.size, 80)
        for (i in 0 until limit) {
            val c = columns[i]
            sb.append("  ").append(i + 1).append(". ").append(c.name)
            if (!c.displayType.isNullOrBlank()) sb.append(" (").append(c.displayType).append(')')
            if (!c.comment.isNullOrBlank()) sb.append(" — ").append(c.comment.take(80))
            sb.append('\n')
        }
        if (columns.size > limit) {
            sb.append("  ...(其余 ").append(columns.size - limit).append(" 列省略)\n")
        }
        if (!retryHint.isNullOrBlank()) {
            sb.append("\n[上次输出纠错提示] ").append(retryHint).append('\n')
        }
        return sb.toString()
    }

    /** 严格解析并校验 Stage 1 分类复核 JSON(不合规则抛 IllegalArgumentException 触发重试) */
    fun parseCategoryResponse(
        raw: String,
        currentCategory: String,
        validCategories: Set<String>,
    ): CategoryJudgment {
        val jsonText = extractJsonObject(raw)
            ?: throw IllegalArgumentException("模型未返回合法 JSON 对象")
        val node = try {
            mapper.readTree(jsonText)
        } catch (e: Exception) {
            throw IllegalArgumentException("JSON 解析失败: ${e.message}")
        }
        val judgment = node.path("judgment").asText("").trim()
        if (judgment != "准" && judgment != "不准") {
            throw IllegalArgumentException("judgment 必须是「准」或「不准」,实际为: $judgment")
        }
        val reason = node.path("reason").asText("").trim().ifEmpty {
            if (judgment == "准") "表结构与当前分类说明一致" else "表结构与当前分类说明不符"
        }
        if (judgment == "准") {
            return CategoryJudgment("准", null, reason)
        }
        val suggested = node.path("suggested_category").takeIf { !it.isNull }?.asText("")?.trim().orEmpty()
        if (suggested.isEmpty() || suggested !in validCategories) {
            throw IllegalArgumentException("判为不准时建议分类「$suggested」不在合法分类集合(${validCategories.joinToString("/")})中")
        }
        if (suggested == currentCategory.trim()) {
            throw IllegalArgumentException("判为不准时建议分类不能等于原分类「$currentCategory」")
        }
        return CategoryJudgment("不准", suggested, reason)
    }

    // ==================== Stage 2b: 字段命名语义审查 ====================

    /** 构造 Stage 2b 系统提示词(注入 AI 语义规则、白名单缩写、公共审计模板与用户自定义 AI 条文) */
    fun buildNamingSystemPrompt(
        config: FieldAuditProfileConfig,
        dbType: DbType?,
    ): String {
        val styleLabel = if (FieldAuditRuleEngine.allowsUpperSnake(dbType, config.namingStyle)) {
            "小写蛇形(lower_snake_case)或全大写蛇形(UPPER_SNAKE_CASE),禁止驼峰混写"
        } else {
            "全小写蛇形(lower_snake_case)"
        }
        val aiRules = FieldAuditRuleEngine.effectiveRules(config).filter { it.stage == "AI" && it.enabled }
        val customAiRules = config.customRules.filter { it.enabled && it.type == CustomRuleType.AI_TEXT }

        val sb = StringBuilder()
        sb.append("你是资深企业级数据库治理与表结构评审专家。请结合表名、表注释与字段列表,对字段命名做语义级规范审查,并补全精准的「建议新字段名」「建议注释」「怎么改」「为什么这么改」。\n\n")
        sb.append("【目标命名风格】").append(styleLabel).append('\n')
        sb.append("【公共审计字段约定】创建时间=").append(config.dicts.auditCreateField)
            .append(", 更新时间=").append(config.dicts.auditUpdateField)
            .append(", 逻辑删除=").append(config.dicts.auditDeleteField).append('\n')
        if (config.dicts.allowedAbbreviations.isNotEmpty()) {
            sb.append("【行业通用合法缩写白名单(不判缩写不规范)】")
                .append(config.dicts.allowedAbbreviations.take(120).joinToString(", ")).append('\n')
        }
        sb.append("\n【语义检查规则】\n")
        for (r in aiRules) {
            sb.append("- ").append(r.id).append(" (").append(r.name).append("): ").append(r.reasonTemplate).append('\n')
        }
        if (customAiRules.isNotEmpty()) {
            sb.append("\n【用户自定义规范条文(必须严格遵守)】\n")
            for (u in customAiRules) {
                sb.append("- ").append(u.id).append(" (").append(u.name).append("): ").append(u.aiInstruction).append('\n')
            }
        }
        if (!config.prompts.namingExtraPrompt.isNullOrBlank()) {
            sb.append("\n【用户附加审查要求】\n").append(config.prompts.namingExtraPrompt.trim()).append('\n')
        }
        sb.append("\n【输出铁律】\n")
        sb.append("1. 只输出合法 JSON 对象,禁止 Markdown 代码块与额外解释。\n")
        sb.append("2. results 数组中仅返回「命中语义规则」「需要补充/优化确定性规则建议」或「字段注释为空」的字段;完全规范的字段不要返回。\n")
        sb.append("3. suggested_name 必须严格符合目标命名风格、避开 SQL 保留字且不得与同表其他字段重名;不需要改名时设为 null。\n")
        sb.append("4. column_name 必须与输入完全一致,严禁捏造不存在的字段。\n")
        sb.append("5. 当输入字段的注释为空(显示为「注释: (空)」)时,必须给出 suggested_comment:结合表名、表中文名、字段名与数据类型推断一个可直接用作中文业务注释的候选(约 10~30 字);即使不确定也要给出一个保守候选,不得返回 null。字段注释非空时 suggested_comment 设为 null。该候选仅作参考,由用户自行修改决定。\n")
        sb.append("\n输出 JSON 示例:\n")
        sb.append("""{"results":[{"column_name":"kehu_date","ai_rules":["A01"],"suggested_name":"customer_sign_date","suggested_type":"DATE","suggested_comment":"客户签约日期","change_summary":"改名为 customer_sign_date,数据类型建议改为 DATE","reason":"字段含拼音 kehu 且日期用字符串存储"}]}""")
        return sb.toString()
    }

    /** 构造 Stage 2b 用户提示词(按表或分片打包) */
    fun buildNamingUserPrompt(
        table: FieldAuditTableItem,
        evals: List<FieldAuditRuleEngine.ColumnRuleEval>,
    ): String {
        val sb = StringBuilder()
        sb.append("目标表信息:\n")
        sb.append("- 系统: ").append(table.systemName).append('\n')
        sb.append("- 表名: ").append(table.tableEnName).append('\n')
        val cn = table.tableCnName?.takeIf { it.isNotBlank() } ?: table.dbTableComment?.takeIf { it.isNotBlank() }
        if (cn != null) sb.append("- 表中文名/注释: ").append(cn).append('\n')
        sb.append("\n待审查字段列表:\n")
        for (e in evals) {
            sb.append("- ").append(e.columnName)
                .append(" | 类型: ").append(e.rawDataType ?: "未知")
                .append(" | 注释: ").append(e.columnComment?.takeIf { it.isNotBlank() } ?: "(空)")
            if (e.hitRules.isNotEmpty()) {
                sb.append(" | 已命中确定性规则: ")
                    .append(e.hitRules.joinToString(",") { "${it.id}-${it.name}" })
            }
            if (!e.suggestedName.isNullOrBlank()) {
                sb.append(" | 初步建议名: ").append(e.suggestedName)
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /** 解析 Stage 2b JSON 输出 */
    fun parseNamingResponse(raw: String): List<FieldAiSuggestion> {
        val jsonText = extractJsonObject(raw) ?: return emptyList()
        val root = runCatching { mapper.readTree(jsonText) }.getOrNull() ?: return emptyList()
        val arr = root.path("results")
        if (!arr.isArray) return emptyList()
        val out = ArrayList<FieldAiSuggestion>()
        for (node in arr) {
            val col = node.path("column_name").asText("").trim()
            if (col.isEmpty()) continue
            val rules = ArrayList<String>()
            val rulesNode = node.path("ai_rules")
            if (rulesNode.isArray) {
                for (r in rulesNode) {
                    val code = r.asText("").trim()
                    if (code.isNotEmpty()) rules.add(code)
                }
            }
            out.add(
                FieldAiSuggestion(
                    columnName = col,
                    aiRules = rules,
                    suggestedName = node.path("suggested_name").takeIf { !it.isNull }?.asText("")?.trim()?.ifEmpty { null },
                    suggestedType = node.path("suggested_type").takeIf { !it.isNull }?.asText("")?.trim()?.ifEmpty { null },
                    suggestedComment = node.path("suggested_comment").takeIf { !it.isNull }?.asText("")?.trim()?.ifEmpty { null },
                    changeSummary = node.path("change_summary").takeIf { !it.isNull }?.asText("")?.trim()?.ifEmpty { null },
                    reason = node.path("reason").takeIf { !it.isNull }?.asText("")?.trim()?.ifEmpty { null },
                )
            )
        }
        return out
    }

    /** 从可能含 ```json 包裹或前后说明的文本中提取最外层 JSON 对象 */
    internal fun extractJsonObject(raw: String): String? {
        val trimmed = raw.trim()
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```").trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return trimmed.substring(start, end + 1)
    }
}
