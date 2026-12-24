package com.example.dq.service

import com.example.dq.model.FieldAuditCategoryDef
import com.example.dq.util.ExcelCells
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.ss.usermodel.Sheet
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.InputStream
import java.io.OutputStream

/**
 * 双 Sheet 待检表清单 Excel 解析与模版导出(纯函数):
 * - Sheet 1(主清单,如「业务数据价值分类」):每行一张表,必须含「系统」「数据库IP」「数据库模式」「中台表名」「复核后分类」;
 *   「数据库IP」可以为空(导入时按「默认数据源」设置的数据源 + 库/schema 匹配对应表);此时「数据库模式」也可留空;
 *   其余原表列(序号/表中文名/表数据量/表字段数量/初步分类及附加业务列)全部保留透传;
 * - Sheet 2(「复核后分类」):固定两列「分类值」「说明」,给大模型判断分类准不准的提示词依据;
 * - 前置过滤:主清单中「复核后分类」命中 skipCategories(默认「无价值」)的行直接跳过、不进入有效待检列表。
 */
object FieldAuditExcelParser {

    const val CATEGORY_SHEET_NAME = "复核后分类"
    const val DEFAULT_MAIN_SHEET_NAME = "业务数据价值分类"

    private const val COL_SEQ = "序号"
    private const val COL_SYSTEM = "系统"
    private const val COL_DB_IP = "数据库IP"
    private const val COL_DB_SCHEMA = "数据库模式"
    private const val COL_TABLE_EN = "表英文名"
    /** 表名读取列(2026-12-23 起改用中台 stg 表名;表英文名仅作原表信息保留) */
    private const val COL_TABLE_STG = "中台表名"
    private const val COL_TABLE_CN = "表中文名"
    private const val COL_ROW_COUNT = "表数据量"
    private const val COL_COL_COUNT = "表字段数量"
    private const val COL_INIT_CAT = "初步分类"
    private const val COL_REVIEW_CAT = "复核后分类"

    private val KNOWN_HEADERS = setOf(
        COL_SEQ, COL_SYSTEM, COL_DB_IP, COL_DB_SCHEMA, COL_TABLE_EN, COL_TABLE_STG,
        COL_TABLE_CN, COL_ROW_COUNT, COL_COL_COUNT, COL_INIT_CAT, COL_REVIEW_CAT,
    )

    private val REQUIRED_MAIN_HEADERS = listOf(
        COL_SYSTEM, COL_DB_IP, COL_DB_SCHEMA, COL_TABLE_STG, COL_REVIEW_CAT,
    )

    /** 主清单解析后的单条有效待检行 */
    data class ParsedTableRow(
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
        val extraCols: LinkedHashMap<String, String>,
    )

    /** 双 Sheet 解析总结果 */
    data class ParseResult(
        val categories: List<FieldAuditCategoryDef>,
        val rows: List<ParsedTableRow>,
        val extraHeaders: List<String>,
        val rawRowCount: Int,
        val skippedNoValueCount: Int,
    )

    /** 解析双 Sheet Excel(.xlsx);结构缺失或分类非法直接抛 IllegalArgumentException(400) */
    fun parse(input: InputStream, skipCategories: Collection<String> = listOf("无价值")): ParseResult {
        val skipSet = skipCategories.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        XSSFWorkbook(input).use { wb ->
            val catSheet = findCategorySheet(wb)
                ?: throw IllegalArgumentException("未找到「$CATEGORY_SHEET_NAME」Sheet,请按模版补充分类值与说明")
            val categories = parseCategories(catSheet)
            val validCatValues = categories.map { it.value }.toSet()

            val mainSheet = findMainSheet(wb, catSheet)
                ?: throw IllegalArgumentException(
                    "未找到包含必需表头(${REQUIRED_MAIN_HEADERS.joinToString("、")})的主清单 Sheet"
                )
            return parseMainSheet(mainSheet, validCatValues, skipSet, categories)
        }
    }

