package com.example.dq.service

import com.example.dq.config.AppConfig
import com.example.dq.model.*
import com.example.dq.repository.*
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.mockk.every
import io.mockk.mockk
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Path

class FieldAuditTest {

    // ==================== 1. 双 Sheet Excel 解析与「无价值」前置跳过 ====================

    @Test
    fun `parse dual sheet template and skip 无价值 rows`() {
        val out = ByteArrayOutputStream()
        FieldAuditExcelParser.writeTemplate(out)

        val parsed = FieldAuditExcelParser.parse(ByteArrayInputStream(out.toByteArray()))
        assertThat(parsed.categories).hasSize(3)
        assertThat(parsed.categories.map { it.value }).containsExactly("A", "B", "C")
        assertThat(parsed.rawRowCount).isEqualTo(4)
        assertThat(parsed.skippedNoValueCount).isEqualTo(1) // 第 4 行「无价值」直接跳过
        assertThat(parsed.rows).hasSize(3)
        assertThat(parsed.rows.map { it.tableEnName })
            .containsExactly("st_stbprp_b", "model_output", "api_request_log")
        assertThat(parsed.extraHeaders).containsExactly("是否涉及指标加工")
        assertThat(parsed.rows[0].extraCols["是否涉及指标加工"]).isEqualTo("是")
    }

