package com.example.dq.service

import com.example.dq.model.*
import com.example.dq.repository.FieldAuditRepository
import com.example.dq.util.ExcelCells
import org.apache.poi.ss.usermodel.*
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.streaming.SXSSFWorkbook
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.OutputStream
import java.time.format.DateTimeFormatter

/**
 * 双份独立 Excel 产物导出服务:
 * 1. 独立产物 A: 《复核后分类不准表清单.xlsx》(2 Sheet: 分类不准表清单 + 复核后分类标准说明)
 * 2. 独立产物 B: 《字段命名规范整改台账.xlsx》(4 Sheet: 检测概览 / 表级汇总与匹配状态 / 全量字段明细 / 规则与判定标准说明)
 * 两份导出均支持「全量导出」与「按页面当前筛选条件导出」。
 */
class FieldAuditExportService(private val repo: FieldAuditRepository) {

    private val timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    /** 独立产物 A 下载文件名 */
    fun categoryIssuesFileName(jobId: Long): String {
        val job = repo.findJobById(jobId) ?: throw IllegalArgumentException("任务不存在: $jobId")
        return "${safeFileName(job.name)}-分类不准表清单.xlsx"
    }

    /** 独立产物 B 下载文件名 */
    fun namingLedgerFileName(jobId: Long): String {
        val job = repo.findJobById(jobId) ?: throw IllegalArgumentException("任务不存在: $jobId")
        return "${safeFileName(job.name)}-字段命名规范整改台账.xlsx"
    }

    /** 导出独立产物 A: 《复核后分类不准表清单.xlsx》(2 Sheet) */
    fun exportCategoryIssues(jobId: Long, filter: CategoryIssueFilter, out: OutputStream) {
        val job = repo.findJobById(jobId) ?: throw IllegalArgumentException("任务不存在: $jobId")
        val extraHeaders = repo.findJobExtraHeaders(jobId)
        val rows = repo.queryCategoryIssues(jobId, filter, paged = false).items

        XSSFWorkbook().use { wb ->
            val styles = buildStyles(wb)

            // Sheet 1: 分类不准表清单
            val s1 = wb.createSheet("分类不准表清单")
            val headers = ArrayList<String>().apply {
                addAll(
                    listOf(
                        "序号", "系统", "数据库IP", "数据库模式", "中台表名", "表中文名",
                        "表数据量", "表字段数量", "初步分类", "原复核后分类",
                        "AI分类复核结果", "建议分类", "判定理由", "表字段摘要",
                        "人工复核确认", "复核备注",
                    )
                )
                addAll(extraHeaders)
            }
            writeHeaderRow(s1, headers, styles.header)
            s1.createFreezePane(0, 1)
            if (headers.isNotEmpty()) {
                s1.setAutoFilter(CellRangeAddress(0, maxOf(rows.size, 1), 0, headers.size - 1))
            }

            rows.forEachIndexed { idx, item ->
                val row = s1.createRow(idx + 1)
                val vals = ArrayList<Any?>().apply {
                    add(item.sourceRowNo ?: item.rowOrder)
                    add(item.systemName)
                    add(item.dbIp)
                    add(item.dbSchemaRaw)
                    add(item.tableEnName)
                    add(item.tableCnName?.takeIf { it.isNotBlank() } ?: item.dbTableComment.orEmpty())
                    add(item.tableRowCountRaw.orEmpty())
                    add(item.tableColCountRaw.orEmpty())
                    add(item.initCategory.orEmpty())
                    add(item.reviewCategory)
                    add("不准")
                    add(item.suggestedCategory.orEmpty())
                    add(item.categoryReason.orEmpty())
                    add(item.columnsSummary.orEmpty())
                    add(catReviewLabel(item.catReviewStatus))
                    add(item.catReviewRemark.orEmpty())
                    extraHeaders.forEach { h -> add(item.extraCols[h].orEmpty()) }
                }
                vals.forEachIndexed { cIdx, v ->
                    val c: Cell = row.createCell(cIdx)
                    ExcelCells.cell(c, v)
                    c.cellStyle = when (cIdx) {
                        10 -> styles.error
                        11 -> styles.warn
                        12, 13 -> styles.wrap
                        else -> styles.normal
                    }
                }
            }
            setWidths(s1, listOf(8, 22, 16, 18, 24, 24, 12, 12, 10, 12, 14, 12, 46, 42, 14, 22))

            // Sheet 2: 复核后分类标准说明
            val s2 = wb.createSheet("复核后分类标准说明")
            writeHeaderRow(s2, listOf("分类值", "说明"), styles.header)
            s2.createFreezePane(0, 1)
            job.categories.forEachIndexed { idx, def ->
                val row = s2.createRow(idx + 1)
                val c0: Cell = row.createCell(0)
                ExcelCells.cell(c0, def.value)
                c0.cellStyle = styles.normal
                val c1: Cell = row.createCell(1)
                ExcelCells.cell(c1, def.description)
                c1.cellStyle = styles.wrap
            }
            setWidths(s2, listOf(14, 80))

            wb.write(out)
        }
    }

