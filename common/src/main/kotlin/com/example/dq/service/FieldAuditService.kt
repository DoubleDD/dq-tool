package com.example.dq.service

import com.example.dq.config.AppConfig
import com.example.dq.dialect.DialectFactory
import com.example.dq.model.*
import com.example.dq.repository.DataSourceRepository
import com.example.dq.repository.FieldAuditRepository
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/**
 * 表分类复核与字段命名规范检查核心编排服务:
 * 1. 导入双 Sheet Excel → 跳过「无价值」→ 按 IP 匹配现有数据源 → 落任务(PENDING_DS / READY);
 * 2. 缺失数据源时支持用户在页面就地新增数据源后重新匹配(rematch),多源命中支持手工绑定(bindDatasources);
 * 3. 后台异步执行(固定 2 线程池,支持暂停/恢复):
 *    - 逐表拉取字段结构(复用 MetadataService 缓存优先 + 8 方言);
 *    - Stage 1(前置闸门): 调用大模型依据「复核后分类」Sheet 提示词判定「准 / 不准」;
 *      - 判「不准」→ 记录建议分类与理由,短路跳过命名检查(进入独立导出产物 A);
 *      - 判「准」→ Stage 2a 确定性规则引擎 + Stage 2b AI 命名语义审查(含推荐名闭环自检),落全量字段明细(进入独立导出产物 B);
 *    - 全部表完成后执行跨表一致性聚合(C01~C03);
 * 4. 人工复核闭环:支持人工改判分类(改判为「准」可一键补跑单表命名检查)、人工修改/豁免字段(可选沉淀白名单)、按最新规则重评确定性规则。
 */