    private fun findCategorySheet(wb: XSSFWorkbook): Sheet? {
        for (i in 0 until wb.numberOfSheets) {
            val s = wb.getSheetAt(i)
            if (s.sheetName.trim() == CATEGORY_SHEET_NAME) return s
        }
        return null
    }

    private fun parseCategories(sheet: Sheet): List<FieldAuditCategoryDef> {
        val fmt = DataFormatter()
        val headerRow = sheet.getRow(sheet.firstRowNum)
            ?: throw IllegalArgumentException("「$CATEGORY_SHEET_NAME」Sheet 为空")
        val headers = LinkedHashMap<String, Int>()
        for (c in headerRow.firstCellNum.toInt() until headerRow.lastCellNum.toInt()) {
            if (c < 0) continue
            val name = fmt.formatCellValue(headerRow.getCell(c)).trim()
            if (name.isNotEmpty()) headers.putIfAbsent(name, c)
        }
        val valIdx = headers["分类值"]
            ?: throw IllegalArgumentException("「$CATEGORY_SHEET_NAME」Sheet 缺少「分类值」列")
        val descIdx = headers["说明"]
            ?: throw IllegalArgumentException("「$CATEGORY_SHEET_NAME」Sheet 缺少「说明」列")

        val list = ArrayList<FieldAuditCategoryDef>()
        val seen = LinkedHashSet<String>()
        for (r in (sheet.firstRowNum + 1)..sheet.lastRowNum) {
            val row = sheet.getRow(r) ?: continue
            val value = fmt.formatCellValue(row.getCell(valIdx)).trim()
            val desc = fmt.formatCellValue(row.getCell(descIdx)).trim()
            if (value.isEmpty() && desc.isEmpty()) continue
            if (value.isEmpty()) {
                throw IllegalArgumentException("「$CATEGORY_SHEET_NAME」第 ${r + 1} 行缺少分类值")
            }
            if (desc.isEmpty()) {
                throw IllegalArgumentException("「$CATEGORY_SHEET_NAME」中分类「$value」的说明为空,请先补充给大模型的判定说明")
            }
            if (!seen.add(value)) {
                throw IllegalArgumentException("「$CATEGORY_SHEET_NAME」中存在重复分类值: $value")
            }
            list.add(FieldAuditCategoryDef(value, desc))
        }
        if (list.size < 2) {
            throw IllegalArgumentException("「$CATEGORY_SHEET_NAME」至少需要定义 2 个有效分类(当前仅 ${list.size} 个)")
        }
        return list
    }

    private fun findMainSheet(wb: XSSFWorkbook, catSheet: Sheet): Sheet? {
        val fmt = DataFormatter()
        val candidates = ArrayList<Sheet>()
        for (i in 0 until wb.numberOfSheets) {
            val s = wb.getSheetAt(i)
            if (s === catSheet) continue
            val headerRow = s.getRow(s.firstRowNum) ?: continue
            val names = HashSet<String>()
            for (c in headerRow.firstCellNum.toInt() until headerRow.lastCellNum.toInt()) {
                if (c < 0) continue
                val h = fmt.formatCellValue(headerRow.getCell(c)).trim()
                if (h.isNotEmpty()) names.add(h)
            }
            if (REQUIRED_MAIN_HEADERS.all { it in names }) {
                if (s.sheetName.trim() == DEFAULT_MAIN_SHEET_NAME) return s
                candidates.add(s)
            }
        }
        return candidates.firstOrNull()
    }

