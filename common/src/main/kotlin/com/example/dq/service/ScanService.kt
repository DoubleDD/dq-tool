package com.example.dq.service

import com.example.dq.dialect.DbDialect
import com.example.dq.dialect.DialectFactory
import com.example.dq.model.AutoTagMode
import com.example.dq.model.ColumnMeta
import com.example.dq.model.DataSourceConfig
import com.example.dq.model.NullRule
import com.example.dq.model.Range
import com.example.dq.model.ScanColumnView
import com.example.dq.model.ScanJobEvent
import com.example.dq.model.ScanJobView
import com.example.dq.model.ScanRequest
import com.example.dq.model.ScanStatus
import com.example.dq.model.ScanTableView
import com.example.dq.model.TableStat
import com.example.dq.repository.DataSourceRepository
import com.example.dq.repository.MetaCacheRepository
import com.example.dq.repository.ScanRepository
import com.example.dq.repository.SchemaStatRepository
import com.example.dq.scan.ChunkRunner
import com.example.dq.scan.ScanAiTracker
import com.example.dq.scan.ScanExecutor
import com.example.dq.util.ConnectionFailureClassifier
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.slf4j.LoggerFactory
import java.sql.Connection

/**
 * 扫描任务生命周期:创建/规划/进度/取消/断点续扫。
 *
 * 结构元数据口径(与浏览/导出等非扫描功能相反):**扫描只从原始库读、只往本地 H2 缓存写**。
 * 规划表时用业务库字典拿到最新表/字段/索引,再整粒度覆盖本地结构缓存(每次扫描都覆盖,
 * 包括「表无字段/已删除」这类结果),绝不从 H2 读结构——缓存可能陈旧,而扫描结果必须反映原始库真实状态。
 * 所有元数据缓存写入经 [com.example.dq.repository.MetaWriteQueue] 全局单线程串行,
 * 扫描 worker 并发再高也只有一个 H2 写者,不会并发写元数据表。
 */