class FieldAuditService(
    private val repo: FieldAuditRepository,
    private val profileService: FieldAuditProfileService,
    private val dataSourceRepo: DataSourceRepository,
    private val metadataService: MetadataService,
    private val tableSystemService: TableSystemService,
    private val aiConfigService: AiConfigService,
    private val config: AppConfig,
    /** 大模型调用点(可注入 fake 便于单测): (aiConfig, systemPrompt, userPrompt, scene) -> 响应文本 */
    private val aiChat: (AiConfigService.Config, String, String, AiScene) -> String,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "field-audit-worker").apply { isDaemon = true }
    }

    /** 暂停/恢复协作锁 */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val pauseLock = Object()

    /** 运行中任务暂停标志(jobId -> paused) */
    private val pausedJobs = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()

    /** 被取消/删除的任务标记 */
    private val cancelledJobs = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    private class TaskCancelledException : RuntimeException()

    /** 手动选择待检表时占位的复核后分类值(不做分类复核) */
    private val manualReviewCategory = "手动选择"

    /** 手动选择时解析过程中的一张目标表 */
    private data class ManualTarget(
        val datasource: DataSourceConfig,
        val db: String?,
        val schema: String,
        val table: String,
        val comment: String? = null,
        val estRows: Long? = null,
    )

    /** 服务重启恢复:残留 RUNNING / PAUSED 置为 FAILED(PENDING_DS / READY 保留) */
    fun recoverUnfinished() {
        profileService.ensureDefaultProfile()
        val n = repo.failRunningOnStartup()
        if (n > 0) log.warn("服务重启,{} 个进行中的字段规范检查任务已置为失败", n)
    }

    // ==================== 默认数据源设置 ====================

    /** 当前默认数据源设置;未设置返回 null,已设置但数据源被删除时 exists=false */
    fun getDefaultSource(): FieldAuditDefaultSourceView? {
        val setting = repo.findDefaultSource() ?: return null
        val ds = dataSourceRepo.findById(setting.datasourceId)
        return FieldAuditDefaultSourceView(
            datasourceId = setting.datasourceId,
            datasourceName = ds?.name,
            dbType = ds?.dbType?.name,
            db = setting.db,
            schema = setting.schema,
            exists = ds != null,
            updatedAt = setting.updatedAt,
        )
    }

    /**
     * 保存默认数据源设置:全局单条,只能设置一个数据源的某个库/schema。
     * 选择器回传原始 (datasourceId, db, schema),这里按方言解析成实际 (resolvedDb, resolvedSchema) 落库。
     */
    fun saveDefaultSource(req: FieldAuditDefaultSourceRequest): FieldAuditDefaultSourceView {
        val ds = dataSourceRepo.findById(req.datasourceId)
            ?: throw IllegalArgumentException("数据源不存在: ${req.datasourceId}")
        val dbType = ds.dbType ?: throw IllegalArgumentException("数据源「${ds.name}」缺少数据库类型")
        val schema = req.schema.trim()
        if (schema.isEmpty()) throw IllegalArgumentException("请选择要设为默认的库/schema")
        val db = req.db?.trim()?.takeIf { it.isNotEmpty() }
        val dialect = DialectFactory.get(dbType)
        if (dialect.supportsMultiDatabase() && db == null) {
            throw IllegalArgumentException("该数据源有多个库,请选择具体的库和 schema")
        }
        val addr = DatasourceKeyMatcher.addressOf(ds)
        val rawMode = when {
            dialect.schemaIsCatalog() -> schema
            db != null -> "$db.$schema"
            else -> schema
        }
        val (resolvedDb, resolvedSchema) = FieldAuditMatcher.resolveDbAndSchema(dbType, addr?.database, rawMode)
        if (resolvedSchema.isBlank()) throw IllegalArgumentException("请选择要设为默认的库/schema")
        repo.saveDefaultSource(ds.id!!, resolvedDb, resolvedSchema)
        return getDefaultSource() ?: throw IllegalStateException("保存默认数据源后读取失败")
    }

    /** 清除默认数据源设置(数据库IP为空的行恢复为待匹配) */
    fun clearDefaultSource() {
        repo.clearDefaultSource()
    }

    /** 数据库IP为空的行改用默认数据源(默认数据源的库/schema);未设置或数据源已删除时保持待匹配 */
    private fun matchByDefaultSource(
        defaultSource: FieldAuditDefaultSourceView?,
        allDatasources: List<DataSourceConfig>,
    ): FieldAuditMatcher.MatchOutcome {
        if (defaultSource == null) {
            return FieldAuditMatcher.MatchOutcome(
                status = "DS_MISSING",
                error = "数据库IP为空且尚未设置默认数据源,请点击「默认数据源」设置后重新匹配",
            )
        }
        val ds = allDatasources.firstOrNull { it.id == defaultSource.datasourceId }
        if (ds == null) {
            return FieldAuditMatcher.MatchOutcome(
                status = "DS_MISSING",
                error = "已设置的默认数据源不存在(可能已被删除),请重新设置「默认数据源」后重新匹配",
            )
        }
        return FieldAuditMatcher.MatchOutcome(
            status = "MATCHED",
            datasource = ds,
            resolvedDb = defaultSource.db,
            resolvedSchema = defaultSource.schema,
        )
    }

    /** 数据库IP为空的行按默认数据源匹配时,原「数据库模式」为空则回填默认数据源的库/schema 文本 */
    private fun fillDefaultDbSchemaRaw(dbIp: String, raw: String, outcome: FieldAuditMatcher.MatchOutcome): String {
        if (dbIp.isNotBlank() || raw.isNotBlank() || outcome.status != "MATCHED") return raw
        val schema = outcome.resolvedSchema.orEmpty()
        return if (!outcome.resolvedDb.isNullOrBlank()) "${outcome.resolvedDb}.$schema" else schema
    }

    // ==================== 导入与数据源匹配 ====================

    /** 导入双 Sheet Excel 创建任务(仅做解析、过滤「无价值」与 IP 匹配数据源,不自动开跑) */
    fun importExcel(fileName: String, input: InputStream, profileId: Long?): FieldAuditJobDetail {
        val profile = if (profileId != null) profileService.get(profileId) else profileService.getDefault()
        val rawBytes = input.readBytes()
        val parsed = FieldAuditExcelParser.parse(ByteArrayInputStream(rawBytes), profile.config.skipCategories)

        val allDs = dataSourceRepo.findAll()
        val defaultSource = getDefaultSource()
        val seenKeys = HashSet<String>()
        val items = ArrayList<FieldAuditTableItem>(parsed.rows.size)
        var matched = 0
        var missing = 0

        for (row in parsed.rows) {
            val outcome = if (row.dbIp.isBlank()) {
                matchByDefaultSource(defaultSource, allDs)
            } else {
                FieldAuditMatcher.matchDatasource(row.dbIp, row.dbSchemaRaw, allDs)
            }
            val dedupKey = "${outcome.datasource?.id ?: row.dbIp.lowercase()}|${outcome.resolvedDb.orEmpty().lowercase()}|${(outcome.resolvedSchema ?: row.dbSchemaRaw).lowercase()}|${row.tableEnName.lowercase()}"
            val isDup = outcome.status == "MATCHED" && !seenKeys.add(dedupKey)
            val finalStatus = if (isDup) "DUPLICATE_SKIPPED" else outcome.status
            val finalErr = if (isDup) "与前面行重复,自动跳过重复扫描" else outcome.error

            if (finalStatus == "MATCHED") matched++
            if (finalStatus == "DS_MISSING" || finalStatus == "DS_AMBIGUOUS") missing++

            items.add(
                FieldAuditTableItem(
                    id = 0,
                    jobId = 0,
                    rowOrder = row.rowOrder,
                    sourceRowNo = row.sourceRowNo,
                    systemName = row.systemName,
                    dbIp = row.dbIp,
                    dbSchemaRaw = fillDefaultDbSchemaRaw(row.dbIp, row.dbSchemaRaw, outcome),
                    tableEnName = row.tableEnName,
                    tableCnName = row.tableCnName,
                    tableRowCountRaw = row.tableRowCountRaw,
                    tableColCountRaw = row.tableColCountRaw,
                    initCategory = row.initCategory,
                    reviewCategory = row.reviewCategory,
                    extraCols = row.extraCols,
                    datasourceId = outcome.datasource?.id,
                    datasourceName = outcome.datasource?.name,
                    dbType = outcome.datasource?.dbType?.name,
                    resolvedDb = outcome.resolvedDb,
                    resolvedSchema = outcome.resolvedSchema,
                    actualTableName = null,
                    dbTableComment = null,
                    matchStatus = finalStatus,
                    matchError = finalErr,
                    candidateDatasources = outcome.candidates,
                    categoryResult = if (isDup) "SKIPPED" else "PENDING",
                    suggestedCategory = null,
                    categoryReason = null,
                    columnsSummary = null,
                    catReviewStatus = "PENDING",
                    catReviewRemark = null,
                    namingStatus = if (isDup) "SKIPPED_DUP" else "PENDING",
                    namingError = null,
                    fieldTotal = 0,
                    fieldCompliant = 0,
                    fieldError = 0,
                    fieldWarn = 0,
                    fieldExempt = 0,
                )
            )
        }

        val initialStatus = if (missing > 0) "PENDING_DS" else "READY"
        val jobName = fileName.substringBeforeLast('.').ifBlank { "字段规范检查" }
        val jobId = repo.insertJob(
            name = jobName,
            sourceFileName = fileName,
            sourceFileRelPath = null,
            profileId = profile.id,
            profileName = profile.name,
            rulesSnapshot = profile.config,
            categories = parsed.categories,
            extraHeaders = parsed.extraHeaders,
            status = initialStatus,
            rawRowCount = parsed.rawRowCount,
            skippedNoValueCount = parsed.skippedNoValueCount,
            totalTables = items.size,
            dsMatchedTables = matched,
            dsMissingTables = missing,
        )

        // 原件落盘留档
        try {
            val safeName = fileName.replace(Regex("""[\\/:*?"<>|]"""), "_")
            val relPath = "field-audits/job-$jobId/$safeName"
            val abs = config.dataDir.resolve(relPath)
            Files.createDirectories(abs.parent)
            Files.write(abs, rawBytes)
            repo.updateJobRelPath(jobId, relPath)
        } catch (e: Exception) {
            log.warn("留档上传 Excel 原件失败(不影响主流程): jobId={}, {}", jobId, e.message)
        }

        repo.insertTablesBatch(jobId, items)
        return detail(jobId)
    }

    /**
     * 手动选择数据源/库/schema/表创建任务(不走 Excel 导入):
     * - scope=DATASOURCE(整个数据源,展开库→schema→全部表)/SCHEMA(指定库schema,展开全部表)/TABLE(指定表);
     * - 手动选择没有「复核后分类」,跳过 Stage 1 AI 分类复核,所选表直接进入字段命名规范检查;
     * - 数据源与库/schema 直接来自选择器,不再按 IP 匹配(全部 MATCHED)。
     */
    fun createManual(req: FieldAuditManualRequest): FieldAuditJobDetail {
        val profile = if (req.profileId != null) profileService.get(req.profileId) else profileService.getDefault()
        val allDs = dataSourceRepo.findAll().associateBy { it.id }
        val targets = LinkedHashMap<String, ManualTarget>()
        val scope = req.scope.trim().uppercase()

        fun targetKey(dsId: Long?, db: String?, schema: String, table: String): String =
            "${dsId ?: 0}|${db.orEmpty().lowercase()}|${schema.lowercase()}|${table.lowercase()}"

        fun add(ds: DataSourceConfig, db: String?, schema: String, table: String,
                comment: String? = null, estRows: Long? = null) {
            val sch = schema.trim()
            val tbl = table.trim()
            if (sch.isEmpty() || tbl.isEmpty()) return
            val dbName = db?.trim()?.takeIf { it.isNotEmpty() }
            val key = targetKey(ds.id, dbName, sch, tbl)
            if (!targets.containsKey(key)) targets[key] = ManualTarget(ds, dbName, sch, tbl, comment, estRows)
        }

        fun listTablesOrThrow(ds: DataSourceConfig, db: String?, schema: String) = try {
            metadataService.listTables(ds.id!!, db, schema)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "读取数据源「${ds.name}」${if (!db.isNullOrBlank()) "$db." else ""}$schema 的表清单失败: ${e.message?.take(200)}"
            )
        }

        when (scope) {
            "TABLE" -> {
                if (req.tables.isEmpty()) throw IllegalArgumentException("请至少选择一张表")
                for (t in req.tables) {
                    val ds = allDs[t.datasourceId] ?: throw IllegalArgumentException("数据源不存在: ${t.datasourceId}")
                    add(ds, t.db, t.schema, t.table)
                }
            }
            "SCHEMA" -> {
                if (req.schemas.isEmpty()) throw IllegalArgumentException("请至少选择一个库/schema")
                for (s in req.schemas) {
                    val ds = allDs[s.datasourceId] ?: throw IllegalArgumentException("数据源不存在: ${s.datasourceId}")
                    val dbName = s.db?.trim()?.takeIf { it.isNotEmpty() }
                    val schema = s.schema.trim()
                    if (schema.isEmpty()) continue
                    for (st in listTablesOrThrow(ds, dbName, schema)) {
                        val name = st.name?.trim().orEmpty()
                        if (name.isNotEmpty()) add(ds, dbName, schema, name, st.comment, st.estRows)
                    }
                }
            }
            "DATASOURCE" -> {
                if (req.datasourceIds.isEmpty()) throw IllegalArgumentException("请至少选择一个数据源")
                for (dsId in req.datasourceIds.distinct()) {
                    val ds = allDs[dsId] ?: throw IllegalArgumentException("数据源不存在: $dsId")
                    val dbType = ds.dbType ?: throw IllegalArgumentException("数据源「${ds.name}」缺少数据库类型")
                    if (DialectFactory.get(dbType).supportsMultiDatabase()) {
                        val databases = try {
                            metadataService.listDatabases(dsId)
                        } catch (e: Exception) {
                            throw IllegalArgumentException("读取数据源「${ds.name}」的库清单失败: ${e.message?.take(200)}")
                        }
                        for (db in databases) {
                            val schemas = try {
                                metadataService.listSchemas(dsId, db)
                            } catch (e: Exception) {
                                throw IllegalArgumentException("读取数据源「${ds.name}」${db} 的 schema 清单失败: ${e.message?.take(200)}")
                            }
                            for (schema in schemas) {
                                for (st in listTablesOrThrow(ds, db, schema)) {
                                    val name = st.name?.trim().orEmpty()
                                    if (name.isNotEmpty()) add(ds, db, schema, name, st.comment, st.estRows)
                                }
                            }
                        }
                    } else {
                        val schemas = try {
                            metadataService.listSchemas(dsId, null)
                        } catch (e: Exception) {
                            throw IllegalArgumentException("读取数据源「${ds.name}」的库/schema 清单失败: ${e.message?.take(200)}")
                        }
                        for (schema in schemas) {
                            for (st in listTablesOrThrow(ds, null, schema)) {
                                val name = st.name?.trim().orEmpty()
                                if (name.isNotEmpty()) add(ds, null, schema, name, st.comment, st.estRows)
                            }
                        }
                    }
                }
            }
            else -> throw IllegalArgumentException("不支持的选择范围: ${req.scope}")
        }

        if (targets.isEmpty()) throw IllegalArgumentException("所选范围未找到可检查的表")

        // 指定表:选择器只回传表名,这里补齐表注释/估算行数(读取失败不影响建任务,运行时再补)
        if (scope == "TABLE") {
            for ((key, group) in targets.values.groupBy { Triple(it.datasource.id, it.db, it.schema) }) {
                val stats = runCatching { metadataService.listTables(key.first!!, key.second, key.third) }.getOrNull().orEmpty()
                val byName = stats.mapNotNull { st ->
                    st.name?.trim()?.takeIf { it.isNotEmpty() }?.let { it.lowercase() to st }
                }.toMap()
                for (t in group) {
                    val st = byName[t.table.lowercase()] ?: continue
                    targets[targetKey(t.datasource.id, t.db, t.schema, t.table)] =
                        t.copy(comment = st.comment?.takeIf { it.isNotBlank() }, estRows = st.estRows)
                }
            }
        }

        val systemMaps = HashMap<Triple<Long, String?, String>, Map<String, String>>()
        for ((key, _) in targets.values.groupBy { Triple(it.datasource.id ?: 0L, it.db, it.schema) }) {
            systemMaps[key] = runCatching { tableSystemService.list(key.first, key.second, key.third) }
                .getOrDefault(emptyMap())
        }

        val items = targets.values.mapIndexed { idx, t ->
            val dsId = t.datasource.id ?: 0L
            val addr = DatasourceKeyMatcher.addressOf(t.datasource)
            val dbType = t.datasource.dbType!!
            val dbSchemaRaw = if (!t.db.isNullOrBlank()) "${t.db}.${t.schema}" else t.schema
            val (resolvedDb, resolvedSchema) = FieldAuditMatcher.resolveDbAndSchema(dbType, addr?.database, dbSchemaRaw)
            val sysMap = systemMaps[Triple(dsId, t.db, t.schema)].orEmpty()
            val sysName = sysMap[t.table]?.takeIf { it.isNotBlank() }
                ?: sysMap.entries.firstOrNull { it.key.equals(t.table, true) }?.value?.takeIf { it.isNotBlank() }
                ?: t.datasource.name?.takeIf { it.isNotBlank() } ?: "未命名数据源"
            FieldAuditTableItem(
                id = 0,
                jobId = 0,
                rowOrder = idx + 1,
                sourceRowNo = (idx + 1).toString(),
                systemName = sysName,
                dbIp = addr?.host.orEmpty(),
                dbSchemaRaw = dbSchemaRaw,
                tableEnName = t.table,
                tableCnName = t.comment,
                tableRowCountRaw = t.estRows?.toString(),
                tableColCountRaw = null,
                initCategory = null,
                reviewCategory = manualReviewCategory,
                extraCols = emptyMap(),
                datasourceId = dsId,
                datasourceName = t.datasource.name,
                dbType = dbType.name,
                resolvedDb = resolvedDb,
                resolvedSchema = resolvedSchema,
                actualTableName = null,
                dbTableComment = null,
                matchStatus = "MATCHED",
                matchError = null,
                candidateDatasources = emptyList(),
                categoryResult = "PENDING",
                suggestedCategory = null,
                categoryReason = null,
                columnsSummary = null,
                catReviewStatus = "PENDING",
                catReviewRemark = null,
                namingStatus = "PENDING",
                namingError = null,
                fieldTotal = 0,
                fieldCompliant = 0,
                fieldError = 0,
                fieldWarn = 0,
                fieldExempt = 0,
            )
        }

        val jobName = req.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: "手动选择-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))}"
        val jobId = repo.insertJob(
            name = jobName,
            sourceFileName = "手动选择表",
            sourceFileRelPath = null,
            profileId = profile.id,
            profileName = profile.name,
            rulesSnapshot = profile.config,
            categories = emptyList(),
            extraHeaders = emptyList(),
            status = "READY",
            rawRowCount = items.size,
            skippedNoValueCount = 0,
            totalTables = items.size,
            dsMatchedTables = items.size,
            dsMissingTables = 0,
            sourceType = "MANUAL",
        )
        repo.insertTablesBatch(jobId, items)
        return detail(jobId)
    }

    /** 用户就地添加数据源后,重新按 IP 匹配未就绪的表 */
    fun rematchDatasources(jobId: Long): FieldAuditJobDetail {
        val job = requireJob(jobId)
        if (job.status == "RUNNING" || job.status == "PAUSED") {
            throw IllegalStateException("任务正在执行中,无法重新匹配数据源")
        }
        val allDs = dataSourceRepo.findAll()
        val defaultSource = getDefaultSource()
        val tables = repo.findTablesByJob(jobId)
        val seenKeys = HashSet<String>()
        var matched = 0
        var missing = 0

        for (t in tables) {
            val outcome = if (t.dbIp.isBlank()) {
                // 数据库IP为空的行始终按当前「默认数据源」重算(便于设置/更换默认数据源后重新匹配)
                matchByDefaultSource(defaultSource, allDs)
            } else {
                // 已人工绑定的数据源优先保留(只要数据源仍存在)
                val existingBound = t.datasourceId?.let { id -> allDs.firstOrNull { it.id == id } }
                if (existingBound != null && t.matchStatus == "MATCHED") {
                    val addr = DatasourceKeyMatcher.addressOf(existingBound)
                    val (db, schema) = FieldAuditMatcher.resolveDbAndSchema(existingBound.dbType!!, addr?.database, t.dbSchemaRaw)
                    FieldAuditMatcher.MatchOutcome("MATCHED", existingBound, db, schema)
                } else {
                    FieldAuditMatcher.matchDatasource(t.dbIp, t.dbSchemaRaw, allDs)
                }
            }
            val dedupKey = "${outcome.datasource?.id ?: t.dbIp.lowercase()}|${outcome.resolvedDb.orEmpty().lowercase()}|${(outcome.resolvedSchema ?: t.dbSchemaRaw).lowercase()}|${t.tableEnName.lowercase()}"
            val isDup = outcome.status == "MATCHED" && !seenKeys.add(dedupKey)
            val finalStatus = if (isDup) "DUPLICATE_SKIPPED" else outcome.status
            val finalErr = if (isDup) "与前面行重复,自动跳过重复扫描" else outcome.error

            if (finalStatus == "MATCHED") matched++
            if (finalStatus == "DS_MISSING" || finalStatus == "DS_AMBIGUOUS") missing++

            repo.updateTableMatch(
                itemId = t.id,
                datasourceId = outcome.datasource?.id,
                datasourceName = outcome.datasource?.name,
                dbType = outcome.datasource?.dbType?.name,
                resolvedDb = outcome.resolvedDb,
                resolvedSchema = outcome.resolvedSchema,
                matchStatus = finalStatus,
                matchError = finalErr,
                candidates = outcome.candidates,
            )
            // 数据库IP为空、原「数据库模式」也留空的行:按默认数据源匹配后回填库/schema 文本
            val filledRaw = fillDefaultDbSchemaRaw(t.dbIp, t.dbSchemaRaw, outcome)
            if (filledRaw != t.dbSchemaRaw) repo.updateTableDbSchemaRaw(t.id, filledRaw)
        }
        val nextStatus = if (job.status == "DONE") "DONE" else if (missing > 0) "PENDING_DS" else "READY"
        repo.updateJobMatchStats(jobId, nextStatus, matched, missing)
        return detail(jobId)
    }

    /** 手工绑定/消歧数据源(多源命中 DS_AMBIGUOUS 或手动切换数据源) */
    fun bindDatasources(jobId: Long, req: DatasourceBindingsRequest): FieldAuditJobDetail {
        val job = requireJob(jobId)
        if (job.status == "RUNNING" || job.status == "PAUSED") {
            throw IllegalStateException("任务正在执行中,无法修改数据源绑定")
        }
        for (b in req.bindings) {
            val tbl = repo.findTableById(b.tableItemId)
                ?: throw IllegalArgumentException("表记录不存在: ${b.tableItemId}")
            if (tbl.jobId != jobId) throw IllegalArgumentException("表记录不属于当前任务")
            val ds = dataSourceRepo.findById(b.datasourceId)
                ?: throw IllegalArgumentException("数据源不存在: ${b.datasourceId}")
            val dsType = ds.dbType ?: throw IllegalArgumentException("数据源缺少数据库类型: ${ds.name}")
            val addr = DatasourceKeyMatcher.addressOf(ds)
            val (db, schema) = FieldAuditMatcher.resolveDbAndSchema(dsType, addr?.database, tbl.dbSchemaRaw)
            repo.updateTableMatch(
                itemId = tbl.id,
                datasourceId = ds.id,
                datasourceName = ds.name,
                dbType = dsType.name,
                resolvedDb = db,
                resolvedSchema = schema,
                matchStatus = "MATCHED",
                matchError = null,
                candidates = emptyList(),
            )
        }
        val tables = repo.findTablesByJob(jobId)
        val matched = tables.count { it.matchStatus == "MATCHED" }
        val missing = tables.count { it.matchStatus == "DS_MISSING" || it.matchStatus == "DS_AMBIGUOUS" }
        val nextStatus = if (job.status == "DONE") "DONE" else if (missing > 0) "PENDING_DS" else "READY"
        repo.updateJobMatchStats(jobId, nextStatus, matched, missing)
        return detail(jobId)
    }

    // ==================== 启动、执行、暂停、恢复 ====================

    /** 启动异步审查任务(前置校验大模型已配置) */
    fun start(jobId: Long): FieldAuditJob {
        val job = requireJob(jobId)
        // 前置阶段(复核后分类)必须调用大模型,入口即校验
        val aiCfg = aiConfigService.requireConfig()
        val tables = repo.findTablesByJob(jobId)
        if (tables.none { it.matchStatus == "MATCHED" }) {
            throw IllegalStateException("当前任务没有已匹配数据源的有效表,请先添加或绑定数据源")
        }
        if (repo.markJobRunning(jobId, "准备开始审查...") == 0) {
            throw IllegalStateException("任务当前状态(${job.status})不可启动")
        }
        pausedJobs.remove(jobId)
        cancelledJobs.remove(jobId)
        executor.submit { runJob(jobId, aiCfg) }
        return requireJob(jobId)
    }

    fun pause(jobId: Long) {
        val job = requireJob(jobId)
        if (job.status != "RUNNING") throw IllegalStateException("仅运行中的任务可暂停")
        pausedJobs[jobId] = true
        repo.updateJobStatus(jobId, "PAUSED", "已暂停(等待恢复)")
    }

    fun resume(jobId: Long) {
        val job = requireJob(jobId)
        if (job.status != "PAUSED") throw IllegalStateException("仅暂停中的任务可恢复")
        pausedJobs.remove(jobId)
        repo.updateJobStatus(jobId, "RUNNING", "已恢复执行...")
        synchronized(pauseLock) { pauseLock.notifyAll() }
    }

    private fun checkPauseOrCancel(jobId: Long) {
        if (cancelledJobs.contains(jobId)) throw TaskCancelledException()
        while (pausedJobs[jobId] == true) {
            if (cancelledJobs.contains(jobId)) throw TaskCancelledException()
            synchronized(pauseLock) {
                try {
                    pauseLock.wait(500)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw TaskCancelledException()
                }
            }
        }
    }

    private fun runJob(jobId: Long, aiCfg: AiConfigService.Config) {
        try {
            val job = repo.findJobById(jobId) ?: return
            val rulesSnapshot = repo.findJobRulesSnapshot(jobId) ?: FieldAuditRuleEngine.defaultProfileConfig()
            val tables = repo.findTablesByJob(jobId)
            val manual = job.sourceType == "MANUAL"
            val validCatSet = job.categories.map { it.value }.toSet()
            val catSystemPrompt = FieldAuditPrompts.buildCategorySystemPrompt(job.categories, rulesSnapshot.prompts.categoryExtraPrompt)

            var done = 0
            for (item in tables) {
                checkPauseOrCancel(jobId)
                done++
                if (item.matchStatus != "MATCHED" || item.datasourceId == null) {
                    repo.updateJobProgress(jobId, done, "跳过未匹配表: ${item.tableEnName}")
                    continue
                }
                if (FieldAuditRuleEngine.isIgnoredTable(item.tableEnName, rulesSnapshot)) {
                    repo.updateTableCategoryResult(item.id, "SKIPPED", null, "命中忽略系统表配置,跳过审查", "SKIPPED_SYS")
                    repo.updateJobProgress(jobId, done, "跳过系统表: ${item.tableEnName}")
                    continue
                }
                repo.updateJobProgress(jobId, done - 1, "正在处理(${done}/${tables.size}): ${item.tableEnName}")
                processOneTable(jobId, item, aiCfg, rulesSnapshot, validCatSet, catSystemPrompt, manual)
                repo.updateJobProgress(jobId, done, "已完成(${done}/${tables.size}): ${item.tableEnName}")
            }

            // 全部完成后执行跨表一致性聚合(C01~C03,仅针对分类判「准」的表)
            checkPauseOrCancel(jobId)
            repo.updateJobProgress(jobId, tables.size, "正在汇总跨表一致性规则(C01~C03)...")
            recomputeConsistency(jobId, rulesSnapshot)

            repo.refreshJobCounters(jobId)
            repo.updateJobStatus(jobId, "DONE", "全部审查完成")
        } catch (_: TaskCancelledException) {
            log.info("字段规范检查任务已取消退出: jobId={}", jobId)
        } catch (e: Exception) {
            log.error("字段规范检查任务执行失败: jobId={}", jobId, e)
            repo.refreshJobCounters(jobId)
            repo.updateJobStatus(jobId, "FAILED", "任务执行异常", e.message ?: e.javaClass.simpleName)
        } finally {
            pausedJobs.remove(jobId)
        }
    }

    /** 处理单张表:拉取字段 → Stage 1 AI 分类复核 → (不准短路 / 准跑 Stage 2a+2b 命名检查) */
    private fun processOneTable(
        jobId: Long,
        item: FieldAuditTableItem,
        aiCfg: AiConfigService.Config,
        rulesSnapshot: FieldAuditProfileConfig,
        validCatSet: Set<String>,
        catSystemPrompt: String,
        manual: Boolean = false,
    ) {
        val dsId = item.datasourceId ?: return
        val schema = item.resolvedSchema ?: item.dbSchemaRaw
        val db = item.resolvedDb

        // 1. 拉取目标表与全量字段元数据(先精确匹配表名,再忽略大小写匹配)
        val (actualTableName, dbComment, columns) = try {
            val tableList = metadataService.listTables(dsId, db, schema, refresh = false)
            val matchedTable = tableList.firstOrNull { it.name == item.tableEnName }
                ?: tableList.firstOrNull { it.name.equals(item.tableEnName, ignoreCase = true) }
            if (matchedTable == null) {
                repo.updateTableRuntimeMeta(item.id, null, null, "TABLE_NOT_FOUND", "在模式「$schema」中未找到表「${item.tableEnName}」", null, null)
                repo.updateTableCategoryResult(item.id, "SKIPPED", null, null, "FAILED")
                return
            }
            val actualName = matchedTable.name ?: item.tableEnName
            val cols = metadataService.listTableColumns(dsId, db, schema, actualName, refresh = false)
            if (cols.isEmpty()) {
                repo.updateTableRuntimeMeta(item.id, actualName, matchedTable.comment, "TABLE_NOT_FOUND", "目标表存在但未读取到字段元数据(可能无权限或为空视图)", null, emptyList())
                repo.updateTableCategoryResult(item.id, "SKIPPED", null, null, "FAILED")
                return
            }
            Triple(actualName, matchedTable.comment, cols)
        } catch (e: Exception) {
            log.warn("拉取表字段失败: jobId={}, table={}, {}", jobId, item.tableEnName, e.message)
            repo.updateTableRuntimeMeta(item.id, null, null, "CONN_ERROR", "读取元数据失败: ${e.message?.take(300)}", null, null)
            repo.updateTableCategoryResult(item.id, "SKIPPED", null, null, "FAILED")
            return
        }

        val summary = buildColumnsSummary(columns)
        repo.updateTableRuntimeMeta(item.id, actualTableName, dbComment, "MATCHED", null, summary, columns)
        val enrichedItem = item.copy(actualTableName = actualTableName, dbTableComment = dbComment, columnsSummary = summary)

        // 手动选择的任务没有「复核后分类」:跳过 Stage 1 分类复核,直接进入字段命名规范检查
        if (manual) {
            repo.updateTableCategoryResult(item.id, "MANUAL", null, "手动选择表,跳过分类复核", "RUNNING")
            runTableNamingCheck(jobId, enrichedItem, columns, rulesSnapshot, aiCfg)
            return
        }

        // 2. Stage 1(前置闸门):AI 复核「复核后分类」准确性(含 1 次防幻觉自动重试)
        val judgment = invokeCategoryJudgmentWithRetry(aiCfg, catSystemPrompt, enrichedItem, columns, validCatSet)
        if (judgment == null) {
            // 复核异常:不盲目跳过也不盲目放行,待人工确认
            repo.updateTableCategoryResult(item.id, "ERROR", null, "大模型分类复核调用或输出校验失败,请人工确认分类", "PENDING")
            return
        }

        if (judgment.judgment == "不准") {
            // 判为不准 → 短路跳过命名规范检查,记录建议分类与理由,归入独立产物 A
            repo.deleteTableFields(jobId, item.id)
            repo.updateTableCategoryResult(item.id, "INACCURATE", judgment.suggestedCategory, judgment.reason, "SKIPPED_CAT")
            repo.updateTableNamingSummary(item.id, "SKIPPED_CAT", null, 0, 0, 0, 0, 0)
            return
        }

        // 3. 判为「准」→ 进入正常的字段命名规范检查(Stage 2a 确定性规则 + Stage 2b AI 语义审查)
        repo.updateTableCategoryResult(item.id, "ACCURATE", null, judgment.reason, "RUNNING")
        runTableNamingCheck(jobId, enrichedItem, columns, rulesSnapshot, aiCfg)
    }

    /** Stage 1 AI 分类复核调用(防幻觉校验失败自动附带纠错提示重试 1 次) */
    private fun invokeCategoryJudgmentWithRetry(
        aiCfg: AiConfigService.Config,
        systemPrompt: String,
        table: FieldAuditTableItem,
        columns: List<ColumnMeta>,
        validCatSet: Set<String>,
    ): FieldAuditPrompts.CategoryJudgment? {
        var retryHint: String? = null
        for (attempt in 1..2) {
            try {
                val userPrompt = FieldAuditPrompts.buildCategoryUserPrompt(table, columns, retryHint)
                val raw = aiChat(aiCfg, systemPrompt, userPrompt, AiScene.FIELD_AUDIT_CATEGORY)
                return FieldAuditPrompts.parseCategoryResponse(raw, table.reviewCategory, validCatSet)
            } catch (e: Exception) {
                log.warn("表分类复核第 {} 次失败: table={}, {}", attempt, table.tableEnName, e.message)
                retryHint = "上次返回无效(${e.message})。请严格按 JSON 返回,judgment 仅限「准」或「不准」,不准时 suggested_category 必须属于 ${validCatSet.joinToString("/")} 且不同于「${table.reviewCategory}」。"
            }
        }
        return null
    }

    /** 执行单张表的字段命名规范检查(Stage 2a 规则引擎 + Stage 2b AI 语义审查 + 闭环自检合并) */
    private fun runTableNamingCheck(
        jobId: Long,
        table: FieldAuditTableItem,
        columns: List<ColumnMeta>,
        config: FieldAuditProfileConfig,
        aiCfg: AiConfigService.Config?,
    ) {
        try {
            val dbType = table.dbType?.let { runCatching { DbType.valueOf(it) }.getOrNull() }
            val pkCount = columns.count { it.primaryKey }
            val singlePk = pkCount == 1

            // Stage 2a: 确定性规则全量评估
            val evals = columns.map { col ->
                FieldAuditRuleEngine.evaluateColumn(
                    tableName = table.tableEnName,
                    columnName = col.name,
                    rawDataType = col.displayType.ifBlank { col.typeName },
                    columnComment = col.comment,
                    isPrimaryKey = col.primaryKey,
                    singlePkTable = singlePk,
                    dbType = dbType,
                    config = config,
                )
            }

            // Stage 2b: 按 namingAiMode 决定是否调用大模型语义审查
            val aiMap = HashMap<String, FieldAuditPrompts.FieldAiSuggestion>()
            if (aiCfg != null && config.namingAiMode != FieldNamingAiMode.OFF) {
                val targets = when (config.namingAiMode) {
                    FieldNamingAiMode.FULL -> evals.filter { !it.exempted }
                    FieldNamingAiMode.SUSPECT -> evals.filter { !it.exempted && (it.needsAiReview || it.hitRules.isNotEmpty()) }
                    FieldNamingAiMode.OFF -> emptyList()
                }
                if (targets.isNotEmpty()) {
                    val sysPrompt = FieldAuditPrompts.buildNamingSystemPrompt(config, dbType)
                    // 超过 60 列自动分片,每片携带表头上下文
                    for (chunk in targets.chunked(60)) {
                        try {
                            val userPrompt = FieldAuditPrompts.buildNamingUserPrompt(table, chunk)
                            val raw = aiChat(aiCfg, sysPrompt, userPrompt, AiScene.FIELD_AUDIT_NAMING)
                            for (sug in FieldAuditPrompts.parseNamingResponse(raw)) {
                                aiMap[sug.columnName.lowercase()] = sug
                            }
                        } catch (e: Exception) {
                            log.warn("字段命名 AI 审查分片失败(降级保留确定性规则结果): table={}, {}", table.tableEnName, e.message)
                        }
                    }
                }
            }

            // 合并 Stage 2a + Stage 2b,并做 AI 推荐名闭环自检
            val aiRuleDefs = FieldAuditRuleEngine.effectiveRules(config).associateBy { it.id }
            val customAiDefs = config.customRules.filter { it.enabled && it.type == CustomRuleType.AI_TEXT }.associateBy { it.id }
            val existingLowerNames = columns.map { it.name.lowercase() }.toMutableSet()
            val effectiveCnName = table.tableCnName?.takeIf { it.isNotBlank() } ?: table.dbTableComment

            val fieldRows = ArrayList<FieldAuditFieldItem>(columns.size)
            var compCnt = 0
            var errCnt = 0
            var warnCnt = 0
            var exemptCnt = 0

            for ((idx, ev) in evals.withIndex()) {
                val aiSug = if (ev.exempted) null else aiMap[ev.columnName.lowercase()]
                val mergedHits = ArrayList(ev.hitRules)
                val mergedAdvices = ArrayList(ev.changeAdvices)
                val mergedReasons = ArrayList(ev.reasons)
                var hasRule = ev.hitRules.isNotEmpty()
                var hasAi = false

                if (aiSug != null) {
                    for (code in aiSug.aiRules) {
                        val upperCode = code.uppercase()
                        if (mergedHits.any { it.id == upperCode }) continue
                        val builtin = aiRuleDefs[upperCode]
                        val custom = customAiDefs[upperCode]
                        if (builtin != null && builtin.enabled) {
                            val eff = FieldAuditRuleEngine.resolveEffectiveSeverity(builtin.dimension, builtin.severity, config)
                            if (eff != null) {
                                mergedHits.add(FieldHitRule(builtin.id, builtin.name, builtin.dimension.name, builtin.severity.name, eff.name, "AI"))
                                hasAi = true
                            }
                        } else if (custom != null) {
                            val eff = FieldAuditRuleEngine.resolveEffectiveSeverity(custom.dimension, custom.severity, config)
                            if (eff != null) {
                                mergedHits.add(FieldHitRule(custom.id, custom.name, custom.dimension.name, custom.severity.name, eff.name, "AI"))
                                hasAi = true
                            }
                        }
                    }
                }

                // 推荐字段名闭环自检:AI 推荐名合法且不重名时优先采用(收敛到唯一最终名),否则尝试纠偏或回退确定性建议
                var finalSuggestedName = ev.suggestedName
                var finalSuggestedComment: String? = null
                if (aiSug != null && !aiSug.suggestedName.isNullOrBlank()) {
                    val rawSug = aiSug.suggestedName.trim()
                    val upperOut = FieldAuditRuleEngine.preferUpperOutput(dbType, config.namingStyle, ev.columnName)
                    val candidate = if (FieldAuditRuleEngine.isSuggestedNameValid(rawSug, ev.columnName, dbType, config, existingLowerNames)) {
                        rawSug
                    } else {
                        val fixed = FieldAuditRuleEngine.toSnakeCase(rawSug, upperOut)
                        if (FieldAuditRuleEngine.isSuggestedNameValid(fixed, ev.columnName, dbType, config, existingLowerNames)) fixed else null
                    }
                    if (candidate != null && !candidate.equals(ev.columnName, ignoreCase = true)) {
                        finalSuggestedName = candidate
                        existingLowerNames.add(candidate.lowercase())
                        hasAi = true
                    }
                }

                if (aiSug != null) {
                    if (!aiSug.suggestedType.isNullOrBlank()) {
                        mergedAdvices.add("数据类型建议改为 ${aiSug.suggestedType}")
                    }
                    if (!aiSug.suggestedComment.isNullOrBlank() && ev.columnComment.isNullOrBlank()) {
                        finalSuggestedComment = aiSug.suggestedComment.trim()
                        mergedAdvices.add("建议补充注释「$finalSuggestedComment」")
                        hasAi = true
                    }
                    if (!aiSug.changeSummary.isNullOrBlank() && mergedAdvices.isEmpty() && finalSuggestedName == null) {
                        mergedAdvices.add(aiSug.changeSummary)
                    }
                    if (!aiSug.reason.isNullOrBlank()) {
                        mergedReasons.add(aiSug.reason)
                        hasAi = true
                    }
                }

                val (compStatus, maxSev) = FieldAuditRuleEngine.summarizeStatus(ev.exempted, mergedHits)
                val detectSource = when {
                    ev.exempted -> "NONE"
                    hasRule && hasAi -> "RULE_AI"
                    hasRule -> "RULE"
                    hasAi -> "AI"
                    else -> "NONE"
                }

                when {
                    compStatus == "EXEMPT" -> exemptCnt++
                    compStatus == "COMPLIANT" -> compCnt++
                    maxSev == FieldRuleSeverity.ERROR -> errCnt++
                    maxSev == FieldRuleSeverity.WARN -> warnCnt++
                }

                val changeText = FieldAuditRuleEngine.formatChangeAdvice(finalSuggestedName, mergedAdvices, compStatus)
                val reasonText = FieldAuditRuleEngine.formatReasons(mergedReasons)

                fieldRows.add(
                    FieldAuditFieldItem(
                        id = 0,
                        jobId = jobId,
                        tableItemId = table.id,
                        ordinalPosition = idx + 1,
                        sourceRowNo = table.sourceRowNo,
                        systemName = table.systemName,
                        dbIp = table.dbIp,
                        dbSchemaRaw = table.dbSchemaRaw,
                        reviewCategory = table.reviewCategory,
                        tableEnName = table.tableEnName,
                        tableCnName = effectiveCnName,
                        columnName = ev.columnName,
                        rawDataType = ev.rawDataType,
                        logicalType = ev.parsedType.logicalType,
                        colLength = ev.parsedType.length,
                        colPrecision = ev.parsedType.precision,
                        colScale = ev.parsedType.scale,
                        isPrimaryKey = ev.isPrimaryKey,
                        columnComment = ev.columnComment,
                        complianceStatus = compStatus,
                        severity = maxSev.name,
                        detectSource = detectSource,
                        hitRules = mergedHits,
                        hitRuleCodes = mergedHits.joinToString(",") { it.id }.ifEmpty { null },
                        suggestedName = finalSuggestedName,
                        changeAdvice = changeText,
                        reason = reasonText,
                        reviewStatus = "PENDING",
                        reviewRemark = null,
                        suggestedComment = finalSuggestedComment,
                    )
                )
            }

            repo.replaceTableFields(jobId, table.id, fieldRows)
            repo.updateTableNamingSummary(table.id, "DONE", null, fieldRows.size, compCnt, errCnt, warnCnt, exemptCnt)
        } catch (e: Exception) {
            log.error("单表字段命名检查失败: jobId={}, table={}", jobId, table.tableEnName, e)
            repo.updateTableNamingSummary(table.id, "FAILED", e.message?.take(500), 0, 0, 0, 0, 0)
        }
    }

    private fun recomputeConsistency(jobId: Long, config: FieldAuditProfileConfig) {
        val briefs = repo.findAllFieldBriefsForConsistency(jobId)
        val findings = FieldAuditRuleEngine.evaluateConsistency(briefs, config)
        repo.replaceConsistency(jobId, findings)
    }

    private fun buildColumnsSummary(columns: List<ColumnMeta>): String {
        val preview = columns.take(15).joinToString(", ") { c ->
            if (!c.comment.isNullOrBlank()) "${c.name}(${c.comment.take(16)})" else c.name
        }
        return if (columns.size > 15) "$preview ... 共${columns.size}列" else preview
    }

    // ==================== 人工复核闭环与重评 ====================

    /** 页面 1:人工复核/改判单表分类(改判为「准」时可立即补跑该表的字段命名检查) */
    fun reviewCategory(jobId: Long, tableItemId: Long, req: CategoryReviewRequest): FieldAuditTableItem {
        val job = requireJob(jobId)
        val item = repo.findTableById(tableItemId) ?: throw IllegalArgumentException("表记录不存在: $tableItemId")
        if (item.jobId != jobId) throw IllegalArgumentException("表记录不属于当前任务")

        val validCatSet = job.categories.map { it.value }.toSet()
        val sug = req.suggestedCategory?.trim()?.takeIf { it.isNotEmpty() } ?: item.suggestedCategory
        if (req.reviewStatus == "ACCEPTED" && sug != null && sug !in validCatSet) {
            throw IllegalArgumentException("建议分类「$sug」不在合法分类列表中")
        }

        if (req.reviewStatus == "KEPT_ORIGINAL") {
            // 人工改判为原分类准确(准) → 按需补跑字段命名规范检查
            repo.updateTableCategoryReview(item.id, "KEPT_ORIGINAL", null, req.remark?.trim(), "ACCURATE", "PENDING")
            if (req.rerunNaming) {
                val rulesSnapshot = repo.findJobRulesSnapshot(jobId) ?: FieldAuditRuleEngine.defaultProfileConfig()
                val cols = repo.findTableColumnsSnapshot(item.id)
                val aiCfg = if (rulesSnapshot.namingAiMode != FieldNamingAiMode.OFF) aiConfigService.findConfig() else null
                if (cols.isNotEmpty()) {
                    runTableNamingCheck(jobId, item.copy(categoryResult = "ACCURATE"), cols, rulesSnapshot, aiCfg)
                    recomputeConsistency(jobId, rulesSnapshot)
                }
            }
        } else {
            repo.updateTableCategoryReview(item.id, req.reviewStatus, sug, req.remark?.trim())
        }
        repo.refreshJobCounters(jobId)
        return repo.findTableById(tableItemId)!!
    }

    /** 页面 2:人工复核单个字段(采纳 / 修改建议 / 豁免并可选沉淀白名单) */
    fun reviewField(jobId: Long, fieldId: Long, req: FieldReviewRequest): FieldAuditFieldItem {
        val job = requireJob(jobId)
        val field = repo.findFieldById(fieldId) ?: throw IllegalArgumentException("字段记录不存在: $fieldId")
        if (field.jobId != jobId) throw IllegalArgumentException("字段记录不属于当前任务")

        val nextCompliance = when (req.reviewStatus) {
            "EXEMPTED" -> "EXEMPT"
            else -> field.complianceStatus
        }
        val nextSeverity = when (req.reviewStatus) {
            "EXEMPTED" -> "EXEMPT"
            else -> field.severity
        }
        val nextSuggested = req.suggestedName?.trim()?.takeIf { it.isNotEmpty() } ?: field.suggestedName
        val nextAdvice = req.changeAdvice?.trim()?.takeIf { it.isNotEmpty() } ?: field.changeAdvice
        val nextSuggestedComment = if (req.suggestedComment == null) {
            field.suggestedComment
        } else {
            req.suggestedComment.trim().ifEmpty { null }
        }
        val nextSource = if (req.reviewStatus == "MODIFIED" || req.reviewStatus == "EXEMPTED") "MANUAL" else field.detectSource

        repo.updateFieldReview(
            fieldId = field.id,
            reviewStatus = req.reviewStatus,
            complianceStatus = nextCompliance,
            severity = nextSeverity,
            detectSource = nextSource,
            suggestedName = nextSuggested,
            changeAdvice = nextAdvice,
            remark = req.remark?.trim(),
            suggestedComment = nextSuggestedComment,
        )
        if (req.reviewStatus == "EXEMPTED" && req.addToWhitelist && job.profileId != null) {
            profileService.addWhitelist(job.profileId, field.tableEnName, field.columnName, req.whitelistGlobal)
        }
        repo.refreshTableFieldStats(field.tableItemId)
        repo.refreshJobCounters(jobId)
        return repo.findFieldById(fieldId)!!
    }

    /** 按最新规则方案重评历史任务的确定性规则(利用表字段快照,不重复连库、不重复调分类 AI) */
    fun reevaluateWithLatestProfile(jobId: Long, profileId: Long? = null): FieldAuditJobDetail {
        val job = requireJob(jobId)
        if (job.status == "RUNNING" || job.status == "PAUSED") {
            throw IllegalStateException("任务正在执行中,无法重评")
        }
        val profile = if (profileId != null) profileService.get(profileId)
        else job.profileId?.let { runCatching { profileService.get(it) }.getOrNull() } ?: profileService.getDefault()

        repo.updateJobRulesSnapshot(jobId, profile.id, profile.name, profile.config)
        val tables = repo.findTablesByJob(jobId).filter { it.categoryResult == "ACCURATE" || it.categoryResult == "MANUAL" }
        for (t in tables) {
            val cols = repo.findTableColumnsSnapshot(t.id)
            if (cols.isEmpty()) continue
            // 重评默认走纯确定性规则(快速且零 Token 消耗)
            val ruleOnlyCfg = profile.config.copy(namingAiMode = FieldNamingAiMode.OFF)
            runTableNamingCheck(jobId, t, cols, ruleOnlyCfg, null)
        }
        recomputeConsistency(jobId, profile.config)
        repo.refreshJobCounters(jobId)
        return detail(jobId)
    }

    // ==================== 查询与删除 ====================

    fun listJobs(): List<FieldAuditJob> = repo.findAllJobs()

    fun listActiveJobs(): List<FieldAuditActiveView> = repo.findActiveJobs()

    fun detail(jobId: Long): FieldAuditJobDetail {
        val job = requireJob(jobId)
        val snapshot = repo.findJobRulesSnapshot(jobId) ?: FieldAuditRuleEngine.defaultProfileConfig()
        val tables = repo.findTablesByJob(jobId)
        val missingIps = tables.filter { it.matchStatus == "DS_MISSING" }
            .groupBy { it.dbIp }
            .map { (ip, list) ->
                MissingIpSummary(ip, list.size, list.map { it.dbSchemaRaw }.distinct().sorted())
            }
        val ambiguous = tables.filter { it.matchStatus == "DS_AMBIGUOUS" }
        val consistency = repo.findConsistencyByJob(jobId)
        return FieldAuditJobDetail(
            job = job,
            rulesSnapshot = snapshot,
            systemStats = repo.computeSystemStats(jobId),
            ruleTopStats = repo.computeRuleTopStats(jobId, 10),
            missingIps = missingIps,
            ambiguousTables = ambiguous,
            consistencyCount = consistency.size,
        )
    }

    fun listTables(jobId: Long): List<FieldAuditTableItem> {
        requireJob(jobId)
        return repo.findTablesByJob(jobId)
    }

    fun queryCategoryIssues(jobId: Long, filter: CategoryIssueFilter): CategoryIssuePage {
        requireJob(jobId)
        return repo.queryCategoryIssues(jobId, filter, paged = true)
    }

    fun queryFields(jobId: Long, filter: FieldItemFilter): FieldItemPage {
        requireJob(jobId)
        return repo.queryFields(jobId, filter, paged = true)
    }

    fun listConsistency(jobId: Long): List<FieldAuditConsistencyItem> {
        requireJob(jobId)
        return repo.findConsistencyByJob(jobId)
    }

    fun deleteJobs(ids: List<Long>): FieldAuditDeleteResult {
        val deleted = ArrayList<Long>()
        val skipped = ArrayList<Long>()
        for (id in ids.distinct()) {
            val job = repo.findJobById(id) ?: continue
            if (job.status == "RUNNING") {
                skipped.add(id)
                continue
            }
            if (job.status == "PAUSED") {
                cancelledJobs.add(id)
                pausedJobs.remove(id)
                synchronized(pauseLock) { pauseLock.notifyAll() }
            }
            repo.deleteJobCascade(id)
            runCatching {
                val dir = config.dataDir.resolve("field-audits/job-$id")
                if (Files.exists(dir)) dir.toFile().deleteRecursively()
            }
            deleted.add(id)
        }
        return FieldAuditDeleteResult(deleted, skipped)
    }

    fun requireJob(jobId: Long): FieldAuditJob =
        repo.findJobById(jobId) ?: throw IllegalArgumentException("字段规范检查任务不存在: $jobId")
}