    @Test
    fun `parse rejects workbook missing 复核后分类 sheet`() {
        val bytes = ByteArrayOutputStream().use { out ->
            XSSFWorkbook().use { wb ->
                val s = wb.createSheet("业务数据价值分类")
                val r0 = s.createRow(0)
                listOf("系统", "数据库IP", "数据库模式", "表英文名", "复核后分类").forEachIndexed { i, h ->
                    r0.createCell(i).setCellValue(h)
                }
                wb.write(out)
            }
            out.toByteArray()
        }
        assertThatThrownBy { FieldAuditExcelParser.parse(ByteArrayInputStream(bytes)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("复核后分类")
    }

    @Test
    fun `表名从 中台表名 列读取而不是 表英文名`() {
        val bytes = ByteArrayOutputStream().use { out ->
            XSSFWorkbook().use { wb ->
                val main = wb.createSheet("业务数据价值分类")
                val hr = main.createRow(0)
                listOf("系统", "数据库IP", "数据库模式", "表英文名", "中台表名", "复核后分类")
                    .forEachIndexed { i, h -> hr.createCell(i).setCellValue(h) }
                val r = main.createRow(1)
                listOf("系统A", "127.0.0.1", "reservoir_base", "source_english_name", "stg_reservoir_table", "A")
                    .forEachIndexed { i, v -> r.createCell(i).setCellValue(v) }
                val cat = wb.createSheet("复核后分类")
                val cr = cat.createRow(0); cr.createCell(0).setCellValue("分类值"); cr.createCell(1).setCellValue("说明")
                val c1 = cat.createRow(1); c1.createCell(0).setCellValue("A"); c1.createCell(1).setCellValue("说明A")
                val c2 = cat.createRow(2); c2.createCell(0).setCellValue("B"); c2.createCell(1).setCellValue("说明B")
                wb.write(out)
            }
            out.toByteArray()
        }
        val parsed = FieldAuditExcelParser.parse(ByteArrayInputStream(bytes))
        assertThat(parsed.rows).hasSize(1)
        assertThat(parsed.rows[0].tableEnName).isEqualTo("stg_reservoir_table")
    }

    @Test
    fun `缺少 中台表名 列时拒绝导入`() {
        val bytes = ByteArrayOutputStream().use { out ->
            XSSFWorkbook().use { wb ->
                val main = wb.createSheet("业务数据价值分类")
                val hr = main.createRow(0)
                listOf("系统", "数据库IP", "数据库模式", "表英文名", "复核后分类")
                    .forEachIndexed { i, h -> hr.createCell(i).setCellValue(h) }
                val cat = wb.createSheet("复核后分类")
                val cr = cat.createRow(0); cr.createCell(0).setCellValue("分类值"); cr.createCell(1).setCellValue("说明")
                val c1 = cat.createRow(1); c1.createCell(0).setCellValue("A"); c1.createCell(1).setCellValue("说明A")
                val c2 = cat.createRow(2); c2.createCell(0).setCellValue("B"); c2.createCell(1).setCellValue("说明B")
                wb.write(out)
            }
            out.toByteArray()
        }
        assertThatThrownBy { FieldAuditExcelParser.parse(ByteArrayInputStream(bytes)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("中台表名")
    }

    // ==================== 2. 跨库类型归一化 ====================

    @Test
    fun `type parser normalizes across 8 dialects`() {
        assertThat(FieldAuditTypeParser.parse("tinyint(1) unsigned", DbType.MYSQL).logicalType).isEqualTo("BOOL")
        assertThat(FieldAuditTypeParser.parse("NUMBER(10,0)", DbType.ORACLE).logicalType).isEqualTo("INT")
        assertThat(FieldAuditTypeParser.parse("NUMBER(12,2)", DbType.ORACLE))
            .extracting("logicalType", "precision", "scale").containsExactly("DECIMAL", 12, 2)
        assertThat(FieldAuditTypeParser.parse("DATE", DbType.ORACLE).logicalType).isEqualTo("DATETIME")
        assertThat(FieldAuditTypeParser.parse("DATE", DbType.MYSQL).logicalType).isEqualTo("DATE")
        assertThat(FieldAuditTypeParser.parse("nvarchar(max)", DbType.SQLSERVER).logicalType).isEqualTo("TEXT")
        assertThat(FieldAuditTypeParser.parse("character varying(64)", DbType.POSTGRESQL))
            .extracting("logicalType", "length", "isCharFixed").containsExactly("STRING", 64, false)
        assertThat(FieldAuditTypeParser.parse("char(100)", DbType.MYSQL))
            .extracting("logicalType", "length", "isCharFixed").containsExactly("STRING", 100, true)
    }

    // ==================== 3. 确定性规则引擎、口径模式、自定义规则与防误报 ====================

    @Test
    fun `rule engine detects naming and type issues with false-positive guards`() {
        val strictCfg = FieldAuditRuleEngine.defaultProfileConfig().copy(auditMode = FieldAuditMode.STRICT)

        // 驼峰 R02
        val e1 = FieldAuditRuleEngine.evaluateColumn("t_order", "userName", "varchar(64)", "用户名", false, false, DbType.MYSQL, strictCfg)
        assertThat(e1.hitRules.map { it.id }).contains("R02")
        assertThat(e1.suggestedName).isEqualTo("user_name")

        // Oracle 全大写蛇形合规,混写才违规
        val oraOk = FieldAuditRuleEngine.evaluateColumn("T_ORDER", "USER_NAME", "VARCHAR2(64)", "用户名", false, false, DbType.ORACLE, strictCfg)
        assertThat(oraOk.hitRules.map { it.id }).doesNotContain("R02")
        val oraBad = FieldAuditRuleEngine.evaluateColumn("T_ORDER", "User_Name", "VARCHAR2(64)", "用户名", false, false, DbType.ORACLE, strictCfg)
        assertThat(oraBad.hitRules.map { it.id }).contains("R02")

        // 日期存字符串 R10 + 排除后缀防误报
        val badDate = FieldAuditRuleEngine.evaluateColumn("t_order", "sign_date", "varchar(20)", "签约日期", false, false, DbType.MYSQL, strictCfg)
        assertThat(badDate.hitRules.map { it.id }).contains("R10")
        val safeZone = FieldAuditRuleEngine.evaluateColumn("t_order", "create_time_zone", "varchar(32)", "时区", false, false, DbType.MYSQL, strictCfg)
        assertThat(safeZone.hitRules.map { it.id }).doesNotContain("R10")

        // 金额用 DOUBLE R12 + amount_type 防误报
        val badMoney = FieldAuditRuleEngine.evaluateColumn("t_order", "total_price", "double", "总价", false, false, DbType.MYSQL, strictCfg)
        assertThat(badMoney.hitRules.map { it.id }).contains("R12")
        val safeMoneyType = FieldAuditRuleEngine.evaluateColumn("t_order", "amount_type", "varchar(16)", "金额类型: 1-含税 2-不含税", false, false, DbType.MYSQL, strictCfg)
        assertThat(safeMoneyType.hitRules.map { it.id }).doesNotContain("R12")

        // phone_num 不应被 R14a 误判为数量
        val safePhone = FieldAuditRuleEngine.evaluateColumn("t_user", "phone_num", "varchar(20)", "手机号", false, false, DbType.MYSQL, strictCfg)
        assertThat(safePhone.hitRules.map { it.id }).doesNotContain("R14a")

        // 纯命名模式下: 仅类型违规(R12)降级为 INFO,字段仍判 COMPLIANT(不拉低命名合规率)
        val pureCfg = FieldAuditRuleEngine.defaultProfileConfig().copy(
            auditMode = FieldAuditMode.PURE_NAMING,
            typeRuleMode = FieldAuditSubMode.INFO_ONLY,
        )
        val pureEval = FieldAuditRuleEngine.evaluateColumn("t_order", "total_price", "double", "总价", false, false, DbType.MYSQL, pureCfg)
        val (status, sev) = FieldAuditRuleEngine.summarizeStatus(pureEval.exempted, pureEval.hitRules)
        assertThat(status).isEqualTo("COMPLIANT")
        assertThat(sev).isEqualTo(FieldRuleSeverity.INFO)
    }

    @Test
    fun `custom regex and type-link rules work in dryRun`() {
        val cfg = FieldAuditRuleEngine.defaultProfileConfig().copy(
            auditMode = FieldAuditMode.STRICT,
            customRules = listOf(
                CustomFieldRule(
                    id = "U01",
                    name = "禁止 f_ 前缀",
                    type = CustomRuleType.REGEX,
                    dimension = FieldRuleDimension.NAME,
                    severity = FieldRuleSeverity.ERROR,
                    pattern = "^f_",
                    replacement = "",
                    suggestTemplate = "去掉历史遗留 f_ 前缀",
                    reasonTemplate = "项目新规禁止字段以 f_ 开头",
                )
            )
        )
        val res = FieldAuditRuleEngine.dryRun(cfg, FieldAuditDryRunRequest(
            dbType = "MYSQL", tableName = "t_demo", columnName = "f_station_code",
            rawDataType = "varchar(32)", columnComment = "测站编码",
        ))
        assertThat(res.complianceStatus).isEqualTo("NON_COMPLIANT")
        assertThat(res.hitRules.map { it.id }).contains("U01")
        assertThat(res.suggestedName).isEqualTo("station_code")
    }

    @Test
    fun `consistency rules C01 and C03 detect split audit fields and cross-table type mismatch`() {
        val strictCfg = FieldAuditRuleEngine.defaultProfileConfig().copy(auditMode = FieldAuditMode.STRICT)
        val briefs = listOf(
            FieldAuditRuleEngine.TableColumnBrief("系统A", "10.0.0.1", "db.nsy", "t_a", "created_at", "datetime", "DATETIME", null),
            FieldAuditRuleEngine.TableColumnBrief("系统A", "10.0.0.1", "db.nsy", "t_b", "create_time", "datetime", "DATETIME", null),
            FieldAuditRuleEngine.TableColumnBrief("系统A", "10.0.0.1", "db.nsy", "t_a", "station_id", "bigint", "INT", null),
            FieldAuditRuleEngine.TableColumnBrief("系统A", "10.0.0.1", "db.nsy", "t_b", "station_id", "varchar(32)", "STRING", 32),
        )
        val findings = FieldAuditRuleEngine.evaluateConsistency(briefs, strictCfg)
        assertThat(findings.map { it.ruleId }).contains("C01", "C03")
    }

    // ==================== 4. 数据源 IP 匹配与方言模式解析 ====================

    @Test
    fun `matcher resolves datasource by IP and splits db schema by dialect`() {
        val pgDs = DataSourceConfig().apply {
            id = 10L; name = "水利PG"; dbType = DbType.POSTGRESQL
            jdbcUrl = "jdbc:postgresql://172.24.240.99:5432/hyd-ln"; username = "u"
        }
        val m1 = FieldAuditMatcher.matchDatasource("172.24.240.99", "hyd-ln.NSY", listOf(pgDs))
        assertThat(m1.status).isEqualTo("MATCHED")
        assertThat(m1.resolvedDb).isEqualTo("hyd-ln")
        assertThat(m1.resolvedSchema).isEqualTo("NSY")

        val mMiss = FieldAuditMatcher.matchDatasource("10.10.10.10", "hyd-ln.NSY", listOf(pgDs))
        assertThat(mMiss.status).isEqualTo("DS_MISSING")

        val mysqlDs = DataSourceConfig().apply {
            id = 11L; name = "MySQL库"; dbType = DbType.MYSQL
            jdbcUrl = "jdbc:mysql://10.0.0.2:3306/oms_db"; username = "root"
        }
        val m2 = FieldAuditMatcher.matchDatasource("10.0.0.2", "oms_db", listOf(pgDs, mysqlDs))
        assertThat(m2.status).isEqualTo("MATCHED")
        assertThat(m2.resolvedDb).isNull()
        assertThat(m2.resolvedSchema).isEqualTo("oms_db")
    }

    // ==================== 5. Stage 1 分类复核防幻觉解析 ====================

    @Test
    fun `category prompt parser validates judgment and rejects self-suggestion`() {
        val ok = FieldAuditPrompts.parseCategoryResponse(
            """```json
            {"judgment":"不准","suggested_category":"A","reason":"核心测站基础属性"}
            ```""",
            currentCategory = "C",
            validCategories = setOf("A", "B", "C"),
        )
        assertThat(ok.judgment).isEqualTo("不准")
        assertThat(ok.suggestedCategory).isEqualTo("A")

        // 判为不准但建议分类等于原分类 → 拒绝
        assertThatThrownBy {
            FieldAuditPrompts.parseCategoryResponse(
                """{"judgment":"不准","suggested_category":"C","reason":"矛盾"}""",
                currentCategory = "C",
                validCategories = setOf("A", "B", "C"),
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    // ==================== 6. H2 + Flyway V77 端到端:规则方案 CRUD + 双 Excel 导出 ====================

    @Test
    fun `end to end profile CRUD, repository filtering, and dual excel exports`(@TempDir tempDir: Path) {
        val h2Url = "jdbc:h2:file:${tempDir.resolve("dqconfig")};MODE=MySQL;DATABASE_TO_LOWER=TRUE"
        val ds = HikariDataSource(HikariConfig().apply {
            jdbcUrl = h2Url; username = "sa"; password = ""; maximumPoolSize = 2
        })
        try {
            SchemaInit.run(ds, "db/migration")
            val jdbc = Jdbc(ds)
            val profileRepo = FieldAuditProfileRepository(jdbc)
            val auditRepo = FieldAuditRepository(jdbc)
            val profileService = FieldAuditProfileService(profileRepo)
            val exportService = FieldAuditExportService(auditRepo)

            // 1. 默认方案初始化 + 更新 + JSON 导入导出
            profileService.ensureDefaultProfile()
            val def = profileService.getDefault()
            assertThat(def.name).isEqualTo(FieldAuditProfileService.DEFAULT_PROFILE_NAME)

            val (_, json) = profileService.exportJson(def.id)
            val imported = profileService.importJson(json)
            assertThat(imported.profile.isBuiltin).isFalse()

            // 2. 写入一条模拟任务(含 1 张判不准 + 1 张判准及 2 个字段)
            val cats = listOf(FieldAuditCategoryDef("A", "基础数据"), FieldAuditCategoryDef("C", "系统配置"))
            val jobId = auditRepo.insertJob(
                name = "辽宁水文审查", sourceFileName = "input.xlsx", sourceFileRelPath = null,
                profileId = def.id, profileName = def.name, rulesSnapshot = def.config,
                categories = cats, extraHeaders = listOf("是否涉及指标加工"),
                status = "DONE", rawRowCount = 3, skippedNoValueCount = 1,
                totalTables = 2, dsMatchedTables = 2, dsMissingTables = 0,
            )
            auditRepo.insertTablesBatch(jobId, listOf(
                FieldAuditTableItem(
                    0, jobId, 1, "13", "辽宁省洪水预报调度平台", "172.24.240.99", "hyd-ln.NSY",
                    "nsy_basin", "流域信息", "2", "2", "A", "C", mapOf("是否涉及指标加工" to "是"),
                    1L, "PG库", "POSTGRESQL", "hyd-ln", "NSY", "nsy_basin", null,
                    "MATCHED", null, emptyList(), "INACCURATE", "A", "应归为 A 类基础数据",
                    "basin_code(流域编码), basin_name(流域名称)", "PENDING", null, "SKIPPED_CAT", null,
                    0, 0, 0, 0, 0,
                ),
                FieldAuditTableItem(
                    0, jobId, 2, "2", "辽宁省洪水预报调度平台", "172.24.240.99", "hyd-ln.NSY",
                    "api_request_log", "分布式模型api请求", "13", "10", "B", "C", mapOf("是否涉及指标加工" to "否"),
                    1L, "PG库", "POSTGRESQL", "hyd-ln", "NSY", "api_request_log", null,
                    "MATCHED", null, emptyList(), "ACCURATE", null, "符合 C 类日志定义",
                    "request_id, userName", "PENDING", null, "DONE", null,
                    2, 1, 1, 0, 0,
                ),
            ))
            val savedTables = auditRepo.findTablesByJob(jobId)
            // 显式更新分类复核状态与理由(insertTablesBatch 默认只插基础列)
            auditRepo.updateTableCategoryResult(savedTables[0].id, "INACCURATE", "A", "应归为 A 类基础数据", "SKIPPED_CAT")
            auditRepo.updateTableCategoryResult(savedTables[1].id, "ACCURATE", null, "符合 C 类日志定义", "DONE")

            auditRepo.replaceTableFields(jobId, savedTables[1].id, listOf(
                FieldAuditFieldItem(
                    0, jobId, savedTables[1].id, 1, "2", "辽宁省洪水预报调度平台", "172.24.240.99", "hyd-ln.NSY",
                    "C", "api_request_log", "分布式模型api请求", "request_id", "varchar(64)", "STRING", 64, null, null,
                    true, "请求流水号", "COMPLIANT", "OK", "NONE", emptyList(), null, null, "无需修改", "-", "PENDING", null,
                ),
                FieldAuditFieldItem(
                    0, jobId, savedTables[1].id, 2, "2", "辽宁省洪水预报调度平台", "172.24.240.99", "hyd-ln.NSY",
                    "C", "api_request_log", "分布式模型api请求", "userName", "varchar(64)", "STRING", 64, null, null,
                    false, "调用用户", "NON_COMPLIANT", "ERROR", "RULE",
                    listOf(FieldHitRule("R02", "命名风格违规", "NAME", "ERROR", "ERROR", "RULE")), "R02",
                    "user_name", "改名为 user_name", "禁止驼峰命名", "PENDING", null,
                ),
            ))
            auditRepo.refreshTableFieldStats(savedTables[1].id)
            auditRepo.refreshJobCounters(jobId)

            // 3. 验证页面 1 筛选与独立导出 Excel 1(2 Sheet)
            val catPage = auditRepo.queryCategoryIssues(jobId, CategoryIssueFilter(suggestedCategory = listOf("A")))
            assertThat(catPage.total).isEqualTo(1)
            assertThat(catPage.items[0].tableEnName).isEqualTo("nsy_basin")

            val catXls = ByteArrayOutputStream().also { exportService.exportCategoryIssues(jobId, CategoryIssueFilter(), it) }.toByteArray()
            XSSFWorkbook(ByteArrayInputStream(catXls)).use { wb ->
                assertThat(wb.numberOfSheets).isEqualTo(2)
                assertThat(wb.getSheetAt(0).sheetName).isEqualTo("分类不准表清单")
                assertThat(wb.getSheetAt(0).lastRowNum).isEqualTo(1)
                assertThat(wb.getSheetAt(1).sheetName).isEqualTo("复核后分类标准说明")
            }

            // 4. 验证页面 2 多维筛选与独立导出 Excel 2(4 Sheet,不含跨表一致性问题)
            val fieldPage = auditRepo.queryFields(jobId, FieldItemFilter(complianceStatus = "NON_COMPLIANT", ruleCodes = listOf("R02")))
            assertThat(fieldPage.total).isEqualTo(1)
            assertThat(fieldPage.items[0].columnName).isEqualTo("userName")

            val ledgerXls = ByteArrayOutputStream().also { exportService.exportNamingLedger(jobId, FieldItemFilter(), it) }.toByteArray()
            XSSFWorkbook(ByteArrayInputStream(ledgerXls)).use { wb ->
                assertThat(wb.numberOfSheets).isEqualTo(4)
                assertThat(wb.getSheet("跨表一致性问题")).isNull()
                assertThat(wb.getSheet("全量字段明细").lastRowNum).isEqualTo(2) // 全量 2 个字段(规范 + 不规范)
                assertThat(wb.getSheet("表级汇总与匹配状态").lastRowNum).isEqualTo(2)
                assertThat(wb.getSheet("规则与判定标准说明").lastRowNum).isGreaterThan(20)
                val detailHeaders = wb.getSheet("全量字段明细").getRow(0).map { it.toString() }
                assertThat(detailHeaders).noneMatch { it.contains("分类") }.contains("中台表名", "建议注释")
                val tableHeaders = wb.getSheet("表级汇总与匹配状态").getRow(0).map { it.toString() }
                assertThat(tableHeaders).noneMatch { it.contains("分类") }.contains("扫描状态", "异常/备注说明")
                // 分类复核理由也不再透传到「异常/备注说明」
                val noteIdx = tableHeaders.indexOf("异常/备注说明")
                val summarySheet = wb.getSheet("表级汇总与匹配状态")
                assertThat(summarySheet.getRow(1).getCell(noteIdx).toString()).isEmpty()
                assertThat(summarySheet.getRow(2).getCell(noteIdx).toString()).isEmpty()
                // 规范且正常的字段无需人工复核,不能显示为「待处理」
                val detailSheet = wb.getSheet("全量字段明细")
                val nameIdx = detailHeaders.indexOf("字段名")
                val reviewIdx = detailHeaders.indexOf("人工复核状态")
                val reviewByField = (1..detailSheet.lastRowNum).associate {
                    val row = detailSheet.getRow(it)
                    row.getCell(nameIdx).toString() to row.getCell(reviewIdx).toString()
                }
                assertThat(reviewByField["request_id"]).isEqualTo("无需复核")
                assertThat(reviewByField["userName"]).isEqualTo("待处理")
                // 检测概览只保留字段命名检查口径,分类准/不准(及准确率)归独立产物《分类不准表清单》
                val overviewCells = wb.getSheet("检测概览").flatMap { row -> row.map { it.toString() } }
                assertThat(overviewCells.any { it.contains("分类准") }).isFalse()
            }
        } finally {
            ds.close()
        }
    }

    // ==================== 7. 手动选择待检表入口 ====================

    @Test
    fun `manual selection creates MANUAL job with metadata-derived rows`(@TempDir tempDir: Path) {
        val h2Url = "jdbc:h2:file:${tempDir.resolve("dqconfig-manual")};MODE=MySQL;DATABASE_TO_LOWER=TRUE"
        val ds = HikariDataSource(HikariConfig().apply {
            jdbcUrl = h2Url; username = "sa"; password = ""; maximumPoolSize = 2
        })
        try {
            SchemaInit.run(ds, "db/migration")
            val jdbc = Jdbc(ds)
            val auditRepo = FieldAuditRepository(jdbc)
            val profileService = FieldAuditProfileService(FieldAuditProfileRepository(jdbc))
            profileService.ensureDefaultProfile()
            val def = profileService.getDefault()

            val dsRepo = DataSourceRepository(jdbc)
            val dsId = dsRepo.insert(DataSourceConfig().apply {
                name = "测试源"
                dbType = DbType.MYSQL
                jdbcUrl = "jdbc:mysql://127.0.0.1:3307/reservoir_base"
            })
            val tableSystemService = TableSystemService(TableSystemRepository(jdbc))
            tableSystemService.batchSet(dsId, null, "reservoir_base", listOf("reservoir_base_info"), "水库基准系统")

            val metadata = mockk<MetadataService>()
            every { metadata.listTables(dsId, null, "reservoir_base") } returns
                listOf(TableStat("reservoir_base_info", 58L, 49152L, "水库基础信息表", "InnoDB"))
            every {
                metadata.listTableColumns(dsId, null, "reservoir_base", "reservoir_base_info")
            } returns listOf(
                ColumnMeta(
                    name = "dept_code",
                    typeName = "VARCHAR",
                    displayType = "varchar(50)",
                    jdbcType = java.sql.Types.VARCHAR,
                    nullable = true,
                    defaultValue = null,
                    comment = null,
                    primaryKey = false,
                    pkSeq = 0,
                    uniqueIndexFirst = false,
                )
            )

            val aiConfig = mockk<AiConfigService>(relaxed = true)
            every { aiConfig.requireConfig() } returns
                AiConfigService.Config("http://ai.local", "test-key", "test-model", false)
            val prompts = ArrayList<String>()
            val svc = FieldAuditService(
                auditRepo, profileService, dsRepo, metadata, tableSystemService,
                aiConfig, AppConfig(dataDir = tempDir),
                aiChat = { _, _, user, _ ->
                    prompts.add(user)
                    """{"results":[{"column_name":"dept_code","ai_rules":[],"suggested_name":null,"suggested_comment":"部门编码","change_summary":"补充部门编码字段注释","reason":"字段注释为空,由字段名推断"}]}"""
                },
            )
            val detail = svc.createManual(
                FieldAuditManualRequest(
                    name = "手动选择测试",
                    profileId = def.id,
                    scope = "TABLE",
                    tables = listOf(
                        FieldAuditTableRef(
                            datasourceId = dsId,
                            db = null,
                            schema = "reservoir_base",
                            table = "reservoir_base_info",
                        )
                    ),
                )
            )
            assertThat(detail.job.sourceType).isEqualTo("MANUAL")
            assertThat(detail.job.categories).isEmpty()
            assertThat(detail.job.status).isEqualTo("READY")
            assertThat(detail.job.totalTables).isEqualTo(1)
            assertThat(detail.job.dsMatchedTables).isEqualTo(1)

            val table = auditRepo.findTablesByJob(detail.job.id).single()
            assertThat(table.systemName).isEqualTo("水库基准系统")
            assertThat(table.reviewCategory).isEqualTo("手动选择")
            assertThat(table.matchStatus).isEqualTo("MATCHED")
            assertThat(table.datasourceId).isEqualTo(dsId)
            assertThat(table.resolvedSchema).isEqualTo("reservoir_base")
            assertThat(table.tableCnName).isEqualTo("水库基础信息表")
            assertThat(table.tableRowCountRaw).isEqualTo("58")

            // 手动任务跳过分类复核直接跑命名检查:空注释得到 AI 的 suggested_comment 候选
            svc.start(detail.job.id)
            val deadline = System.currentTimeMillis() + 15_000
            var finalJob: FieldAuditJob? = null
            while (System.currentTimeMillis() < deadline) {
                finalJob = auditRepo.findJobById(detail.job.id)
                if (finalJob?.status == "DONE" || finalJob?.status == "FAILED") break
                Thread.sleep(50)
            }
            assertThat(finalJob?.status).isEqualTo("DONE")
            val field = auditRepo.queryFields(detail.job.id, FieldItemFilter(), paged = false).items.single()
            assertThat(field.columnComment).isNull()
            assertThat(field.suggestedComment).isEqualTo("部门编码")
            assertThat(field.changeAdvice).contains("建议补充注释「部门编码」")
            assertThat(prompts.joinToString("\n")).contains("注释: (空)")
        } finally {
            ds.close()
        }
    }

    @Test
    fun `naming prompt requires suggested comment for empty field comment`() {
        val prompt = FieldAuditPrompts.buildNamingSystemPrompt(FieldAuditRuleEngine.defaultProfileConfig(), DbType.MYSQL)
        assertThat(prompt).contains("suggested_comment")
        assertThat(prompt).contains("字段注释为空")
    }

    // ==================== 8. 默认数据源(数据库IP为空的行) ====================

    @Test
    fun `parse allows blank database IP rows with blank database mode`() {
        val bytes = auditWorkbook(
            listOf(
                listOf("系统A", "", "", "stg_default_table", "A"),
                listOf("系统A", "10.0.0.1", "hyd-ln.nsy", "stg_ip_table", "A"),
            )
        )
        val parsed = FieldAuditExcelParser.parse(ByteArrayInputStream(bytes))
        assertThat(parsed.rows).hasSize(2)
        assertThat(parsed.rows[0].dbIp).isEmpty()
        assertThat(parsed.rows[0].dbSchemaRaw).isEmpty()
        assertThat(parsed.rows[1].dbIp).isEqualTo("10.0.0.1")
    }

    @Test
    fun `blank database IP rows match default source while non-blank IP still uses IP logic`(@TempDir tempDir: Path) {
        val h2Url = "jdbc:h2:file:${tempDir.resolve("dqconfig-default-source")};MODE=MySQL;DATABASE_TO_LOWER=TRUE"
        val ds = HikariDataSource(HikariConfig().apply {
            jdbcUrl = h2Url; username = "sa"; password = ""; maximumPoolSize = 2
        })
        try {
            SchemaInit.run(ds, "db/migration")
            val jdbc = Jdbc(ds)
            val auditRepo = FieldAuditRepository(jdbc)
            val profileService = FieldAuditProfileService(FieldAuditProfileRepository(jdbc))
            profileService.ensureDefaultProfile()
            val def = profileService.getDefault()

            val dsRepo = DataSourceRepository(jdbc)
            val defaultDsId = dsRepo.insert(DataSourceConfig().apply {
                name = "默认数据源库"
                dbType = DbType.MYSQL
                jdbcUrl = "jdbc:mysql://10.0.0.1:3306/reservoir_base"
                username = "u"
            })
            val ipDsId = dsRepo.insert(DataSourceConfig().apply {
                name = "IP匹配源"
                dbType = DbType.POSTGRESQL
                jdbcUrl = "jdbc:postgresql://10.0.0.2:5432/hyd-ln"
                username = "u"
            })
            val sqlServerId = dsRepo.insert(DataSourceConfig().apply {
                name = "SQLServer源"
                dbType = DbType.SQLSERVER
                jdbcUrl = "jdbc:sqlserver://10.0.0.3:1433;databaseName=master"
                username = "sa"
            })

            val metadata = mockk<MetadataService>(relaxed = true)
            val aiConfig = mockk<AiConfigService>(relaxed = true)
            val svc = FieldAuditService(
                auditRepo, profileService, dsRepo, metadata,
                TableSystemService(TableSystemRepository(jdbc)), aiConfig,
                AppConfig(dataDir = tempDir), aiChat = { _, _, _, _ -> "" },
            )
            val xlsx = auditWorkbook(
                listOf(
                    listOf("系统A", "", "", "stg_default_table", "A"),
                    listOf("系统B", "10.0.0.2", "hyd-ln.nsy", "stg_ip_table", "B"),
                )
            )

            // 尚未设置默认数据源: 空IP行待匹配; 非空IP行仍走原 IP 匹配逻辑
            val before = svc.importExcel("default-source.xlsx", ByteArrayInputStream(xlsx), def.id)
            assertThat(before.job.status).isEqualTo("PENDING_DS")
            assertThat(before.missingIps).hasSize(1)
            assertThat(before.missingIps[0].dbIp).isEmpty()
            val beforeTables = auditRepo.findTablesByJob(before.job.id)
            val blankBefore = beforeTables.first { it.dbIp.isBlank() }
            assertThat(blankBefore.matchStatus).isEqualTo("DS_MISSING")
            assertThat(blankBefore.matchError).contains("默认数据源")
            val ipBefore = beforeTables.first { it.dbIp == "10.0.0.2" }
            assertThat(ipBefore.matchStatus).isEqualTo("MATCHED")
            assertThat(ipBefore.datasourceId).isEqualTo(ipDsId)
            assertThat(ipBefore.resolvedDb).isEqualTo("hyd-ln")
            assertThat(ipBefore.resolvedSchema).isEqualTo("nsy")

            // 设置默认数据源(一个数据源的某个库/schema), 重新匹配后空IP行命中
            val saved = svc.saveDefaultSource(FieldAuditDefaultSourceRequest(defaultDsId, null, "reservoir_base"))
            assertThat(saved.datasourceId).isEqualTo(defaultDsId)
            assertThat(saved.datasourceName).isEqualTo("默认数据源库")
            assertThat(saved.db).isNull()
            assertThat(saved.schema).isEqualTo("reservoir_base")
            assertThat(svc.getDefaultSource()?.schema).isEqualTo("reservoir_base")

            val after = svc.rematchDatasources(before.job.id)
            assertThat(after.job.status).isEqualTo("READY")
            val afterTables = auditRepo.findTablesByJob(before.job.id)
            val blankAfter = afterTables.first { it.dbIp.isBlank() }
            assertThat(blankAfter.matchStatus).isEqualTo("MATCHED")
            assertThat(blankAfter.datasourceId).isEqualTo(defaultDsId)
            assertThat(blankAfter.dbSchemaRaw).isEqualTo("reservoir_base")
            assertThat(blankAfter.resolvedSchema).isEqualTo("reservoir_base")
            assertThat(afterTables.first { it.dbIp == "10.0.0.2" }.datasourceId).isEqualTo(ipDsId)

            // 新导入直接按默认数据源匹配空IP行, 不再待匹配
            val next = svc.importExcel("default-source-2.xlsx", ByteArrayInputStream(xlsx), def.id)
            assertThat(next.job.status).isEqualTo("READY")
            assertThat(next.job.dsMatchedTables).isEqualTo(2)
            val nextBlank = auditRepo.findTablesByJob(next.job.id).first { it.dbIp.isBlank() }
            assertThat(nextBlank.datasourceId).isEqualTo(defaultDsId)
            assertThat(nextBlank.resolvedSchema).isEqualTo("reservoir_base")

            // 多库方言必须同时选定库和 schema; PG 的库取数据源 URL 默认库
            assertThatThrownBy { svc.saveDefaultSource(FieldAuditDefaultSourceRequest(sqlServerId, null, "dbo")) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("多个库")
            val sqlSaved = svc.saveDefaultSource(FieldAuditDefaultSourceRequest(sqlServerId, "hyd", "dbo"))
            assertThat(sqlSaved.db).isEqualTo("hyd")
            assertThat(sqlSaved.schema).isEqualTo("dbo")
            val pgSaved = svc.saveDefaultSource(FieldAuditDefaultSourceRequest(ipDsId, null, "nsy"))
            assertThat(pgSaved.db).isEqualTo("hyd-ln")
            assertThat(pgSaved.schema).isEqualTo("nsy")

            // 全局只保留一条设置: 后设置覆盖前一条
            assertThat(svc.getDefaultSource()?.datasourceId).isEqualTo(ipDsId)
            assertThatThrownBy { svc.saveDefaultSource(FieldAuditDefaultSourceRequest(999999L, null, "x")) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("数据源不存在")

            // 清除默认数据源后, 空IP行重新回到待匹配
            svc.clearDefaultSource()
            assertThat(svc.getDefaultSource()).isNull()
            val cleared = svc.importExcel("default-source-3.xlsx", ByteArrayInputStream(xlsx), def.id)
            assertThat(auditRepo.findTablesByJob(cleared.job.id).first { it.dbIp.isBlank() }.matchStatus)
                .isEqualTo("DS_MISSING")
        } finally {
            ds.close()
        }
    }

    // ==================== 9. 任务状态机: 暂停中的任务不可再次启动 ====================

    @Test
    fun `PAUSED job start is rejected without spawning another worker`(@TempDir tempDir: Path) {
        val h2Url = "jdbc:h2:file:${tempDir.resolve("dqconfig-paused-start")};MODE=MySQL;DATABASE_TO_LOWER=TRUE"
        val ds = HikariDataSource(HikariConfig().apply {
            jdbcUrl = h2Url; username = "sa"; password = ""; maximumPoolSize = 2
        })
        try {
            SchemaInit.run(ds, "db/migration")
            val jdbc = Jdbc(ds)
            val auditRepo = FieldAuditRepository(jdbc)
            val profileService = FieldAuditProfileService(FieldAuditProfileRepository(jdbc))
            profileService.ensureDefaultProfile()
            val def = profileService.getDefault()
            val dsRepo = DataSourceRepository(jdbc)
            val dsId = dsRepo.insert(DataSourceConfig().apply {
                name = "暂停态测试源"
                dbType = DbType.MYSQL
                jdbcUrl = "jdbc:mysql://127.0.0.1:3307/reservoir_base"
            })
            val metadata = mockk<MetadataService>(relaxed = true)
            every { metadata.listTables(dsId, null, "reservoir_base") } returns emptyList()
            val aiConfig = mockk<AiConfigService>(relaxed = true)
            every { aiConfig.requireConfig() } returns
                AiConfigService.Config("http://ai.local", "test-key", "test-model", false)
            val aiCalls = java.util.concurrent.atomic.AtomicInteger(0)
            val svc = FieldAuditService(
                auditRepo, profileService, dsRepo, metadata,
                TableSystemService(TableSystemRepository(jdbc)), aiConfig,
                AppConfig(dataDir = tempDir),
                aiChat = { _, _, _, _ -> aiCalls.incrementAndGet(); "{}" },
            )
            val detail = svc.createManual(
                FieldAuditManualRequest(
                    name = "暂停态启动回归",
                    profileId = def.id,
                    scope = "TABLE",
                    tables = listOf(
                        FieldAuditTableRef(
                            datasourceId = dsId, db = null, schema = "reservoir_base", table = "t_demo",
                        )
                    ),
                )
            )
            val jobId = detail.job.id
            auditRepo.updateJobStatus(jobId, "PAUSED", "已暂停(等待恢复)")

            // 回归: PAUSED 只能 resume,再次 start 会同时唤醒旧 worker 并提交新 worker 并发执行同一任务
            assertThatThrownBy { svc.start(jobId) }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("不可启动")
            assertThat(auditRepo.findJobById(jobId)?.status).isEqualTo("PAUSED")
            assertThat(aiCalls.get()).isZero()
        } finally {
            ds.close()
        }
    }

    /** 构造一份双 Sheet 测试 Excel(主清单表头固定, 分类 Sheet 提供 A/B 两类) */
    private fun auditWorkbook(rows: List<List<String>>): ByteArray =
        ByteArrayOutputStream().use { out ->
            XSSFWorkbook().use { wb ->
                val main = wb.createSheet("业务数据价值分类")
                val hr = main.createRow(0)
                listOf("系统", "数据库IP", "数据库模式", "中台表名", "复核后分类")
                    .forEachIndexed { i, h -> hr.createCell(i).setCellValue(h) }
                rows.forEachIndexed { idx, vals ->
                    val r = main.createRow(idx + 1)
                    vals.forEachIndexed { i, v -> r.createCell(i).setCellValue(v) }
                }
                val cat = wb.createSheet("复核后分类")
                val cr = cat.createRow(0); cr.createCell(0).setCellValue("分类值"); cr.createCell(1).setCellValue("说明")
                val c1 = cat.createRow(1); c1.createCell(0).setCellValue("A"); c1.createCell(1).setCellValue("说明A")
                val c2 = cat.createRow(2); c2.createCell(0).setCellValue("B"); c2.createCell(1).setCellValue("说明B")
                wb.write(out)
            }
            out.toByteArray()
        }
}