    private fun parseMainSheet(
        sheet: Sheet,
        validCatValues: Set<String>,
        skipSet: Set<String>,
        categories: List<FieldAuditCategoryDef>,
    ): ParseResult {
        val fmt = DataFormatter()
        val headerRow = sheet.getRow(sheet.firstRowNum)
            ?: throw IllegalArgumentException("主清单 Sheet「${sheet.sheetName}」为空")
        val headerIndex = LinkedHashMap<String, Int>()
        val extraHeaderIndexes = LinkedHashMap<String, Int>()
        for (c in headerRow.firstCellNum.toInt() until headerRow.lastCellNum.toInt()) {
            if (c < 0) continue
            val name = fmt.formatCellValue(headerRow.getCell(c)).trim()
            if (name.isEmpty()) continue
            headerIndex.putIfAbsent(name, c)
            if (name !in KNOWN_HEADERS) {
                extraHeaderIndexes.putIfAbsent(name, c)
            }
        }
        fun cell(row: org.apache.poi.ss.usermodel.Row, header: String): String {
            val idx = headerIndex[header] ?: return ""
            return fmt.formatCellValue(row.getCell(idx)).trim()
        }

        val parsedRows = ArrayList<ParsedTableRow>()
        val invalidCatErrors = ArrayList<String>()
        val missingColErrors = ArrayList<String>()
        var rawRowCount = 0
        var skippedNoValueCount = 0
        var order = 0

        for (r in (sheet.firstRowNum + 1)..sheet.lastRowNum) {
            val row = sheet.getRow(r) ?: continue
            // 整行空白跳过
            val nonBlank = headerIndex.values.any { idx ->
                fmt.formatCellValue(row.getCell(idx)).trim().isNotEmpty()
            }
            if (!nonBlank) continue
            rawRowCount++

            val reviewCat = cell(row, COL_REVIEW_CAT)
            // 前置过滤:「无价值」等直接跳过,不用管
            if (reviewCat in skipSet) {
                skippedNoValueCount++
                continue
            }

            val excelRowNo = r + 1
            val systemName = cell(row, COL_SYSTEM)
            val dbIp = cell(row, COL_DB_IP)
            val dbSchema = cell(row, COL_DB_SCHEMA)
            val tableEn = cell(row, COL_TABLE_STG)

            if (systemName.isEmpty() || tableEn.isEmpty() || (dbIp.isNotEmpty() && dbSchema.isEmpty())) {
                if (missingColErrors.size < 10) {
                    missingColErrors.add(
                        if (dbIp.isEmpty()) "第 $excelRowNo 行缺少必需列(系统/中台表名)"
                        else "第 $excelRowNo 行缺少必需列(系统/数据库IP/数据库模式/中台表名)"
                    )
                }
                continue
            }
            if (reviewCat.isEmpty() || reviewCat !in validCatValues) {
                if (invalidCatErrors.size < 10) {
                    invalidCatErrors.add("第 $excelRowNo 行($tableEn)的复核后分类「${reviewCat.ifEmpty { "空" }}」未在「$CATEGORY_SHEET_NAME」Sheet 中定义")
                }
                continue
            }

            val extras = LinkedHashMap<String, String>()
            for ((colName, colIdx) in extraHeaderIndexes) {
                extras[colName] = fmt.formatCellValue(row.getCell(colIdx)).trim()
            }
            order++
            parsedRows.add(
                ParsedTableRow(
                    rowOrder = order,
                    sourceRowNo = cell(row, COL_SEQ).ifEmpty { excelRowNo.toString() },
                    systemName = systemName,
                    dbIp = dbIp,
                    dbSchemaRaw = dbSchema,
                    tableEnName = tableEn,
                    tableCnName = cell(row, COL_TABLE_CN).ifEmpty { null },
                    tableRowCountRaw = cell(row, COL_ROW_COUNT).ifEmpty { null },
                    tableColCountRaw = cell(row, COL_COL_COUNT).ifEmpty { null },
                    initCategory = cell(row, COL_INIT_CAT).ifEmpty { null },
                    reviewCategory = reviewCat,
                    extraCols = extras,
                )
            )
        }

        if (missingColErrors.isNotEmpty()) {
            throw IllegalArgumentException("清单存在缺失必需列的记录:\n" + missingColErrors.joinToString("\n"))
        }
        if (invalidCatErrors.isNotEmpty()) {
            throw IllegalArgumentException(
                "清单存在未定义的「复核后分类」值(合法值:${validCatValues.joinToString("/")}):\n" +
                    invalidCatErrors.joinToString("\n")
            )
        }
        if (parsedRows.isEmpty()) {
            throw IllegalArgumentException(
                if (skippedNoValueCount > 0) "导入清单共 $rawRowCount 行,已全部跳过「${skipSet.joinToString("/")}」,无有效待检表"
                else "主清单 Sheet 中没有有效待检表数据"
            )
        }
        return ParseResult(
            categories = categories,
            rows = parsedRows,
            extraHeaders = extraHeaderIndexes.keys.toList(),
            rawRowCount = rawRowCount,
            skippedNoValueCount = skippedNoValueCount,
        )
    }

