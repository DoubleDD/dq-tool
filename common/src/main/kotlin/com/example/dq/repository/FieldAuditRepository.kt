package com.example.dq.repository

import com.example.dq.model.*
import com.example.dq.service.FieldAuditRuleEngine
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.sql.ResultSet
import java.sql.Statement
import java.sql.Timestamp
import java.sql.Types
import java.time.LocalDateTime

/**
 * 表分类复核与字段命名规范检查仓储(field_audit_job / table / field / consistency 四表读写)。
 */
class FieldAuditRepository(private val jdbc: Jdbc) {

    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    // ==================== Job ====================

    fun insertJob(
        name: String,
        sourceFileName: String,
        sourceFileRelPath: String?,
        profileId: Long?,
        profileName: String,
        rulesSnapshot: FieldAuditProfileConfig,
        categories: List<FieldAuditCategoryDef>,
        extraHeaders: List<String>,
        status: String,
        rawRowCount: Int,
        skippedNoValueCount: Int,
        totalTables: Int,
        dsMatchedTables: Int,
        dsMissingTables: Int,
        sourceType: String = "EXCEL",
    ): Long {
        val now = Timestamp.valueOf(LocalDateTime.now())
        return jdbc.insert(
            """INSERT INTO field_audit_job (
                   name, source_file_name, source_file_rel_path, profile_id, profile_name,
                   rules_snapshot_json, categories_json, extra_headers_json, status,
                   raw_row_count, skipped_no_value_count, total_tables, ds_matched_tables, ds_missing_tables,
                   source_type, created_at
               ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            name, sourceFileName, sourceFileRelPath, profileId, profileName,
            mapper.writeValueAsString(rulesSnapshot),
            mapper.writeValueAsString(categories),
            mapper.writeValueAsString(extraHeaders),
            status, rawRowCount, skippedNoValueCount, totalTables, dsMatchedTables, dsMissingTables, sourceType, now,
        )
    }

    fun updateJobRelPath(jobId: Long, relPath: String) {
        jdbc.update("UPDATE field_audit_job SET source_file_rel_path = ? WHERE id = ?", relPath, jobId)
    }

    fun findAllJobs(): List<FieldAuditJob> =
        jdbc.query("SELECT * FROM field_audit_job ORDER BY id DESC", mapper = ::mapJob)

    fun findActiveJobs(): List<FieldAuditActiveView> =
        jdbc.query(
            """SELECT id, name, status, stage, done_tables, total_tables,
                      cat_accurate_count, cat_inaccurate_count, started_at, source_type
               FROM field_audit_job
               WHERE status IN ('RUNNING', 'PAUSED')
               ORDER BY id ASC"""
        ) { rs ->
            FieldAuditActiveView(
                id = rs.getLong("id"),
                name = rs.getString("name"),
                status = rs.getString("status"),
                stage = rs.getString("stage"),
                doneTables = rs.getInt("done_tables"),
                totalTables = rs.getInt("total_tables"),
                catAccurateCount = rs.getInt("cat_accurate_count"),
                catInaccurateCount = rs.getInt("cat_inaccurate_count"),
                startedAt = rs.getTimestamp("started_at")?.toLocalDateTime(),
                sourceType = rs.getString("source_type") ?: "EXCEL",
            )
        }

    fun findJobById(id: Long): FieldAuditJob? =
        jdbc.queryOne("SELECT * FROM field_audit_job WHERE id = ?", id, mapper = ::mapJob)

    fun findJobRulesSnapshot(id: Long): FieldAuditProfileConfig? =
        jdbc.queryOne("SELECT rules_snapshot_json FROM field_audit_job WHERE id = ?", id) { rs ->
            runCatching { mapper.readValue(rs.getString(1), FieldAuditProfileConfig::class.java) }.getOrNull()
        }

    fun findJobExtraHeaders(id: Long): List<String> =
        jdbc.queryOne("SELECT extra_headers_json FROM field_audit_job WHERE id = ?", id) { rs ->
            val raw = rs.getString(1)
            if (raw.isNullOrBlank()) emptyList()
            else runCatching { mapper.readValue(raw, object : TypeReference<List<String>>() {}) }.getOrDefault(emptyList())
        } ?: emptyList()

    fun updateJobRulesSnapshot(jobId: Long, profileId: Long?, profileName: String, snapshot: FieldAuditProfileConfig) {
        jdbc.update(
            "UPDATE field_audit_job SET profile_id = ?, profile_name = ?, rules_snapshot_json = ? WHERE id = ?",
            profileId, profileName, mapper.writeValueAsString(snapshot), jobId,
        )
    }

    fun updateJobMatchStats(jobId: Long, status: String, matched: Int, missing: Int) {
        jdbc.update(
            "UPDATE field_audit_job SET status = ?, ds_matched_tables = ?, ds_missing_tables = ? WHERE id = ?",
            status, matched, missing, jobId,
        )
    }

    /** 开始审查的状态机入口:PAUSED 只能走 resume,不能再次 start(否则会唤醒旧 worker 并再提交一个新 worker 并发执行) */
    fun markJobRunning(jobId: Long, stage: String): Int =
        jdbc.update(
            """UPDATE field_audit_job
               SET status = 'RUNNING', stage = ?, started_at = COALESCE(started_at, ?),
                   finished_at = NULL, error_message = NULL
               WHERE id = ? AND status IN ('READY', 'PENDING_DS', 'FAILED', 'DONE')""",
            stage, Timestamp.valueOf(LocalDateTime.now()), jobId,
        )

    fun updateJobStatus(jobId: Long, status: String, stage: String? = null, error: String? = null) {
        val finishedAt = if (status == "DONE" || status == "FAILED") Timestamp.valueOf(LocalDateTime.now()) else null
        if (finishedAt != null) {
            jdbc.update(
                "UPDATE field_audit_job SET status = ?, stage = ?, error_message = ?, finished_at = ? WHERE id = ?",
                status, stage, error, finishedAt, jobId,
            )
        } else {
            jdbc.update(
                "UPDATE field_audit_job SET status = ?, stage = ?, error_message = ? WHERE id = ?",
                status, stage, error, jobId,
            )
        }
    }

    fun updateJobProgress(jobId: Long, doneTables: Int, stage: String?) {
        jdbc.update(
            "UPDATE field_audit_job SET done_tables = ?, stage = ? WHERE id = ?",
            doneTables, stage, jobId,
        )
    }

    fun failRunningOnStartup(): Int =
        jdbc.update(
            """UPDATE field_audit_job
               SET status = 'FAILED', error_message = '服务重启,任务中断', finished_at = ?
               WHERE status IN ('RUNNING', 'PAUSED')""",
            Timestamp.valueOf(LocalDateTime.now()),
        )

    /** 重算任务级所有汇总计数器(单表执行完/人工改判/人工复核/重评后调用,保证统计恒精确) */
    fun refreshJobCounters(jobId: Long) {
        jdbc.tx { conn ->
            var matched = 0
            var missing = 0
            var catAcc = 0
            var catInacc = 0
            var catErr = 0
            conn.prepareStatement(
                """SELECT match_status, category_result FROM field_audit_table WHERE job_id = ?"""
            ).use { ps ->
                ps.setLong(1, jobId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val ms = rs.getString(1)
                        val cr = rs.getString(2)
                        if (ms == "MATCHED") matched++
                        if (ms == "DS_MISSING" || ms == "DS_AMBIGUOUS") missing++
                        when (cr) {
                            "ACCURATE" -> catAcc++
                            "INACCURATE" -> catInacc++
                            "ERROR" -> catErr++
                        }
                    }
                }
            }
            var totalF = 0
            var compF = 0
            var errF = 0
            var warnF = 0
            var exemptF = 0
            conn.prepareStatement(
                """SELECT compliance_status, severity FROM field_audit_field WHERE job_id = ?"""
            ).use { ps ->
                ps.setLong(1, jobId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        totalF++
                        val cs = rs.getString(1)
                        val sev = rs.getString(2)
                        when {
                            cs == "EXEMPT" -> exemptF++
                            cs == "COMPLIANT" -> compF++
                            sev == "ERROR" -> errF++
                            sev == "WARN" -> warnF++
                        }
                    }
                }
            }
            conn.prepareStatement(
                """UPDATE field_audit_job
                   SET ds_matched_tables = ?, ds_missing_tables = ?,
                       cat_accurate_count = ?, cat_inaccurate_count = ?, cat_error_count = ?,
                       total_fields = ?, compliant_fields = ?, error_fields = ?, warn_fields = ?, exempt_fields = ?
                   WHERE id = ?"""
            ).use { ps ->
                ps.setInt(1, matched)
                ps.setInt(2, missing)
                ps.setInt(3, catAcc)
                ps.setInt(4, catInacc)
                ps.setInt(5, catErr)
                ps.setInt(6, totalF)
                ps.setInt(7, compF)
                ps.setInt(8, errF)
                ps.setInt(9, warnF)
                ps.setInt(10, exemptF)
                ps.setLong(11, jobId)
                ps.executeUpdate()
            }
        }
    }

    fun deleteJobCascade(jobId: Long) {
        jdbc.tx { conn ->
            for (tbl in listOf("field_audit_field", "field_audit_consistency", "field_audit_table")) {
                conn.prepareStatement("DELETE FROM $tbl WHERE job_id = ?").use { ps ->
                    ps.setLong(1, jobId)
                    ps.executeUpdate()
                }
            }
            conn.prepareStatement("DELETE FROM field_audit_job WHERE id = ?").use { ps ->
                ps.setLong(1, jobId)
                ps.executeUpdate()
            }
        }
    }

    // ==================== Table Items ====================

    fun insertTablesBatch(jobId: Long, items: List<FieldAuditTableItem>) {
        if (items.isEmpty()) return
        jdbc.tx { conn ->
            conn.prepareStatement(
                """INSERT INTO field_audit_table (
                       job_id, row_order, source_row_no, system_name, db_ip, db_schema_raw,
                       table_en_name, table_cn_name, table_row_count_raw, table_col_count_raw,
                       init_category, review_category, extra_cols_json,
                       datasource_id, datasource_name, db_type, resolved_db, resolved_schema,
                       match_status, match_error, candidate_ds_json, category_result, naming_status
                   ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            ).use { ps ->
                for (it in items) {
                    ps.setLong(1, jobId)
                    ps.setInt(2, it.rowOrder)
                    ps.setString(3, it.sourceRowNo)
                    ps.setString(4, it.systemName)
                    ps.setString(5, it.dbIp)
                    ps.setString(6, it.dbSchemaRaw)
                    ps.setString(7, it.tableEnName)
                    ps.setString(8, it.tableCnName)
                    ps.setString(9, it.tableRowCountRaw)
                    ps.setString(10, it.tableColCountRaw)
                    ps.setString(11, it.initCategory)
                    ps.setString(12, it.reviewCategory)
                    ps.setString(13, if (it.extraCols.isEmpty()) null else mapper.writeValueAsString(it.extraCols))
                    if (it.datasourceId != null) ps.setLong(14, it.datasourceId) else ps.setNull(14, Types.BIGINT)
                    ps.setString(15, it.datasourceName)
                    ps.setString(16, it.dbType)
                    ps.setString(17, it.resolvedDb)
                    ps.setString(18, it.resolvedSchema)
                    ps.setString(19, it.matchStatus)
                    ps.setString(20, it.matchError)
                    ps.setString(21, if (it.candidateDatasources.isEmpty()) null else mapper.writeValueAsString(it.candidateDatasources))
                    ps.setString(22, it.categoryResult)
                    ps.setString(23, it.namingStatus)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    fun findTablesByJob(jobId: Long): List<FieldAuditTableItem> =
        jdbc.query("SELECT * FROM field_audit_table WHERE job_id = ? ORDER BY row_order ASC", jobId, mapper = ::mapTable)

    fun findTableById(id: Long): FieldAuditTableItem? =
        jdbc.queryOne("SELECT * FROM field_audit_table WHERE id = ?", id, mapper = ::mapTable)

    fun findTableColumnsSnapshot(tableItemId: Long): List<ColumnMeta> =
        jdbc.queryOne("SELECT columns_snapshot_json FROM field_audit_table WHERE id = ?", tableItemId) { rs ->
            val raw = rs.getString(1)
            if (raw.isNullOrBlank()) emptyList()
            else runCatching { mapper.readValue(raw, object : TypeReference<List<ColumnMeta>>() {}) }.getOrDefault(emptyList())
        } ?: emptyList()

    fun updateTableMatch(
        itemId: Long,
        datasourceId: Long?,
        datasourceName: String?,
        dbType: String?,
        resolvedDb: String?,
        resolvedSchema: String?,
        matchStatus: String,
        matchError: String?,
        candidates: List<CandidateDatasource>,
    ) {
        jdbc.update(
            """UPDATE field_audit_table
               SET datasource_id = ?, datasource_name = ?, db_type = ?,
                   resolved_db = ?, resolved_schema = ?, match_status = ?, match_error = ?, candidate_ds_json = ?
               WHERE id = ?""",
            datasourceId, datasourceName, dbType, resolvedDb, resolvedSchema,
            matchStatus, matchError,
            if (candidates.isEmpty()) null else mapper.writeValueAsString(candidates),
            itemId,
        )
    }

    /** 空数据库IP的行按默认数据源匹配时,回填原先为空的「数据库模式」文本 */
    fun updateTableDbSchemaRaw(itemId: Long, dbSchemaRaw: String) {
        jdbc.update("UPDATE field_audit_table SET db_schema_raw = ? WHERE id = ?", dbSchemaRaw, itemId)
    }

    fun updateTableRuntimeMeta(
        itemId: Long,
        actualTableName: String?,
        dbTableComment: String?,
        matchStatus: String,
        matchError: String?,
        columnsSummary: String?,
        columnsSnapshot: List<ColumnMeta>?,
    ) {
        jdbc.update(
            """UPDATE field_audit_table
               SET actual_table_name = ?, db_table_comment = ?, match_status = ?, match_error = ?,
                   columns_summary = ?, columns_snapshot_json = ?
               WHERE id = ?""",
            actualTableName, dbTableComment, matchStatus, matchError, columnsSummary,
            columnsSnapshot?.let { mapper.writeValueAsString(it) }, itemId,
        )
    }

    fun updateTableCategoryResult(
        itemId: Long,
        categoryResult: String,
        suggestedCategory: String?,
        categoryReason: String?,
        namingStatus: String,
    ) {
        jdbc.update(
            """UPDATE field_audit_table
               SET category_result = ?, suggested_category = ?, category_reason = ?, naming_status = ?
               WHERE id = ?""",
            categoryResult, suggestedCategory, categoryReason, namingStatus, itemId,
        )
    }

    fun updateTableCategoryReview(
        itemId: Long,
        catReviewStatus: String,
        suggestedCategory: String?,
        remark: String?,
        categoryResultOverride: String? = null,
        namingStatusOverride: String? = null,
    ) {
        if (categoryResultOverride != null && namingStatusOverride != null) {
            jdbc.update(
                """UPDATE field_audit_table
                   SET cat_review_status = ?, suggested_category = ?, cat_review_remark = ?,
                       category_result = ?, naming_status = ?
                   WHERE id = ?""",
                catReviewStatus, suggestedCategory, remark, categoryResultOverride, namingStatusOverride, itemId,
            )
        } else {
            jdbc.update(
                """UPDATE field_audit_table
                   SET cat_review_status = ?, suggested_category = ?, cat_review_remark = ?
                   WHERE id = ?""",
                catReviewStatus, suggestedCategory, remark, itemId,
            )
        }
    }

    fun updateTableNamingSummary(
        itemId: Long,
        namingStatus: String,
        namingError: String?,
        total: Int,
        compliant: Int,
        errorCount: Int,
        warnCount: Int,
        exemptCount: Int,
    ) {
        jdbc.update(
            """UPDATE field_audit_table
               SET naming_status = ?, naming_error = ?,
                   field_total = ?, field_compliant = ?, field_error = ?, field_warn = ?, field_exempt = ?
               WHERE id = ?""",
            namingStatus, namingError, total, compliant, errorCount, warnCount, exemptCount, itemId,
        )
    }

    fun refreshTableFieldStats(tableItemId: Long) {
        var total = 0
        var comp = 0
        var err = 0
        var warn = 0
        var exempt = 0
        jdbc.query("SELECT compliance_status, severity FROM field_audit_field WHERE table_item_id = ?", tableItemId) { rs ->
            total++
            val cs = rs.getString(1)
            val sev = rs.getString(2)
            when {
                cs == "EXEMPT" -> exempt++
                cs == "COMPLIANT" -> comp++
                sev == "ERROR" -> err++
                sev == "WARN" -> warn++
            }
        }
        jdbc.update(
            """UPDATE field_audit_table
               SET field_total = ?, field_compliant = ?, field_error = ?, field_warn = ?, field_exempt = ?
               WHERE id = ?""",
            total, comp, err, warn, exempt, tableItemId,
        )
    }

    // ==================== Page 1: 分类不准表清单查询与筛选 ====================

    fun queryCategoryIssues(jobId: Long, filter: CategoryIssueFilter, paged: Boolean = true): CategoryIssuePage {
        val where = StringBuilder(" WHERE job_id = ? AND category_result = 'INACCURATE'")
        val args = ArrayList<Any?>()
        args.add(jobId)

        filter.systemName?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND system_name = ?")
            args.add(it)
        }
        filter.dbIp?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND db_ip = ?")
            args.add(it)
        }
        filter.dbSchema?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND db_schema_raw = ?")
            args.add(it)
        }
        if (filter.reviewCategory.isNotEmpty()) {
            where.append(" AND review_category IN (").append(filter.reviewCategory.joinToString(",") { "?" }).append(")")
            args.addAll(filter.reviewCategory)
        }
        if (filter.suggestedCategory.isNotEmpty()) {
            where.append(" AND suggested_category IN (").append(filter.suggestedCategory.joinToString(",") { "?" }).append(")")
            args.addAll(filter.suggestedCategory)
        }
        filter.catReviewStatus?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND cat_review_status = ?")
            args.add(it)
        }
        filter.keyword?.trim()?.takeIf { it.isNotEmpty() }?.let { kw ->
            val like = "%${kw.lowercase()}%"
            where.append(" AND (LOWER(table_en_name) LIKE ? OR LOWER(COALESCE(table_cn_name,'')) LIKE ? OR LOWER(COALESCE(category_reason,'')) LIKE ?)")
            args.add(like); args.add(like); args.add(like)
        }

        val orderCol = when (filter.sortBy) {
            "tableEnName" -> "table_en_name"
            "reviewCategory" -> "review_category"
            "suggestedCategory" -> "suggested_category"
            "systemName" -> "system_name"
            "rowCount" -> "CAST(NULLIF(REGEXP_REPLACE(COALESCE(table_row_count_raw,''),'[^0-9]',''),'') AS BIGINT)"
            else -> "row_order"
        }
        val orderDir = if (filter.sortDir.equals("desc", ignoreCase = true)) "DESC" else "ASC"

        val total = jdbc.queryOne("SELECT COUNT(*) FROM field_audit_table$where", *args.toTypedArray()) { it.getLong(1) } ?: 0L
        val items = if (paged) {
            val page = filter.page.coerceAtLeast(1)
            val size = filter.size.coerceIn(1, 500)
            val offset = (page - 1) * size
            val qArgs = ArrayList(args).apply { add(size); add(offset) }
            jdbc.query(
                "SELECT * FROM field_audit_table$where ORDER BY $orderCol $orderDir, id ASC LIMIT ? OFFSET ?",
                *qArgs.toTypedArray(),
                mapper = ::mapTable,
            )
        } else {
            jdbc.query(
                "SELECT * FROM field_audit_table$where ORDER BY $orderCol $orderDir, id ASC",
                *args.toTypedArray(),
                mapper = ::mapTable,
            )
        }

        val facets = queryCategoryFacets(jobId)
        return CategoryIssuePage(total, items, facets)
    }