    /** 导出独立产物 B: 《字段命名规范整改台账.xlsx》(4 Sheet, SXSSF 流式防大库 OOM) */
    fun exportNamingLedger(jobId: Long, filter: FieldItemFilter, out: OutputStream) {
        val job = repo.findJobById(jobId) ?: throw IllegalArgumentException("任务不存在: $jobId")
        val snapshot = repo.findJobRulesSnapshot(jobId) ?: FieldAuditRuleEngine.defaultProfileConfig()
        val tables = repo.findTablesByJob(jobId)
        val fields = repo.queryFields(jobId, filter, paged = false).items
        val sysStats = repo.computeSystemStats(jobId)
        val ruleTop = repo.computeRuleTopStats(jobId, 15)

        SXSSFWorkbook(200).use { wb ->
            wb.isCompressTempFiles = true
            val styles = buildStyles(wb)

            // ---- Sheet 1: 检测概览 ----
            val s1 = wb.createSheet("检测概览")
            var r = 0
            writeHeaderRow(s1, listOf("项目", "数值 / 说明"), styles.header, r++)
            val modeLabel = if (snapshot.auditMode == FieldAuditMode.PURE_NAMING) "纯命名模式(类型/注释为辅助)" else "命名+类型严格模式"
            val aiLabel = when (snapshot.namingAiMode) {
                FieldNamingAiMode.FULL -> "全表精扫"
                FieldNamingAiMode.SUSPECT -> "疑点增强"
                FieldNamingAiMode.OFF -> "关闭(纯规则)"
            }
            val overviewPairs = listOf(
                "任务名称" to job.name,
                "导入清单文件" to job.sourceFileName,
                "任务来源" to if (job.sourceType == "MANUAL") "手动选择数据源/库/表(跳过分类复核)" else "Excel 导入",
                "采用规则方案" to "${job.profileName} ($modeLabel / 命名AI:$aiLabel)",
                "扫描完成时间" to (job.finishedAt?.format(timeFmt) ?: job.createdAt.format(timeFmt)),
                "原始清单总行数" to job.rawRowCount,
                "已跳过「无价值」表数" to job.skippedNoValueCount,
                "有效待检表数" to job.totalTables,
                "总检测字段数" to job.totalFields,
                "规范字段数" to job.compliantFields,
                "必须修改(ERROR)字段数" to job.errorFields,
                "建议优化(WARN)字段数" to job.warnFields,
                "豁免字段数" to job.exemptFields,
                "底线合规率(无ERROR)" to "${job.baselineComplianceRate}%",
                "完全合规率(无ERROR/WARN)" to "${job.fullComplianceRate}%",
            )
            for ((k, v) in overviewPairs) {
                val row = s1.createRow(r++)
                ExcelCells.cell(row.createCell(0), k)
                row.getCell(0).cellStyle = styles.normal
                ExcelCells.cell(row.createCell(1), v)
                row.getCell(1).cellStyle = styles.normal
            }

            r++
            writeHeaderRow(s1, listOf("系统", "有效表数", "字段总数", "规范数", "必须修改", "建议优化", "豁免数"), styles.header, r++)
            for (st in sysStats) {
                val row = s1.createRow(r++)
                listOf(st.systemName, st.totalTables, st.totalFields, st.compliantFields, st.errorFields, st.warnFields, st.exemptFields)
                    .forEachIndexed { i, v ->
                        val c = row.createCell(i)
                        ExcelCells.cell(c, v)
                        c.cellStyle = styles.normal
                    }
            }

            r++
            writeHeaderRow(s1, listOf("规则编号", "规则名称", "生效级别", "命中字段数"), styles.header, r++)
            for (rt in ruleTop) {
                val row = s1.createRow(r++)
                listOf(rt.ruleId, rt.ruleName, severityLabel(rt.severity), rt.count).forEachIndexed { i, v ->
                    val c = row.createCell(i)
                    ExcelCells.cell(c, v)
                    c.cellStyle = styles.normal
                }
            }
            setWidths(s1, listOf(28, 36, 14, 14, 12, 12, 12))

            // ---- Sheet 2: 表级汇总与匹配状态 ----
            val s2 = wb.createSheet("表级汇总与匹配状态")
            val h2 = listOf(
                "序号", "系统", "数据库IP", "数据库模式", "中台表名", "表中文名",
                "分类复核结果", "建议分类", "扫描状态",
                "字段总数", "规范字段数", "必须修改", "建议优化", "豁免数", "异常/备注说明",
            )
            writeHeaderRow(s2, h2, styles.header)
            s2.createFreezePane(0, 1)
            tables.forEachIndexed { idx, t ->
                val row = s2.createRow(idx + 1)
                val vals = listOf(
                    t.sourceRowNo ?: t.rowOrder,
                    t.systemName,
                    t.dbIp,
                    t.dbSchemaRaw,
                    t.tableEnName,
                    t.tableCnName?.takeIf { it.isNotBlank() } ?: t.dbTableComment.orEmpty(),
                    catResultLabel(t.categoryResult),
                    t.suggestedCategory.orEmpty(),
                    tableScanStatusLabel(t),
                    t.fieldTotal,
                    t.fieldCompliant,
                    t.fieldError,
                    t.fieldWarn,
                    t.fieldExempt,
                    t.matchError ?: t.namingError ?: t.categoryReason.orEmpty(),
                )
                vals.forEachIndexed { i, v ->
                    val c = row.createCell(i)
                    ExcelCells.cell(c, v)
                    c.cellStyle = when {
                        i == 6 && t.categoryResult == "INACCURATE" -> styles.error
                        i == 6 && t.categoryResult == "ACCURATE" -> styles.ok
                        i == 14 -> styles.wrap
                        else -> styles.normal
                    }
                }
            }
            setWidths(s2, listOf(8, 22, 16, 18, 24, 24, 14, 12, 20, 10, 10, 10, 10, 10, 42))

            // ---- Sheet 3: 全量字段明细(核心交付物) ----
            val s3 = wb.createSheet("全量字段明细")
            val h3 = listOf(
                "原表序号", "系统", "数据库IP", "数据库模式", "中台表名", "表中文名",
                "字段名", "数据类型", "是否主键", "字段注释",
                "是否规范", "严重级别", "检测来源", "命中规则", "建议新字段名",
                "建议注释", "怎么改", "为什么这么改", "人工复核状态", "复核备注",
            )
            writeHeaderRow(s3, h3, styles.header)
            s3.createFreezePane(0, 1)
            s3.setAutoFilter(CellRangeAddress(0, maxOf(fields.size, 1), 0, h3.size - 1))

            fields.forEachIndexed { idx, f ->
                val row = s3.createRow(idx + 1)
                val hitSummary = if (f.hitRules.isEmpty()) "-" else f.hitRules.joinToString("; ") { "${it.id}-${it.name}" }
                val vals = listOf(
                    f.sourceRowNo.orEmpty(),
                    f.systemName,
                    f.dbIp,
                    f.dbSchemaRaw,
                    f.tableEnName,
                    f.tableCnName.orEmpty(),
                    f.columnName,
                    f.rawDataType.orEmpty(),
                    if (f.isPrimaryKey) "是" else "否",
                    f.columnComment.orEmpty(),
                    complianceLabel(f.complianceStatus),
                    severityLabel(f.severity),
                    sourceLabel(f.detectSource),
                    hitSummary,
                    f.suggestedName.orEmpty(),
                    f.suggestedComment.orEmpty(),
                    f.changeAdvice.orEmpty(),
                    f.reason.orEmpty(),
                    fieldReviewLabel(f.reviewStatus),
                    f.reviewRemark.orEmpty(),
                )
                vals.forEachIndexed { i, v ->
                    val c = row.createCell(i)
                    ExcelCells.cell(c, v)
                    c.cellStyle = when (i) {
                        10 -> when (f.complianceStatus) {
                            "NON_COMPLIANT" -> styles.error
                            "EXEMPT" -> styles.muted
                            else -> styles.ok
                        }
                        11 -> when (f.severity) {
                            "ERROR" -> styles.error
                            "WARN" -> styles.warn
                            "EXEMPT" -> styles.muted
                            else -> styles.ok
                        }
                        13, 15, 16, 17 -> styles.wrap
                        else -> styles.normal
                    }
                }
            }
            setWidths(s3, listOf(10, 20, 15, 16, 22, 22, 22, 16, 10, 24, 12, 12, 12, 28, 22, 18, 34, 48, 14, 20))

            // ---- Sheet 4: 规则与判定标准说明(任务快照) ----
            val s4 = wb.createSheet("规则与判定标准说明")
            writeHeaderRow(s4, listOf("规则编号", "规则名称", "分类/阶段", "归属维度", "启用状态", "生效级别", "怎么改模板", "为什么这么改依据"), styles.header)
            s4.createFreezePane(0, 1)
            var r5 = 1
            for (rule in FieldAuditRuleEngine.effectiveRules(snapshot)) {
                val eff = if (rule.enabled) FieldAuditRuleEngine.resolveEffectiveSeverity(rule.dimension, rule.severity, snapshot) else null
                val row = s4.createRow(r5++)
                listOf(
                    rule.id, rule.name, "${rule.group}(${rule.stage})", rule.dimension.label,
                    if (rule.enabled) "启用" else "禁用",
                    eff?.label ?: "未生效",
                    rule.suggestTemplate, rule.reasonTemplate,
                ).forEachIndexed { i, v ->
                    val cell = row.createCell(i)
                    ExcelCells.cell(cell, v)
                    cell.cellStyle = if (i >= 6) styles.wrap else styles.normal
                }
            }
            for (custom in snapshot.customRules) {
                val row = s4.createRow(r5++)
                listOf(
                    custom.id, custom.name, "用户自定义(${custom.type.label})", custom.dimension.label,
                    if (custom.enabled) "启用" else "禁用",
                    custom.severity.label,
                    custom.suggestTemplate.ifBlank { custom.aiInstruction.orEmpty() },
                    custom.reasonTemplate,
                ).forEachIndexed { i, v ->
                    val cell = row.createCell(i)
                    ExcelCells.cell(cell, v)
                    cell.cellStyle = if (i >= 6) styles.wrap else styles.normal
                }
            }
            setWidths(s4, listOf(12, 24, 22, 12, 10, 12, 36, 52))

            wb.write(out)
            wb.dispose()
        }
    }