    /** 导出标准双 Sheet 导入模版(业务数据价值分类 + 复核后分类) */
    fun writeTemplate(out: OutputStream) {
        XSSFWorkbook().use { wb ->
            val headerStyle = wb.createCellStyle().apply {
                fillForegroundColor = IndexedColors.PALE_BLUE.index
                fillPattern = FillPatternType.SOLID_FOREGROUND
                val f = wb.createFont()
                f.bold = true
                setFont(f)
            }

            // Sheet 1: 主清单
            val main = wb.createSheet(DEFAULT_MAIN_SHEET_NAME)
            val mainHeaders = listOf(
                COL_SEQ, COL_SYSTEM, COL_DB_IP, COL_DB_SCHEMA, COL_TABLE_EN, COL_TABLE_STG,
                COL_TABLE_CN, COL_ROW_COUNT, COL_COL_COUNT, COL_INIT_CAT, COL_REVIEW_CAT, "是否涉及指标加工",
            )
            val hr1 = main.createRow(0)
            mainHeaders.forEachIndexed { idx, title ->
                val c = hr1.createCell(idx)
                ExcelCells.cell(c, title)
                c.cellStyle = headerStyle
            }
            val sampleRows = listOf(
                listOf(1, "示例业务系统", "127.0.0.1", "demo_db.public", "st_stbprp_b", "st_stbprp_b", "测站基本属性表", 7599, 40, "A", "A", "是"),
                listOf(2, "示例业务系统", "127.0.0.1", "demo_db.public", "model_output", "model_output", "分布式模型结果", 35012, 12, "B", "B", "否"),
                listOf(3, "示例业务系统", "127.0.0.1", "demo_db.public", "api_request_log", "api_request_log", "接口请求日志", 1300, 10, "B", "C", "否"),
                listOf(4, "示例业务系统", "127.0.0.1", "demo_db.public", "tmp_backup_01", "tmp_backup_01", "临时备份表", 50, 8, "C", "无价值", "否"),
            )
            sampleRows.forEachIndexed { rIdx, vals ->
                val row = main.createRow(rIdx + 1)
                vals.forEachIndexed { cIdx, v -> ExcelCells.cell(row.createCell(cIdx), v) }
            }
            mainHeaders.indices.forEach { main.setColumnWidth(it, 18 * 256) }

            // Sheet 2: 复核后分类说明(大模型提示词依据)
            val cat = wb.createSheet(CATEGORY_SHEET_NAME)
            val hr2 = cat.createRow(0)
            listOf("分类值", "说明").forEachIndexed { idx, title ->
                val c = hr2.createCell(idx)
                ExcelCells.cell(c, title)
                c.cellStyle = headerStyle
            }
            val catSamples = listOf(
                "A" to "核心基础数据与主数据表:如测站基本属性、行政区划、流域/河道基础台账、核心业务实体档案等具备高复用价值的基础数据。",
                "B" to "业务过程、监测实时与模型计算结果表:如预报调度模型输出、预警记录、业务流转与统计分析过程数据。",
                "C" to "系统支撑、权限配置与运行日志表:如用户/角色/部门/菜单权限、字典配置、接口请求日志等技术支撑类表。",
            )
            catSamples.forEachIndexed { idx, (v, d) ->
                val row = cat.createRow(idx + 1)
                ExcelCells.cell(row.createCell(0), v)
                ExcelCells.cell(row.createCell(1), d)
            }
            cat.setColumnWidth(0, 14 * 256)
            cat.setColumnWidth(1, 70 * 256)

            wb.write(out)
        }
    }
}