class ScanService(
    private val repo: ScanRepository,
    private val dsRepo: DataSourceRepository,
    private val schemaStatRepo: SchemaStatRepository,
    private val metaCacheRepo: MetaCacheRepository,
    private val dataSourceService: DataSourceService,
    private val dialectFactory: DialectFactory,
    private val systemSettings: SystemSettingsService,
    private val executor: ScanExecutor,
    private val chunkRunner: ChunkRunner,
    private val autoTagService: AutoTagService,
    private val scanDocService: ScanDocService,
    private val aiTracker: ScanAiTracker,
) {

    private val objectMapper = jacksonObjectMapper()

    /**
     * 发起扫描:只做本地校验与落任务行,立即返回 jobId。
     *
     * 表清单拉取(必连业务库)、结构缓存同步与 scan_table 落库全部交给后台 [bootstrapJob]:
     * 这几步是 createScan 里唯一的重活(远程/大 schema 的字典查询、半死库的建连),之前跑在请求线程上,
     * 会让 POST /scans 卡住几十秒甚至分钟级。任务先以 PENDING、total_tables=0 落库,前端照常轮询详情页即可。
     */
    fun createScan(req: ScanRequest): Long {
        val datasourceId = requireNotNull(req.datasourceId) { "数据源 id 不能为空" }
        val schema = requireNotNull(req.schema) { "schema 不能为空" }
        // 本地 H2 读取,仅确认数据源存在(真正的建连放后台,慢库不再阻塞请求)
        dataSourceService.get(datasourceId)

        val rulesJson = objectMapper.writeValueAsString(req.nullRules ?: emptyList<NullRule>())
        // 并发 worker 数:null 表示用全局设置(页面「系统设置」可改,兜底配置文件默认);校验合法范围(1~128)。
        // 无论是否自定义都调用 resize,保证每次扫描的池大小与本次任务设定一致(避免上次设置残留)
        val workers = req.workers?.let { it.coerceIn(1, 128) }
        executor.resize(workers ?: systemSettings.scanSettings().workers)
        // 任务级采样行数:非法值(<1)钳到 1,与系统设置保存口径一致;null 表示用全局默认(规划采样表时回落)
        val sampleRows = req.sampleRows?.coerceAtLeast(1)
        // AI 打标对已有标记表的处理模式:非法值按 SKIP(老行为)
        val autoTagMode = AutoTagMode.parse(req.autoTagMode)
        // 表清单未知:先落 total_tables=0,后台拉回后回填;db_version 同理
        val jobId = repo.insertJob(datasourceId, req.database, schema, req.forceFull, rulesJson, 0,
            req.autoTag, workers, req.genDoc ?: true, null, sampleRows, autoTagMode)
        executor.submit { bootstrapJob(jobId, req) }
        return jobId
    }

    /**
     * 任务引导(后台线程):拉表清单 → 同步结构缓存 → 落 scan_table → 转 RUNNING 并提交表规划。
     * 原来同步实现里这些校验错误直接抛给 HTTP;异步后统一落任务 error(状态 FAILED),由详情页「错误信息」展示。
     */
    internal fun bootstrapJob(jobId: Long, req: ScanRequest) {
        val job = repo.findJob(jobId) ?: return
        // 已被取消/结束的任务不再引导
        if (job.status != ScanStatus.PENDING) return
        try {
            val datasourceId = job.datasourceId
            val dialect = dialectFactory.get(dataSourceService.get(datasourceId).dbType!!)
            // 只选了少量表时按表名过滤字典查询:Oracle/DM 的表清单 SQL 带逐表体积子查询,整库拉取代价很高
            val explicit = req.tables?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
            val filtered = !explicit.isNullOrEmpty() && explicit.size <= MAX_FILTERED_TABLES
            var all: List<TableStat>
            var dbVersion: String? = null
            dataSourceService.getConnection(datasourceId, job.dbName).use { conn ->
                all = if (filtered) dialect.listTables(conn, job.schemaName, explicit!!)
                else dialect.listTables(conn, job.schemaName)
                // 顺带快照目标数据库版本号(扫描记录详情页「数据库类型」旁展示);取不到不影响扫描
                try {
                    dbVersion = conn.metaData.databaseProductVersion?.takeIf { it.isNotBlank() }
                } catch (ignored: Exception) {
                    // 降级:部分驱动/受限账号读不到版本号,仅详情页少一列展示,不影响扫描
                    log.debug("读取数据库版本号失败(不影响扫描): {}", ignored.message)
                }
            }
            val cached = all.map {
                MetaCacheRepository.CachedTable(it.name ?: "", it.comment, it.storageInfo, it.estRows, it.sizeBytes)
            }
            if (filtered) {
                // 过滤清单不是全量:只按表合并缓存,避免把本地表清单冲成部分清单
                metaCacheRepo.mergeTablesAsync(datasourceId, normalizeDb(job.dbName), job.schemaName, cached)
            } else {
                // 全量清单:顺带刷新库列表缓存与表级结构缓存(聚合计数与体积即可,零额外查询)
                // 缓存写一律火忘提交(单写线程 FIFO,先提交先执行),不阻塞扫描线程
                schemaStatRepo.upsertAsync(datasourceId, job.dbName,
                    SchemaStatRepository.CachedStat(job.schemaName, all.size, sumSize(all)))
                metaCacheRepo.replaceTablesAsync(datasourceId, normalizeDb(job.dbName), job.schemaName, cached)
            }
            var targets = all
            if (!explicit.isNullOrEmpty()) {
                val wanted = explicit.toSet()
                targets = all.filter { it.name != null && it.name in wanted }
                if (targets.isEmpty()) {
                    throw IllegalArgumentException("选中的表在库中不存在")
                }
            }
            // 表大小上限:超过上限的表直接不纳入任务;大小未知的表(null)不参与过滤
            val maxTableSizeBytes = req.maxTableSizeBytes
            if (maxTableSizeBytes != null) {
                targets = targets.filter { t -> t.sizeBytes == null || t.sizeBytes <= maxTableSizeBytes }
                if (targets.isEmpty()) {
                    throw IllegalArgumentException("没有不超过大小上限的表可扫描")
                }
            }
            if (targets.isEmpty()) {
                throw IllegalArgumentException("该库下没有表")
            }

            repo.updateJobTotalTables(jobId, targets.size)
            repo.updateJobDbVersion(jobId, dbVersion)
            val scanTableIds = repo.insertScanTables(jobId, targets)
            repo.markJobRunning(jobId)
            scanTableIds.forEach { id -> executor.submit { planTable(id) } }
        } catch (e: Exception) {
            log.warn("扫描任务引导失败 jobId={}: {}", jobId, e.message)
            repo.finishJob(jobId, ScanStatus.FAILED, e.message ?: e.javaClass.simpleName)
        }
    }

    /** 表级规划:取字段、选分段键、判定采样、计算分段、入队 */
    internal fun planTable(scanTableId: Long) {
        val table = repo.findScanTable(scanTableId) ?: return
        val job = repo.findJob(table.jobId)
        if (job == null || job.status != ScanStatus.RUNNING) {
            return
        }
        try {
            val ds = dataSourceService.get(job.datasourceId)
            val dialect = dialectFactory.get(ds.dbType!!)
            val settings = systemSettings.scanSettings()
            val tableName = table.tableName!!
            var ranges: List<Range> = emptyList()
            dataSourceService.getConnection(job.datasourceId, job.dbName).use { conn ->
                // 结构真源永远是原始库:扫描只从业务库字典读,绝不读本地 H2 缓存
                val cols = dialect.listColumns(conn, job.schemaName, tableName)
                // 拿到最新字段后整粒度覆盖本地缓存(空字段表也覆盖为「空 + 就绪」,不留旧结构)
                overwriteStructureCache(job, conn, dialect, tableName, cols)
                if (cols.isEmpty()) {
                    // 空表/无字段表不算失败:已打无字段标记,按结果全 0 置 DONE 跳过
                    chunkRunner.completeEmptyTable(scanTableId)
                    return
                }
                val chunkKey = dialect.pickChunkKey(cols)
                val sampled = !job.forceFull && overThreshold(ds, table)
                ranges = if (sampled) {
                    listOf(Range.whole())
                } else {
                    dialect.planChunks(
                        conn, job.schemaName, tableName,
                        chunkKey, effectiveEstRows(table.estRows, table.sizeBytes),
                        settings.chunksPerTable
                    )
                }
                repo.markTablePlanned(
                    scanTableId, chunkKey?.name,
                    // 采样行数快照:任务级配置优先,未配置回落全局默认;执行侧(ChunkRunner)按表级快照取值
                    sampled, if (sampled) job.sampleRows?.toLong() ?: settings.sampleRows else null, ranges.size
                )
            }
            val chunkIds = ArrayList<Long>()
            for (i in ranges.indices) {
                val r = ranges[i]
                chunkIds.add(repo.insertChunk(scanTableId, i, r.start, r.end, r.nullChunk))
            }
            chunkIds.forEach { id -> executor.submit { chunkRunner.run(id) } }
        } catch (e: Exception) {
            log.warn("表规划失败 scanTableId={}: {}", scanTableId, e.message)
            chunkRunner.failTable(scanTableId, "规划失败: " + e.message)
        }
    }

    /**
     * 扫描结构缓存覆盖(只写不读):把刚从原始库读到的字段/索引按最新结果整粒度覆盖进本地 H2。
     *
     * 扫描是结构真源,[cols] 为空(表不存在/无字段)时同样覆盖——字段清空、索引清空、无字段标记置真,
     * 避免源库删列删表后本地仍残留旧结构。所有写操作经 [MetaCacheRepository] →
     * [com.example.dq.repository.MetaWriteQueue] **火忘提交**(单写线程串行落库,失败只记日志),
     * 扫描 worker 不排队等写库;只有索引查询(listIndexes)在扫描连接上同步执行。
     */
    private fun overwriteStructureCache(
        job: ScanRepository.JobRow,
        conn: Connection,
        dialect: DbDialect,
        tableName: String,
        cols: List<ColumnMeta>,
    ) {
        val db = normalizeDb(job.dbName)
        try {
            metaCacheRepo.replaceColumnsAsync(job.datasourceId, db, job.schemaName, tableName,
                cols.mapIndexed { i, c -> MetaCacheRepository.CachedColumn(
                    i, c.name, c.typeName, c.displayType, c.jdbcType, c.nullable,
                    c.defaultValue, c.comment, c.primaryKey, c.pkSeq, c.uniqueIndexFirst) })
            // 表有字段则清残留标记;空字段表标记置真(表不存在/无字段,扫描按空表跳过)
            metaCacheRepo.setNoColumnsAsync(job.datasourceId, db, job.schemaName, tableName, cols.isEmpty())
            // 空字段表不查索引(IOT 溢出段等查也无意义),直接清空
            val indexes = if (cols.isEmpty()) emptyList() else dialect.listIndexes(conn, job.schemaName, tableName)
            metaCacheRepo.replaceIndexesAsync(job.datasourceId, db, job.schemaName, tableName,
                indexes.flatMap { ix -> ix.columns.mapIndexed { i, col ->
                    MetaCacheRepository.CachedIndex(ix.name, ix.unique, i, col) } })
        } catch (e: Exception) {
            log.debug("扫描时同步结构缓存失败(不影响扫描): {}", e.message)
        }
    }

    private fun overThreshold(ds: DataSourceConfig, table: ScanTableView): Boolean {
        val settings = systemSettings.scanSettings()
        val rowThreshold = ds.rowThreshold ?: settings.rowThreshold
        val sizeThreshold = ds.sizeThresholdBytes ?: settings.sizeThresholdBytes
        if (table.estRows != null && table.estRows > rowThreshold) {
            return true
        }
        return table.sizeBytes != null && table.sizeBytes > sizeThreshold
    }

    /** 表清单的数据+索引总字节;全部为 null(方言不支持)时返回 null */
    private fun sumSize(tables: List<TableStat>): Long? {
        if (tables.none { it.sizeBytes != null }) {
            return null
        }
        return tables.sumOf { it.sizeBytes ?: 0L }
    }

    /** 无库概念方言的 database 归一为空串,与 meta_* 缓存口径一致 */
    private fun normalizeDb(database: String?): String = database ?: ""

    // ---------- 查询 ----------

    /** 全局默认的并发 worker 线程数(页面「系统设置」可改),供前端弹窗展示默认值 */
    fun defaultWorkers(): Int = systemSettings.scanSettings().workers

    fun listJobs(datasourceId: Long?, dbName: String?, schemaName: String?): List<ScanJobView> {
        val dsNames = dsRepo.findAll().associate { it.id to it.name }
        val jobs = repo.listJobs(datasourceId, dbName, schemaName)
        val eventsByJob = repo.listJobEventsByJob(jobs.map { it.id })
        return jobs.map { j ->
            toView(j, dsNames[j.datasourceId], null, eventsByJob.getOrDefault(j.id, emptyList()))
        }
    }

    fun getJob(jobId: Long): ScanJobView {
        val job = repo.findJob(jobId)
            ?: throw IllegalArgumentException("任务不存在: $jobId")
        val dsName = dsRepo.findById(job.datasourceId)?.name
        return toView(job, dsName, repo.listScanTables(jobId), repo.listJobEvents(jobId))
    }

    fun getColumns(jobId: Long, tableName: String): List<ScanColumnView> {
        val table = repo.findScanTableByName(jobId, tableName)
            ?: throw IllegalArgumentException("任务中不存在该表: $tableName")
        return repo.listScanColumns(table.id)
    }

    /** 每表最近一次表级 DONE 的扫描快照(跨任务,供最新扫描结果导出) */
    fun latestDoneTables(datasourceId: Long, dbName: String?, schemaName: String): List<ScanTableView> =
        repo.latestDoneScanTables(datasourceId, dbName, schemaName).values.toList()

    /** 按 scan_table 快照行 id 取字段结果(供跨任务快照导出,与 getColumns(jobId, tableName) 重载) */
    fun getColumns(scanTableId: Long): List<ScanColumnView> = repo.listScanColumns(scanTableId)

    /** 数据源名(导出概览 sheet 展示用) */
    fun datasourceName(datasourceId: Long): String? = dsRepo.findById(datasourceId)?.name

    fun getTable(jobId: Long, tableName: String): ScanTableView =
        repo.findScanTableByName(jobId, tableName)
            ?: throw IllegalArgumentException("任务中不存在该表: $tableName")

    private fun toView(
        j: ScanRepository.JobRow, dsName: String?, tables: List<ScanTableView>?,
        events: List<ScanJobEvent>,
    ): ScanJobView {
        var rules: List<NullRule> = emptyList()
        if (!j.nullRulesJson.isNullOrBlank()) {
            try {
                rules = objectMapper.readValue(j.nullRulesJson, object : TypeReference<List<NullRule>>() {})
            } catch (ignored: Exception) {
                // 落库的空值规则解析失败(老版本格式/数据损坏):任务详情按无规则展示,留痕便于排查
                log.warn("任务 {} 的 null_rules 解析失败,按无规则展示: {}", j.id, ignored.message)
            }
        }
        val dbType = dsRepo.findById(j.datasourceId)?.dbType
        return ScanJobView(
            j.id, j.datasourceId, dsName, dbType, j.dbName, j.schemaName, j.status,
            j.forceFull, rules, j.totalTables, j.doneTables, progress(j, tables), j.error,
            j.createdAt, j.startedAt, j.finishedAt, events, tables, j.workers,
            j.autoTag, j.genDoc, aiTracker.progress(j.id), j.dbVersion,
            j.sampleRows, j.autoTagMode
        )
    }

    /** 任务总进度:按各表估算行数加权 */
    private fun progress(j: ScanRepository.JobRow, tables: List<ScanTableView>?): Double {
        if (j.status == ScanStatus.DONE) {
            return 100.0
        }
        val ts = tables ?: repo.listScanTables(j.id)
        if (ts.isEmpty()) {
            return 0.0
        }
        var sumWeight = 0.0
        var sumDone = 0.0
        for (t in ts) {
            val estRows = t.estRows
            val weight = if (estRows != null && estRows > 0) estRows.toDouble() else 1.0
            val fraction = when (t.status) {
                ScanStatus.DONE -> 1.0
                // 终态表不再前进,按完成计入避免进度条卡住
                ScanStatus.FAILED, ScanStatus.CANCELED -> 1.0
                else -> if (t.totalChunks > 0) t.doneChunks.toDouble() / t.totalChunks else 0.0
            }
            sumWeight += weight
            sumDone += weight * fraction
        }
        val raw = if (sumWeight > 0) sumDone * 100.0 / sumWeight else 0.0
        // AI 后续(自动打标/表描述)串行收尾期间任务仍为 RUNNING:表级进度已满是 100,但任务未完成,封顶 99
        return if (j.status == ScanStatus.RUNNING && raw >= 100.0) 99.0 else raw
    }

    // ---------- 取消 / 断点续扫 ----------

    /** 删除任务:进行中(PENDING/RUNNING)的任务需先取消,删除会清掉全部分段与字段统计 */
    fun delete(jobId: Long) {
        val job = repo.findJob(jobId)
            ?: throw IllegalArgumentException("任务不存在: $jobId")
        if (job.status == ScanStatus.PENDING || job.status == ScanStatus.RUNNING) {
            throw IllegalStateException("任务正在进行中,请先取消再删除")
        }
        repo.deleteCascade(jobId)
    }

    fun cancel(jobId: Long) {
        val job = repo.findJob(jobId)
            ?: throw IllegalArgumentException("任务不存在: $jobId")
        if (job.status != ScanStatus.RUNNING && job.status != ScanStatus.PENDING) {
            return
        }
        repo.updateJobStatus(jobId, ScanStatus.CANCELED)
        repo.cancelPendingChunksByJob(jobId)
        for (c in repo.listRunningChunksByJob(jobId)) {
            executor.cancelStatement(c.id)
        }
        for (t in repo.listScanTables(jobId)) {
            if (t.status == ScanStatus.PENDING || t.status == ScanStatus.RUNNING) {
                repo.finishTable(t.id, ScanStatus.CANCELED, null, null)
            }
        }
        repo.finishJob(jobId, ScanStatus.CANCELED, null)
    }

    /**
     * 手动结束任务:用于 AI 后续(自动打标/表描述)挂起导致进度卡 99% 等场景,把任务直接落到终态。
     * 与 cancel 相同地中断仍在执行的扫描部分,但收尾为 DONE(有失败表则 FAILED)而非 CANCELED——
     * 结束后不可续扫;仍在排队/挂起的 AI 后续被放弃(计数清零,不再等待其销记)
     */
    fun finish(jobId: Long) {
        val job = repo.findJob(jobId)
            ?: throw IllegalArgumentException("任务不存在: $jobId")
        if (job.status != ScanStatus.RUNNING && job.status != ScanStatus.PENDING) {
            return
        }
        aiTracker.withJobLock(jobId) {
            // 先置 CANCELED 挡住运行中分段/迟到的 AI 销记的收尾联动(tryFinishJob 只认 RUNNING),与 cancel 同理
            repo.updateJobStatus(jobId, ScanStatus.CANCELED)
            repo.cancelPendingChunksByJob(jobId)
            for (c in repo.listRunningChunksByJob(jobId)) {
                executor.cancelStatement(c.id)
            }
            for (t in repo.listScanTables(jobId)) {
                if (t.status == ScanStatus.PENDING || t.status == ScanStatus.RUNNING) {
                    repo.finishTable(t.id, ScanStatus.CANCELED, null, null)
                }
            }
            // 放弃仍在排队/挂起的 AI 后续:清零计数,不再等它们销记
            aiTracker.reset(jobId)
            val failed = repo.listScanTables(jobId).count { it.status == ScanStatus.FAILED }
            if (failed > 0) {
                repo.finishJob(jobId, ScanStatus.FAILED, "手动结束,$failed 张表统计失败")
            } else {
                repo.finishJob(jobId, ScanStatus.DONE, null)
            }
        }
    }

    /** 断点续扫:校验结构未变,未完成的段重新入队 */
    fun resume(jobId: Long) {
        val job = repo.findJob(jobId)
            ?: throw IllegalArgumentException("任务不存在: $jobId")
        if (job.status != ScanStatus.CANCELED && job.status != ScanStatus.INTERRUPTED
            && job.status != ScanStatus.FAILED
        ) {
            throw IllegalStateException("只有已取消/已中断/失败的任务才能续扫,当前状态: " + job.status)
        }
        val ds = dataSourceService.get(job.datasourceId)
        val dialect = dialectFactory.get(ds.dbType!!)

        // 建任务是异步的:引导阶段就失败(如选中的表不存在)的任务没有 scan_table 行,续扫只会空转收尾
        val tables = repo.listScanTables(jobId)
        if (tables.isEmpty()) {
            throw IllegalStateException("任务没有可续扫的表(建任务时未拉回表清单),请重新发起扫描")
        }

        // 续扫时恢复任务创建时设定的并发数(老任务无记录则用全局设置默认)
        executor.resize(job.workers ?: systemSettings.scanSettings().workers)
        repo.markJobRunning(jobId)
        for (t in tables) {
            if (t.status == ScanStatus.DONE) {
                // DONE 表不重跑统计,但补齐 AI 后续:中断/取消会丢队列中的 AI 任务;
                // 已打标/已有描述/开关关闭/已熔断的表由服务内部幂等跳过(不计数)
                autoTagService.submit(jobId, t.id)
                scanDocService.submit(jobId, t.id)
                continue
            }
            // 表不存在或没有字段(如 Oracle IOT 溢出段):打无字段标记并按空表跳过,不再让整个任务失败
            var noColumns = false
            try {
                dataSourceService.getConnection(job.datasourceId, job.dbName).use { conn ->
                    val cols = dialect.listColumns(conn, job.schemaName, t.tableName!!)
                    // 续扫也是扫描:结构只从原始库读,拿到最新结果后同样整粒度覆盖本地缓存
                    overwriteStructureCache(job, conn, dialect, t.tableName!!, cols)
                    if (cols.isEmpty()) {
                        noColumns = true
                        return@use
                    }
                    val chunkKey = dialect.pickChunkKey(cols)
                    val newKey = chunkKey?.name
                    if (t.totalChunks > 0 && newKey != t.chunkKey) {
                        throw IllegalStateException(
                            "表 " + t.tableName + " 的分段键已变化(" + t.chunkKey + " -> " + newKey + "),请重新发起扫描"
                        )
                    }
                }
            } catch (e: IllegalStateException) {
                repo.finishJob(jobId, ScanStatus.FAILED, e.message)
                throw e
            } catch (e: Exception) {
                if (ConnectionFailureClassifier.isConnectionFailure(e)) {
                    // 连接级失败(断网等)不算扫描失败:任务状态还原为进入前状态,恢复网络后可再续扫
                    repo.restoreJobStatus(jobId, job.status)
                    throw IllegalStateException("数据源连接失败,请恢复网络后再续扫: " + e.message, e)
                }
                repo.finishJob(jobId, ScanStatus.FAILED, e.message)
                throw IllegalStateException("续扫校验失败: " + e.message, e)
            }
            if (noColumns) {
                // 无字段标记已由 overwriteStructureCache 写入,这里只按空表跳过
                chunkRunner.completeEmptyTable(t.id)
                continue
            }

            if (t.totalChunks == 0) {
                // 规划未完成,重新规划
                repo.deleteChunks(t.id)
                executor.submit { planTable(t.id) }
            } else {
                repo.resetUnfinishedChunks(t.id)
                repo.markTableRunning(t.id)
                for (c in repo.listChunks(t.id)) {
                    if (c.status == ScanStatus.PENDING) {
                        executor.submit { chunkRunner.run(c.id) }
                    }
                }
            }
        }

        // 极端情况:上次中断发生在最后一张表完成之后、任务收尾之前;有 AI 后续时等其清零后收尾
        val after = repo.listScanTables(jobId)
        if (after.all { it.status == ScanStatus.DONE }) {
            aiTracker.tryFinishJob(jobId)
        }
    }

    /** 应用重启恢复:运行中的任务标记为中断,可手动续扫 */
    fun recoverAfterRestart() {
        val jobs = repo.markRunningJobsInterrupted()
        val chunks = repo.markRunningChunksCanceled()
        if (jobs > 0) {
            log.info("检测到 {} 个未完成任务已标记为 INTERRUPTED({} 个运行中分段已重置),可通过续扫继续", jobs, chunks)
        }
    }

    internal companion object {
        /** 估算行数缺失(null/0)但表体积不小于此值时,按体积反推行数用于分段,避免大表被当小表整表一条 SQL */
        const val EST_FALLBACK_MIN_BYTES = 128L * 1024 * 1024

        /** 反推行数用的经验行宽(含索引的 pg_total_relation_size 口径,偏保守) */
        const val EST_FALLBACK_ROW_BYTES = 100L

        /**
         * 分段规划用的有效估算行数:统计信息的估算行数为空/0 而表体积不小时(统计未收集/被重置),
         * 按 体积 ÷ 经验行宽 反推,使分段仍然生效;体积也很小或未知时返回原值(0 = 不分段)
         */
        fun effectiveEstRows(estRows: Long?, sizeBytes: Long?): Long {
            if (estRows != null && estRows > 0) return estRows
            if (sizeBytes != null && sizeBytes >= EST_FALLBACK_MIN_BYTES) {
                return sizeBytes / EST_FALLBACK_ROW_BYTES
            }
            return 0L
        }

        val log = LoggerFactory.getLogger(ScanService::class.java)

        /**
         * 「按表名过滤字典查询」的表数上限:超过则退回整库拉取后内存过滤。
         * Oracle 的 IN 列表元素上限是 1000(ORA-01795),留出余量按 500 计。
         */
        const val MAX_FILTERED_TABLES = 500
    }
}