    private fun queryCategoryFacets(jobId: Long): CategoryIssueFacets {
        val sys = LinkedHashSet<String>()
        val ips = LinkedHashSet<String>()
        val schemas = LinkedHashSet<String>()
        val revCats = LinkedHashSet<String>()
        val sugCats = LinkedHashSet<String>()
        jdbc.query(
            """SELECT system_name, db_ip, db_schema_raw, review_category, suggested_category
               FROM field_audit_table WHERE job_id = ? AND category_result = 'INACCURATE' ORDER BY row_order ASC""",
            jobId,
        ) { rs ->
            rs.getString(1)?.takeIf { it.isNotBlank() }?.let(sys::add)
            rs.getString(2)?.takeIf { it.isNotBlank() }?.let(ips::add)
            rs.getString(3)?.takeIf { it.isNotBlank() }?.let(schemas::add)
            rs.getString(4)?.takeIf { it.isNotBlank() }?.let(revCats::add)
            rs.getString(5)?.takeIf { it.isNotBlank() }?.let(sugCats::add)
        }
        return CategoryIssueFacets(sys.toList(), ips.toList(), schemas.toList(), revCats.toList(), sugCats.toList())
    }

    // ==================== Fields (Page 2: 全量字段明细) ====================

    fun replaceTableFields(jobId: Long, tableItemId: Long, fields: List<FieldAuditFieldItem>) {
        jdbc.tx { conn ->
            conn.prepareStatement("DELETE FROM field_audit_field WHERE job_id = ? AND table_item_id = ?").use { ps ->
                ps.setLong(1, jobId)
                ps.setLong(2, tableItemId)
                ps.executeUpdate()
            }
            if (fields.isEmpty()) return@tx
            conn.prepareStatement(
                """INSERT INTO field_audit_field (
                       job_id, table_item_id, ordinal_position, source_row_no, system_name, db_ip, db_schema_raw,
                       review_category, table_en_name, table_cn_name, column_name, raw_data_type, logical_type,
                       col_length, col_precision, col_scale, is_primary_key, column_comment,
                       compliance_status, severity, detect_source, hit_rules_json, hit_rule_codes,
                       suggested_name, change_advice, reason, review_status, review_remark, suggested_comment
                   ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            ).use { ps ->
                for (f in fields) {
                    ps.setLong(1, jobId)
                    ps.setLong(2, tableItemId)
                    ps.setInt(3, f.ordinalPosition)
                    ps.setString(4, f.sourceRowNo)
                    ps.setString(5, f.systemName)
                    ps.setString(6, f.dbIp)
                    ps.setString(7, f.dbSchemaRaw)
                    ps.setString(8, f.reviewCategory)
                    ps.setString(9, f.tableEnName)
                    ps.setString(10, f.tableCnName)
                    ps.setString(11, f.columnName)
                    ps.setString(12, f.rawDataType)
                    ps.setString(13, f.logicalType)
                    if (f.colLength != null) ps.setInt(14, f.colLength) else ps.setNull(14, Types.INTEGER)
                    if (f.colPrecision != null) ps.setInt(15, f.colPrecision) else ps.setNull(15, Types.INTEGER)
                    if (f.colScale != null) ps.setInt(16, f.colScale) else ps.setNull(16, Types.INTEGER)
                    ps.setBoolean(17, f.isPrimaryKey)
                    ps.setString(18, f.columnComment)
                    ps.setString(19, f.complianceStatus)
                    ps.setString(20, f.severity)
                    ps.setString(21, f.detectSource)
                    ps.setString(22, mapper.writeValueAsString(f.hitRules))
                    ps.setString(23, f.hitRuleCodes)
                    ps.setString(24, f.suggestedName)
                    ps.setString(25, f.changeAdvice)
                    ps.setString(26, f.reason)
                    ps.setString(27, f.reviewStatus)
                    ps.setString(28, f.reviewRemark)
                    ps.setString(29, f.suggestedComment)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    fun deleteTableFields(jobId: Long, tableItemId: Long) {
        jdbc.update("DELETE FROM field_audit_field WHERE job_id = ? AND table_item_id = ?", jobId, tableItemId)
    }

    fun findFieldById(id: Long): FieldAuditFieldItem? =
        jdbc.queryOne("SELECT * FROM field_audit_field WHERE id = ?", id, mapper = ::mapField)

    fun updateFieldReview(
        fieldId: Long,
        reviewStatus: String,
        complianceStatus: String,
        severity: String,
        detectSource: String,
        suggestedName: String?,
        changeAdvice: String?,
        remark: String?,
        suggestedComment: String? = null,
    ) {
        jdbc.update(
            """UPDATE field_audit_field
               SET review_status = ?, compliance_status = ?, severity = ?, detect_source = ?,
                   suggested_name = ?, change_advice = ?, review_remark = ?, suggested_comment = ?
               WHERE id = ?""",
            reviewStatus, complianceStatus, severity, detectSource, suggestedName, changeAdvice, remark,
            suggestedComment, fieldId,
        )
    }

    fun queryFields(jobId: Long, filter: FieldItemFilter, paged: Boolean = true): FieldItemPage {
        val where = StringBuilder(" WHERE job_id = ?")
        val args = ArrayList<Any?>()
        args.add(jobId)

        filter.systemName?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND system_name = ?")
            args.add(it)
        }
        filter.dbIp?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND db_ip = ?")
            args.add(it)
        }
        filter.dbSchema?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND db_schema_raw = ?")
            args.add(it)
        }
        if (filter.reviewCategory.isNotEmpty()) {
            where.append(" AND review_category IN (").append(filter.reviewCategory.joinToString(",") { "?" }).append(")")
            args.addAll(filter.reviewCategory)
        }
        filter.tableName?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND LOWER(table_en_name) = ?")
            args.add(it.lowercase())
        }
        filter.complianceStatus?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND compliance_status = ?")
            args.add(it)
        }
        filter.severity?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND severity = ?")
            args.add(it)
        }
        if (filter.ruleCodes.isNotEmpty()) {
            val sub = filter.ruleCodes.joinToString(" OR ") { "CONCAT(',', COALESCE(hit_rule_codes,''), ',') LIKE ?" }
            where.append(" AND (").append(sub).append(")")
            filter.ruleCodes.forEach { args.add("%,$it,%") }
        }
        filter.detectSource?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND detect_source = ?")
            args.add(it)
        }
        filter.reviewStatus?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND review_status = ?")
            args.add(it)
        }
        filter.keyword?.trim()?.takeIf { it.isNotEmpty() }?.let { kw ->
            val like = "%${kw.lowercase()}%"
            where.append(
                """ AND (LOWER(column_name) LIKE ? OR LOWER(COALESCE(column_comment,'')) LIKE ?
                    OR LOWER(COALESCE(suggested_name,'')) LIKE ? OR LOWER(COALESCE(change_advice,'')) LIKE ?
                    OR LOWER(COALESCE(reason,'')) LIKE ? OR LOWER(table_en_name) LIKE ?)"""
            )
            repeat(6) { args.add(like) }
        }

        val orderCol = when (filter.sortBy) {
            "tableEnName" -> "table_en_name, ordinal_position"
            "columnName" -> "column_name"
            "severity" -> "CASE severity WHEN 'ERROR' THEN 3 WHEN 'WARN' THEN 2 WHEN 'INFO' THEN 1 ELSE 0 END"
            "complianceStatus" -> "compliance_status"
            else -> "table_item_id, ordinal_position"
        }
        val orderDir = if (filter.sortDir.equals("desc", ignoreCase = true)) "DESC" else "ASC"

        val total = jdbc.queryOne("SELECT COUNT(*) FROM field_audit_field$where", *args.toTypedArray()) { it.getLong(1) } ?: 0L
        val items = if (paged) {
            val page = filter.page.coerceAtLeast(1)
            val size = filter.size.coerceIn(1, 500)
            val offset = (page - 1) * size
            val qArgs = ArrayList(args).apply { add(size); add(offset) }
            jdbc.query(
                "SELECT * FROM field_audit_field$where ORDER BY $orderCol $orderDir, id ASC LIMIT ? OFFSET ?",
                *qArgs.toTypedArray(),
                mapper = ::mapField,
            )
        } else {
            jdbc.query(
                "SELECT * FROM field_audit_field$where ORDER BY $orderCol $orderDir, id ASC",
                *args.toTypedArray(),
                mapper = ::mapField,
            )
        }

        val facets = queryFieldFacets(jobId)
        return FieldItemPage(total, items, facets)
    }

    private fun queryFieldFacets(jobId: Long): FieldItemFacets {
        val sys = LinkedHashSet<String>()
        val ips = LinkedHashSet<String>()
        val schemas = LinkedHashSet<String>()
        val cats = LinkedHashSet<String>()
        val tables = LinkedHashSet<String>()
        val ruleCodes = LinkedHashSet<String>()
        jdbc.query(
            """SELECT system_name, db_ip, db_schema_raw, review_category, table_en_name, hit_rule_codes
               FROM field_audit_field WHERE job_id = ? ORDER BY table_item_id ASC, ordinal_position ASC""",
            jobId,
        ) { rs ->
            rs.getString(1)?.takeIf { it.isNotBlank() }?.let(sys::add)
            rs.getString(2)?.takeIf { it.isNotBlank() }?.let(ips::add)
            rs.getString(3)?.takeIf { it.isNotBlank() }?.let(schemas::add)
            rs.getString(4)?.takeIf { it.isNotBlank() }?.let(cats::add)
            rs.getString(5)?.takeIf { it.isNotBlank() }?.let(tables::add)
            rs.getString(6)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.forEach(ruleCodes::add)
        }
        return FieldItemFacets(sys.toList(), ips.toList(), schemas.toList(), cats.toList(), tables.toList(), ruleCodes.sorted())
    }

    fun findAllFieldBriefsForConsistency(jobId: Long): List<FieldAuditRuleEngine.TableColumnBrief> =
        jdbc.query(
            """SELECT system_name, db_ip, db_schema_raw, table_en_name, column_name,
                      COALESCE(raw_data_type,''), COALESCE(logical_type,'OTHER'), col_length
               FROM field_audit_field WHERE job_id = ?""",
            jobId,
        ) { rs ->
            FieldAuditRuleEngine.TableColumnBrief(
                systemName = rs.getString(1),
                dbIp = rs.getString(2),
                dbSchemaRaw = rs.getString(3),
                tableEnName = rs.getString(4),
                columnName = rs.getString(5),
                rawDataType = rs.getString(6),
                logicalType = rs.getString(7),
                colLength = rs.getObject(8)?.let { (it as Number).toInt() },
            )
        }

    // ==================== Consistency ====================

    fun replaceConsistency(jobId: Long, items: List<FieldAuditRuleEngine.ConsistencyFinding>) {
        jdbc.tx { conn ->
            conn.prepareStatement("DELETE FROM field_audit_consistency WHERE job_id = ?").use { ps ->
                ps.setLong(1, jobId)
                ps.executeUpdate()
            }
            if (items.isEmpty()) return@tx
            conn.prepareStatement(
                """INSERT INTO field_audit_consistency (
                       job_id, system_name, db_ip, db_schema_raw, rule_id, rule_name, severity,
                       concept_or_column, table_count, tables_json, detail_text, suggestion, reason
                   ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            ).use { ps ->
                for (it in items) {
                    ps.setLong(1, jobId)
                    ps.setString(2, it.systemName)
                    ps.setString(3, it.dbIp)
                    ps.setString(4, it.dbSchemaRaw)
                    ps.setString(5, it.ruleId)
                    ps.setString(6, it.ruleName)
                    ps.setString(7, it.severity)
                    ps.setString(8, it.conceptOrColumn)
                    ps.setInt(9, it.tables.size)
                    ps.setString(10, mapper.writeValueAsString(it.tables))
                    ps.setString(11, it.detailText)
                    ps.setString(12, it.suggestion)
                    ps.setString(13, it.reason)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    fun findConsistencyByJob(jobId: Long): List<FieldAuditConsistencyItem> =
        jdbc.query("SELECT * FROM field_audit_consistency WHERE job_id = ? ORDER BY id ASC", jobId) { rs ->
            val tables = runCatching {
                mapper.readValue(rs.getString("tables_json"), object : TypeReference<List<String>>() {})
            }.getOrDefault(emptyList())
            FieldAuditConsistencyItem(
                id = rs.getLong("id"),
                jobId = rs.getLong("job_id"),
                systemName = rs.getString("system_name"),
                dbIp = rs.getString("db_ip"),
                dbSchemaRaw = rs.getString("db_schema_raw"),
                ruleId = rs.getString("rule_id"),
                ruleName = rs.getString("rule_name"),
                severity = rs.getString("severity"),
                conceptOrColumn = rs.getString("concept_or_column"),
                tableCount = rs.getInt("table_count"),
                tables = tables,
                detailText = rs.getString("detail_text"),
                suggestion = rs.getString("suggestion"),
                reason = rs.getString("reason"),
            )
        }

    // ==================== 统计聚合(概览页 + 导出 Sheet 1) ====================

    fun computeSystemStats(jobId: Long): List<SystemAuditStat> {
        val tables = findTablesByJob(jobId)
        val bySys = tables.groupBy { it.systemName }
        return bySys.entries.map { (sys, list) ->
            SystemAuditStat(
                systemName = sys,
                totalTables = list.size,
                catAccurate = list.count { it.categoryResult == "ACCURATE" },
                catInaccurate = list.count { it.categoryResult == "INACCURATE" },
                totalFields = list.sumOf { it.fieldTotal },
                compliantFields = list.sumOf { it.fieldCompliant },
                errorFields = list.sumOf { it.fieldError },
                warnFields = list.sumOf { it.fieldWarn },
                exemptFields = list.sumOf { it.fieldExempt },
            )
        }
    }

    fun computeRuleTopStats(jobId: Long, limit: Int = 10): List<RuleHitStat> {
        val counts = LinkedHashMap<String, Triple<String, String, Int>>()
        jdbc.query("SELECT hit_rules_json FROM field_audit_field WHERE job_id = ? AND hit_rules_json IS NOT NULL", jobId) { rs ->
            val raw = rs.getString(1) ?: return@query
            val hits = runCatching {
                mapper.readValue(raw, object : TypeReference<List<FieldHitRule>>() {})
            }.getOrDefault(emptyList())
            for (h in hits) {
                val cur = counts[h.id]
                counts[h.id] = Triple(h.name, h.effectiveSeverity, (cur?.third ?: 0) + 1)
            }
        }
        return counts.entries
            .sortedByDescending { it.value.third }
            .take(limit)
            .map { (id, v) -> RuleHitStat(id, v.first, v.second, v.third) }
    }

    // ==================== 默认数据源设置(单行 id=1) ====================

    fun findDefaultSource(): FieldAuditDefaultSourceSetting? =
        jdbc.queryOne("SELECT * FROM field_audit_default_source WHERE id = 1") { rs ->
            FieldAuditDefaultSourceSetting(
                datasourceId = rs.getLong("datasource_id"),
                db = rs.getString("db_name"),
                schema = rs.getString("schema_name"),
                updatedAt = rs.getTimestamp("updated_at")?.toLocalDateTime(),
            )
        }

    /** 保存默认数据源设置(全局只留一条:UPDATE 命中 0 行时插入 id=1) */
    fun saveDefaultSource(datasourceId: Long, db: String?, schema: String) {
        val now = Timestamp.valueOf(LocalDateTime.now())
        val n = jdbc.update(
            """UPDATE field_audit_default_source
               SET datasource_id = ?, db_name = ?, schema_name = ?, updated_at = ?
               WHERE id = 1""",
            datasourceId, db, schema, now,
        )
        if (n == 0) {
            jdbc.update(
                """INSERT INTO field_audit_default_source
                   (id, datasource_id, db_name, schema_name, updated_at) VALUES (1, ?, ?, ?, ?)""",
                datasourceId, db, schema, now,
            )
        }
    }

    fun clearDefaultSource() {
        jdbc.update("DELETE FROM field_audit_default_source WHERE id = 1")
    }

    // ==================== Row Mappers ====================

    private fun mapJob(rs: ResultSet): FieldAuditJob {
        val cats = runCatching {
            mapper.readValue(rs.getString("categories_json"), object : TypeReference<List<FieldAuditCategoryDef>>() {})
        }.getOrDefault(emptyList())
        return FieldAuditJob(
            id = rs.getLong("id"),
            name = rs.getString("name"),
            sourceFileName = rs.getString("source_file_name"),
            sourceFileRelPath = rs.getString("source_file_rel_path"),
            profileId = rs.getObject("profile_id")?.let { (it as Number).toLong() },
            profileName = rs.getString("profile_name"),
            categories = cats,
            status = rs.getString("status"),
            stage = rs.getString("stage"),
            rawRowCount = rs.getInt("raw_row_count"),
            skippedNoValueCount = rs.getInt("skipped_no_value_count"),
            totalTables = rs.getInt("total_tables"),
            doneTables = rs.getInt("done_tables"),
            dsMatchedTables = rs.getInt("ds_matched_tables"),
            dsMissingTables = rs.getInt("ds_missing_tables"),
            catAccurateCount = rs.getInt("cat_accurate_count"),
            catInaccurateCount = rs.getInt("cat_inaccurate_count"),
            catErrorCount = rs.getInt("cat_error_count"),
            totalFields = rs.getInt("total_fields"),
            compliantFields = rs.getInt("compliant_fields"),
            errorFields = rs.getInt("error_fields"),
            warnFields = rs.getInt("warn_fields"),
            exemptFields = rs.getInt("exempt_fields"),
            errorMessage = rs.getString("error_message"),
            createdAt = rs.getTimestamp("created_at").toLocalDateTime(),
            startedAt = rs.getTimestamp("started_at")?.toLocalDateTime(),
            finishedAt = rs.getTimestamp("finished_at")?.toLocalDateTime(),
            sourceType = rs.getString("source_type") ?: "EXCEL",
        )
    }

    private fun mapTable(rs: ResultSet): FieldAuditTableItem {
        val extras = rs.getString("extra_cols_json")?.takeIf { it.isNotBlank() }?.let {
            runCatching { mapper.readValue(it, object : TypeReference<LinkedHashMap<String, String>>() {}) }.getOrNull()
        } ?: emptyMap()
        val cands = rs.getString("candidate_ds_json")?.takeIf { it.isNotBlank() }?.let {
            runCatching { mapper.readValue(it, object : TypeReference<List<CandidateDatasource>>() {}) }.getOrNull()
        } ?: emptyList()
        return FieldAuditTableItem(
            id = rs.getLong("id"),
            jobId = rs.getLong("job_id"),
            rowOrder = rs.getInt("row_order"),
            sourceRowNo = rs.getString("source_row_no"),
            systemName = rs.getString("system_name"),
            dbIp = rs.getString("db_ip"),
            dbSchemaRaw = rs.getString("db_schema_raw"),
            tableEnName = rs.getString("table_en_name"),
            tableCnName = rs.getString("table_cn_name"),
            tableRowCountRaw = rs.getString("table_row_count_raw"),
            tableColCountRaw = rs.getString("table_col_count_raw"),
            initCategory = rs.getString("init_category"),
            reviewCategory = rs.getString("review_category"),
            extraCols = extras,
            datasourceId = rs.getObject("datasource_id")?.let { (it as Number).toLong() },
            datasourceName = rs.getString("datasource_name"),
            dbType = rs.getString("db_type"),
            resolvedDb = rs.getString("resolved_db"),
            resolvedSchema = rs.getString("resolved_schema"),
            actualTableName = rs.getString("actual_table_name"),
            dbTableComment = rs.getString("db_table_comment"),
            matchStatus = rs.getString("match_status"),
            matchError = rs.getString("match_error"),
            candidateDatasources = cands,
            categoryResult = rs.getString("category_result"),
            suggestedCategory = rs.getString("suggested_category"),
            categoryReason = rs.getString("category_reason"),
            columnsSummary = rs.getString("columns_summary"),
            catReviewStatus = rs.getString("cat_review_status"),
            catReviewRemark = rs.getString("cat_review_remark"),
            namingStatus = rs.getString("naming_status"),
            namingError = rs.getString("naming_error"),
            fieldTotal = rs.getInt("field_total"),
            fieldCompliant = rs.getInt("field_compliant"),
            fieldError = rs.getInt("field_error"),
            fieldWarn = rs.getInt("field_warn"),
            fieldExempt = rs.getInt("field_exempt"),
        )
    }

    private fun mapField(rs: ResultSet): FieldAuditFieldItem {
        val hits = rs.getString("hit_rules_json")?.takeIf { it.isNotBlank() }?.let {
            runCatching { mapper.readValue(it, object : TypeReference<List<FieldHitRule>>() {}) }.getOrNull()
        } ?: emptyList()
        return FieldAuditFieldItem(
            id = rs.getLong("id"),
            jobId = rs.getLong("job_id"),
            tableItemId = rs.getLong("table_item_id"),
            ordinalPosition = rs.getInt("ordinal_position"),
            sourceRowNo = rs.getString("source_row_no"),
            systemName = rs.getString("system_name"),
            dbIp = rs.getString("db_ip"),
            dbSchemaRaw = rs.getString("db_schema_raw"),
            reviewCategory = rs.getString("review_category"),
            tableEnName = rs.getString("table_en_name"),
            tableCnName = rs.getString("table_cn_name"),
            columnName = rs.getString("column_name"),
            rawDataType = rs.getString("raw_data_type"),
            logicalType = rs.getString("logical_type"),
            colLength = rs.getObject("col_length")?.let { (it as Number).toInt() },
            colPrecision = rs.getObject("col_precision")?.let { (it as Number).toInt() },
            colScale = rs.getObject("col_scale")?.let { (it as Number).toInt() },
            isPrimaryKey = rs.getBoolean("is_primary_key"),
            columnComment = rs.getString("column_comment"),
            complianceStatus = rs.getString("compliance_status"),
            severity = rs.getString("severity"),
            detectSource = rs.getString("detect_source"),
            hitRules = hits,
            hitRuleCodes = rs.getString("hit_rule_codes"),
            suggestedName = rs.getString("suggested_name"),
            changeAdvice = rs.getString("change_advice"),
            reason = rs.getString("reason"),
            reviewStatus = rs.getString("review_status"),
            reviewRemark = rs.getString("review_remark"),
            suggestedComment = rs.getString("suggested_comment"),
        )
    }
}