    // ==================== 样式与中文文案工具 ====================

    private data class Styles(
        val header: CellStyle,
        val normal: CellStyle,
        val wrap: CellStyle,
        val ok: CellStyle,
        val warn: CellStyle,
        val error: CellStyle,
        val muted: CellStyle,
    )

    private fun buildStyles(wb: Workbook): Styles {
        fun base(): CellStyle = wb.createCellStyle().apply {
            verticalAlignment = VerticalAlignment.CENTER
            borderBottom = BorderStyle.THIN
            borderTop = BorderStyle.THIN
            borderLeft = BorderStyle.THIN
            borderRight = BorderStyle.THIN
            bottomBorderColor = IndexedColors.GREY_25_PERCENT.index
            topBorderColor = IndexedColors.GREY_25_PERCENT.index
            leftBorderColor = IndexedColors.GREY_25_PERCENT.index
            rightBorderColor = IndexedColors.GREY_25_PERCENT.index
        }
        val header = base().apply {
            fillForegroundColor = IndexedColors.PALE_BLUE.index
            fillPattern = FillPatternType.SOLID_FOREGROUND
            setFont(wb.createFont().apply { bold = true })
        }
        val normal = base()
        val wrap = base().apply { wrapText = true }
        val ok = base().apply {
            fillForegroundColor = IndexedColors.LIGHT_GREEN.index
            fillPattern = FillPatternType.SOLID_FOREGROUND
        }
        val warn = base().apply {
            fillForegroundColor = IndexedColors.LIGHT_YELLOW.index
            fillPattern = FillPatternType.SOLID_FOREGROUND
        }
        val error = base().apply {
            fillForegroundColor = IndexedColors.ROSE.index
            fillPattern = FillPatternType.SOLID_FOREGROUND
        }
        val muted = base().apply {
            fillForegroundColor = IndexedColors.GREY_25_PERCENT.index
            fillPattern = FillPatternType.SOLID_FOREGROUND
        }
        return Styles(header, normal, wrap, ok, warn, error, muted)
    }

    private fun writeHeaderRow(sheet: Sheet, headers: List<String>, style: CellStyle, rowIdx: Int = 0) {
        val row = sheet.createRow(rowIdx)
        row.heightInPoints = 22f
        headers.forEachIndexed { i, title ->
            val c = row.createCell(i)
            ExcelCells.cell(c, title)
            c.cellStyle = style
        }
    }

    private fun setWidths(sheet: Sheet, widths: List<Int>) {
        widths.forEachIndexed { idx, w -> sheet.setColumnWidth(idx, w * 256) }
    }

    private fun safeFileName(name: String): String = name.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "field-audit" }

    private fun complianceLabel(s: String) = when (s) {
        "COMPLIANT" -> "规范"
        "NON_COMPLIANT" -> "不规范"
        "EXEMPT" -> "规范(豁免)"
        else -> s
    }

    private fun severityLabel(s: String) = when (s) {
        "ERROR" -> "必须修改"
        "WARN" -> "建议优化"
        "INFO" -> "优化提示"
        "OK" -> "正常"
        "EXEMPT" -> "豁免"
        else -> s
    }

    private fun sourceLabel(s: String) = when (s) {
        "NONE" -> "无违规"
        "RULE" -> "规则引擎"
        "AI" -> "AI语义"
        "RULE_AI" -> "规则+AI"
        "MANUAL" -> "人工复核"
        else -> s
    }

    private fun catResultLabel(s: String) = when (s) {
        "ACCURATE" -> "准"
        "INACCURATE" -> "不准"
        "MANUAL" -> "手动选择(跳过分类复核)"
        "ERROR" -> "复核异常"
        "SKIPPED" -> "已跳过"
        else -> "待复核"
    }

    private fun catReviewLabel(s: String) = when (s) {
        "ACCEPTED" -> "同意调整"
        "KEPT_ORIGINAL" -> "维持原分类"
        else -> "待处理"
    }

    private fun fieldReviewLabel(s: String) = when (s) {
        "ACCEPTED" -> "已采纳"
        "MODIFIED" -> "已修改"
        "EXEMPTED" -> "已豁免"
        else -> "待处理"
    }

    private fun tableScanStatusLabel(t: FieldAuditTableItem): String = when {
        t.matchStatus == "DS_MISSING" -> "数据源未匹配"
        t.matchStatus == "DS_AMBIGUOUS" -> "数据源待消歧"
        t.matchStatus == "TABLE_NOT_FOUND" -> "表不存在"
        t.matchStatus == "CONN_ERROR" -> "连接/读取失败"
        t.matchStatus == "DUPLICATE_SKIPPED" -> "重复跳过"
        t.categoryResult == "INACCURATE" -> "分类不准-跳过命名检查"
        t.categoryResult == "ERROR" -> "分类复核异常"
        t.namingStatus == "DONE" -> "已完成命名检查"
        t.namingStatus == "FAILED" -> "命名检查失败"
        t.namingStatus == "SKIPPED_SYS" -> "忽略系统表"
        else -> "待检查"
    }
}
