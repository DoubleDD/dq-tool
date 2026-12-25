package com.example.dq.service

import com.example.dq.dialect.DbDialect
import com.example.dq.dialect.DialectFactory
import com.example.dq.model.ColumnMeta
import com.example.dq.model.DataSourceConfig
import com.example.dq.model.IndexMeta
import com.example.dq.model.ScanStatus
import com.example.dq.model.SchemaColumn
import com.example.dq.model.SchemaDictApplyResult
import com.example.dq.model.SchemaDictDescRequest
import com.example.dq.model.SchemaStat
import com.example.dq.model.TablePageResult
import com.example.dq.model.TableStat
import com.example.dq.repository.MetaCacheRepository
import com.example.dq.repository.ScanRepository
import com.example.dq.repository.SchemaDocRepository
import com.example.dq.repository.SchemaStatRepository
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.sql.Types
import java.time.LocalDateTime

/** 库/表元数据查询(同步、快速路径) */
class MetadataService(
    private val dataSourceService: DataSourceService,
    private val dialectFactory: DialectFactory,
    private val scanRepository: ScanRepository,
    private val schemaStatRepo: SchemaStatRepository,
    private val schemaDocRepo: SchemaDocRepository,
    private val metaCacheRepo: MetaCacheRepository,
    private val tagService: TagService? = null,
) {

    /**
     * 回源失败降级本地缓存编排:连接不可达时写数据源标记并返回已有缓存,回源成功则让标记自愈。
     * 库/schema/表/字段/索引/库概览的浏览与刷新路径共用
     */
    private val cacheFallback = CacheFallback(
        onFailure = { id, message, kind -> dataSourceService.markConnFailure(id, message, kind) },
        onSuccess = { id -> dataSourceService.markConnRecovered(id) },
    )

    private val log = LoggerFactory.getLogger(MetadataService::class.java)

    /** 本次调用是否因数据源连接失败降级读了本地缓存(壳层写响应头用) */
    fun consumeCacheFallback(): Boolean = cacheFallback.consumeFallback()

    /** dbType 在数据源保存时一定已写入,此处直接解空 */
    private fun dialectOf(ds: DataSourceConfig) = dialectFactory.get(ds.dbType!!)

    /**
     * 数据源级库清单(多库方言的 database 列表;单库方言恒为空列表):本地缓存优先。
     * 缓存存全量,白名单在读取路径过滤(与 schema_stat 一致);refresh=true 从业务库拉最新并覆盖缓存。
     * 回源遇网络不可达且本地有缓存时降级返回缓存(见 [cacheFallback]);
     * 缓存从未建立时再降级到本地沉淀推导(meta_table/schema_stat 见过的库名,见 [databasesFromLocalStats])
     */
    @Throws(SQLException::class)
    fun listDatabases(datasourceId: Long, unfiltered: Boolean = false, refresh: Boolean = false): List<String> {
        val ds = dataSourceService.get(datasourceId)
        val dialect = dialectOf(ds)
        val multiDb = dialect.supportsMultiDatabase()
        val cacheReady = metaCacheRepo.isDatabaseListReady(datasourceId)
        val cached = if (cacheReady) metaCacheRepo.listNames(datasourceId, "") else null
        // 多库方言运行期自愈判定(不依赖离线 DELETE 迁移):
        // 1) db_name='' 存在 SCHEMA 标记 → 历史 bug 把 schema 名写进了库清单槽位;
        // 2) DATABASE 标记就绪但行数为 0 → V61 清理漏删 DATABASE 标记或异常写空。
        // 两种脏态均视为缓存不可信:跳过缓存直接回源重建真实库清单并原子清掉非法 SCHEMA 标记;
        // 若此时业务库不可达,hasCache=false 会自然降级走 databasesFromLocalStats 本地沉淀推导(绝不返回脏 schema 名)
        val polluted = multiDb && metaCacheRepo.isSchemaListReady(datasourceId, "")
        val cacheHealthy = cached != null && !polluted && (!multiDb || cached.isNotEmpty())
        val all = if (!refresh && cacheHealthy) {
            cached
        } else {
            cacheFallback.fetch(
                datasourceId,
                hasCache = { cacheHealthy },
                readCache = { cached.orEmpty() },
                readSnapshot = { databasesFromLocalStats(datasourceId, dialect) },
            ) {
                val fresh = fetchDatabases(datasourceId)
                metaCacheRepo.replaceDatabases(datasourceId, fresh, clearEmptySchemaFlag = multiDb)
                fresh
            }
        }
        if (unfiltered) return all
        return applySchemaFilter(all, ds.schemaFilter, dialect.systemSchemas())
    }

    /** 实时库清单(不经缓存):单库方言的「库」就是 schema,按 dialect 统一口径回落,不能只取 listDatabases */
    @Throws(SQLException::class)
    private fun fetchDatabases(datasourceId: Long): List<String> {
        val ds = dataSourceService.get(datasourceId)
        val dialect = dialectOf(ds)
        dataSourceService.getConnection(datasourceId).use { conn ->
            return dialect.listDatabasesOrSchemas(conn)
        }
    }

    /** 字典名与候选库名的匹配结果 */
    data class DictMatch(val matched: List<DictMatched>, val unmatched: List<String>, val unmatchedTotal: Int)

    /** 一条命中:dictKey 字典键(取描述),candidate 目标数据源真实库名(回写/展开 schema 用) */
    data class DictMatched(val dictKey: String, val candidate: String)

    companion object {
        /**
         * 库过滤规则:未配置白名单(null/空)时用**默认规则** —— 全部业务库(排除方言系统库),
         * 与「库过滤」页签「系统库默认不勾选」的前端口径一致;配置了白名单则只保留名单内的库(保持方言返回顺序)。
         *
         * 系统库清单由调用方传入方言的 [com.example.dq.dialect.DbDialect.systemSchemas](小写,比对大小写不敏感);
         * 需要全量(含系统库)的入口(库过滤页签回填、元数据批量同步、缓存写入)一律走 unfiltered=true 旁路。
         * 想包含系统库时,在库过滤页签勾上并保存即可(写入显式白名单)。
         */
        fun applySchemaFilter(databases: List<String>, filter: List<String>?, systemSchemas: Set<String>): List<String> {
            if (filter.isNullOrEmpty()) {
                return databases.filterNot { it.lowercase() in systemSchemas }
            }
            return databases.filter { it in filter }
        }

        /** 批量设置描述:未命中库名样例最多返回条数(完整总数走 unmatchedTotal) */
        private const val UNMATCHED_SAMPLE_LIMIT = 50

        /**
         * 字典表行解析(库名 -> 描述):两侧 trim,库名或描述为空的行跳过并计数(不清空已有描述);
         * 同名库后者覆盖,LinkedHashMap 保持首次出现顺序
         */
        fun parseDictRows(rows: List<Pair<String?, String?>>): Pair<LinkedHashMap<String, String>, Int> {
            val dict = LinkedHashMap<String, String>()
            var skipped = 0
            for ((rawName, rawDesc) in rows) {
                val name = rawName?.trim().orEmpty()
                val desc = rawDesc?.trim().orEmpty()
                if (name.isEmpty() || desc.isEmpty()) {
                    skipped++
                } else {
                    dict[name] = desc
                }
            }
            return dict to skipped
        }

        /**
         * 精准匹配:trim 后完全相等、忽略大小写(字典名与候选库名分属两套环境,标识符大小写习惯常不一致)。
         * matched 为命中条目(字典顺序),同时带字典键(取描述)与候选真实库名(回写用);
         * 候选间仅大小写不同视为同一库,取清单顺序第一个;未命中库名样例截断前 [UNMATCHED_SAMPLE_LIMIT] 个,总数走 unmatchedTotal
         */
        fun matchDictDescriptions(dict: Map<String, String>, candidates: Collection<String>): DictMatch {
            val byLower = LinkedHashMap<String, String>()
            for (candidate in candidates) byLower.putIfAbsent(candidate.lowercase(), candidate)
            val matched = ArrayList<DictMatched>()
            val unmatched = ArrayList<String>()
            var unmatchedTotal = 0
            for (name in dict.keys) {
                val hit = byLower[name.lowercase()]
                if (hit != null) {
                    matched.add(DictMatched(name, hit))
                } else {
                    unmatchedTotal++
                    if (unmatched.size < UNMATCHED_SAMPLE_LIMIT) unmatched.add(name)
                }
            }
            return DictMatch(matched, unmatched, unmatchedTotal)
        }
    }

    /**
     * 某库的 schema 清单(单库方言 schema 即用户眼中的库):本地缓存优先,断网时有缓存即可正常浏览。
     * 缓存存全量,白名单在读取路径过滤;refresh=true 从业务库拉最新并覆盖缓存;
     * 回源遇网络不可达且本地有缓存时降级返回缓存(见 [cacheFallback]);
     * 缓存从未建立时再降级到库概览缓存推导(schema_stat,见 [schemasFromLocalStats])
     */
    @Throws(SQLException::class)
    fun listSchemas(datasourceId: Long, database: String?, unfiltered: Boolean = false, refresh: Boolean = false): List<String> {
        val ds = dataSourceService.get(datasourceId)
        val dialect = dialectOf(ds)
        val db = schemaCacheDb(dialect, datasourceId, database)
        // 多库方言的 db_name='' 是数据源级库清单槽位,默认库未解析时严禁按空串槽位读写 schema 清单
        val canCache = !dialect.supportsMultiDatabase() || db.isNotEmpty()
        val cacheReady = canCache && metaCacheRepo.isSchemaListReady(datasourceId, db)
        val all = if (!refresh && cacheReady) {
            metaCacheRepo.listNames(datasourceId, db)
        } else {
            cacheFallback.fetch(
                datasourceId,
                hasCache = { cacheReady },
                readCache = { metaCacheRepo.listNames(datasourceId, db) },
                readSnapshot = { schemasFromLocalStats(datasourceId, ds, dialect, database) },
            ) {
                val fresh = fetchSchemas(datasourceId, database)
                // 连接已建立、默认库已解析,重取缓存键;多库方言若仍未解析出库名则不落盘,避免写进库清单槽位
                val targetDb = schemaCacheDb(dialect, datasourceId, database)
                if (!dialect.supportsMultiDatabase() || targetDb.isNotEmpty()) {
                    metaCacheRepo.replaceSchemas(datasourceId, targetDb, fresh)
                }
                fresh
            }
        }
        // 多库方言(SQL Server)的 schema(dbo 等)不属于白名单语义,只过滤单库方言的 schema(即用户眼中的「库」)
        if (unfiltered || dialect.supportsMultiDatabase()) return all
        return applySchemaFilter(all, ds.schemaFilter, dialect.systemSchemas())
    }

    /** 实时 schema 清单(不经缓存) */
    @Throws(SQLException::class)
    private fun fetchSchemas(datasourceId: Long, database: String?): List<String> {
        val ds = dataSourceService.get(datasourceId)
        val dialect = dialectOf(ds)
        dataSourceService.getConnection(datasourceId, database).use { conn ->
            return dialect.listSchemas(conn)
        }
    }

    @Throws(SQLException::class)
    fun listTables(datasourceId: Long, database: String?, schema: String, refresh: Boolean = false): List<TableStat> {
        val ds = dataSourceService.get(datasourceId)
        val dbKeys = cacheDbKeys(ds, dialectOf(ds), database)
        val db = dbKeys.first()
        // 读键:优先请求库槽位,默认库额外看空串槽位(见 cacheDbKeys)
        val cacheKey = dbKeys.firstOrNull { metaCacheRepo.isTableCacheReady(datasourceId, it, schema) } ?: db
        val cacheReady = metaCacheRepo.isTableCacheReady(datasourceId, cacheKey, schema)
        if (!refresh && cacheReady) {
            val cached = metaCacheRepo.listTables(datasourceId, cacheKey, schema).map { it.toTableStat() }
            // 缓存就绪仅代表「整粒度拉取过」,不保证行完好(可能被局部删除):缺表时从扫描快照补回
            return fillMissingTablesFromScanSnapshot(datasourceId, dbKeys, schema, cacheKey, cached)
        }
        // 缓存未就绪或强制刷新:从业务库拉最新结构并覆盖本地缓存;回源失败且有缓存则降级返回缓存,
        // 无缓存时再降级到最新扫描快照(还原后回填 meta_table)
        return cacheFallback.fetch(
            datasourceId,
            hasCache = { cacheReady },
            readCache = { metaCacheRepo.listTables(datasourceId, cacheKey, schema).map { it.toTableStat() } },
            readSnapshot = { tablesFromScanSnapshot(datasourceId, dbKeys, schema) },
        ) {
            // 大 schema 的 DPA 快速路径只回表名(不做逐表备注补齐):刷新时用本地已有备注兜底,
            // 避免 2 万张表刷新一次把之前补回的 friendlyName/description 全部冲成空
            val oldComments = if (cacheReady) {
                metaCacheRepo.listTables(datasourceId, cacheKey, schema)
                    .mapNotNull { c -> c.comment?.takeIf { it.isNotBlank() }?.let { c.tableName to it } }
                    .toMap()
            } else emptyMap()
            val fetched = fetchTables(datasourceId, database, schema)
            val fresh = if (oldComments.isEmpty()) fetched else fetched.map { t ->
                if (t.comment.isNullOrBlank() && t.name != null) t.copy(comment = oldComments[t.name]) else t
            }
            metaCacheRepo.replaceTables(datasourceId, db, schema, fresh.map { it.toCached() })
            fresh
        }
    }

    /** 实时表清单(不经缓存) */
    @Throws(SQLException::class)
    private fun fetchTables(datasourceId: Long, database: String?, schema: String): List<TableStat> {
        val ds = dataSourceService.get(datasourceId)
        val dialect = dialectOf(ds)
        dataSourceService.getConnection(datasourceId, database).use { conn ->
            return dialect.listTables(conn, schema)
        }
    }

    /**
     * 表列表服务端分页:筛选/排序/切片都在服务端完成,HTTP 响应只给当前页与汇总。
     * 数据仍读本地 H2 表缓存(缓存未就绪/refresh=true 时走 listTables 回源并覆盖缓存);
     * 行数/大小/扫描时间与前端旧口径一致:已全量扫描的 totalRows/sizeBytes 优先。
     */
    @Throws(SQLException::class)
    fun listTablesPage(
        datasourceId: Long,
        database: String?,
        schema: String,
        page: Int = 1,
        pageSize: Int = 100,
        keyword: String? = null,
        sortField: String? = null,
        sortOrder: String? = null,
        dataFilter: String? = null,
        filterTagId: Long? = null,
        tagIds: List<Long> = emptyList(),
        refresh: Boolean = false,
        allItems: Boolean = false,
    ): TablePageResult {
        val all = listTables(datasourceId, database, schema, refresh)
        val latest = latestScanJobsByTable(datasourceId, database, schema)
        val tagsByTable = if (filterTagId != null || tagIds.isNotEmpty()) {
            tagService?.tableTags(datasourceId, database, schema).orEmpty()
        } else emptyMap()
        return TablePageAssembler.assemble(
            allTables = all, latest = latest, tagsByTable = tagsByTable,
            page = page, pageSize = pageSize, keyword = keyword, sortField = sortField, sortOrder = sortOrder,
            dataFilter = dataFilter, filterTagId = filterTagId, tagIds = tagIds, allItems = allItems,
        )
    }

    /** 表列表页汇总:schema 字段总数;本地缓存优先,refresh=true 回源覆盖;回源失败且有缓存则降级 */
    @Throws(SQLException::class)
    fun countColumns(datasourceId: Long, database: String?, schema: String, refresh: Boolean = false): Long {
        val db = normalizeDb(database)
        val cached = metaCacheRepo.getColumnCount(datasourceId, db, schema)
        if (!refresh && cached != null) return cached
        return cacheFallback.fetch(
            datasourceId,
            hasCache = { cached != null },
            readCache = { cached ?: 0L },
            readSnapshot = { columnCountFromScanSnapshot(datasourceId, database, schema) },
        ) {
            val ds = dataSourceService.get(datasourceId)
            val dialect = dialectOf(ds)
            val count = dataSourceService.getConnection(datasourceId, database).use { conn ->
                dialect.countColumns(conn, schema)
            }
            metaCacheRepo.replaceColumnCount(datasourceId, db, schema, count)
            count
        }
    }

    /** 整库字段清单(表名+字段名+类型;SQL 控制台智能提示用):本地缓存优先;refresh=true 从业务库拉最新并覆盖缓存;回源失败且有缓存则降级 */
    @Throws(SQLException::class)
    fun listSchemaColumns(datasourceId: Long, database: String?, schema: String, refresh: Boolean = false): List<SchemaColumn> {
        val db = normalizeDb(database)
        val cacheReady = metaCacheRepo.isSchemaColumnsReady(datasourceId, db, schema)
        if (!refresh && cacheReady) {
            return metaCacheRepo.listSchemaColumns(datasourceId, db, schema).map { it.toSchemaColumn() }
        }
        // 缓存未就绪或强制刷新:从业务库拉最新并整粒度覆盖本地缓存;回源失败且有缓存则降级
        return cacheFallback.fetch(
            datasourceId,
            hasCache = { cacheReady },
            readCache = { metaCacheRepo.listSchemaColumns(datasourceId, db, schema).map { it.toSchemaColumn() } },
        ) {
            val fresh = fetchSchemaColumns(datasourceId, database, schema)
            metaCacheRepo.replaceSchemaColumns(datasourceId, db, schema, fresh.toCachedSchemaColumns())
            fresh
        }
    }

    /** 实时整库字段清单(不经缓存) */
    @Throws(SQLException::class)
    private fun fetchSchemaColumns(datasourceId: Long, database: String?, schema: String): List<SchemaColumn> {
        val ds = dataSourceService.get(datasourceId)
        val dialect = dialectOf(ds)
        dataSourceService.getConnection(datasourceId, database).use { conn ->
            return dialect.listSchemaColumns(conn, schema)
        }
    }

    /** 分批字段清单(指定表子集):已缓存的表读本地;未缓存或 refresh 的表逐表回源并落缓存;返回请求表集合的并集 */
    @Throws(SQLException::class)
    fun listSchemaColumns(datasourceId: Long, database: String?, schema: String, tables: List<String>, refresh: Boolean): List<SchemaColumn> {
        if (tables.isEmpty()) return emptyList()
        val db = normalizeDb(database)
        // schema 级整库缓存已就绪则视为全部表已缓存;否则看 per-table 分批标记
        val schemaReady = metaCacheRepo.isSchemaColumnsReady(datasourceId, db, schema)
        val cachedTables = if (schemaReady) tables.toSet() else metaCacheRepo.schemaColumnCachedTables(datasourceId, db, schema)
        val toFetch = when {
            refresh -> tables
            schemaReady -> emptyList()
            else -> tables - cachedTables
        }
        if (toFetch.isNotEmpty()) {
            // 回源中途断连时:已有分批缓存的表照常返回(降级),一张都没缓存才把异常抛给前端
            cacheFallback.fetch<Unit>(
                datasourceId,
                hasCache = { cachedTables.isNotEmpty() },
                readCache = { },
            ) {
                val ds = dataSourceService.get(datasourceId)
                val dialect = dialectOf(ds)
                dataSourceService.getConnection(datasourceId, database).use { conn ->
                    // 同一条业务库连接逐表拉取,每张表单独落缓存(成功部分不丢)
                    for (table in toFetch) {
                        val fresh = dialect.listSchemaColumns(conn, schema, table)
                        metaCacheRepo.replaceSchemaTableColumns(datasourceId, db, schema, table, fresh.toCachedSchemaColumns())
                    }
                }
            }
        }
        return metaCacheRepo.listSchemaColumns(datasourceId, db, schema, tables).map { it.toSchemaColumn() }
    }

    /** 单表字段元数据(结构明细:字段名/类型/注释/约束),未扫描的表也可查看;不含扫描统计;回源失败且有缓存则降级 */
    @Throws(SQLException::class)
    fun listTableColumns(datasourceId: Long, database: String?, schema: String, table: String, refresh: Boolean = false): List<ColumnMeta> {
        val ds = dataSourceService.get(datasourceId)
        val dbKeys = cacheDbKeys(ds, dialectOf(ds), database)
        val db = dbKeys.first()
        // 读键:优先请求库槽位,默认库额外看空串槽位(见 cacheDbKeys)
        val cacheKey = dbKeys.firstOrNull { metaCacheRepo.isColumnCacheReady(datasourceId, it, schema, table) } ?: db
        val cacheReady = metaCacheRepo.isColumnCacheReady(datasourceId, cacheKey, schema, table)
        if (!refresh && cacheReady) {
            return metaCacheRepo.listColumns(datasourceId, cacheKey, schema, table).map { it.toColumnMeta() }
        }
        return cacheFallback.fetch(
            datasourceId,
            hasCache = { cacheReady },
            readCache = { metaCacheRepo.listColumns(datasourceId, cacheKey, schema, table).map { it.toColumnMeta() } },
            readSnapshot = { columnsFromScanSnapshot(datasourceId, dbKeys, schema, table) },
        ) {
            val fresh = fetchColumns(datasourceId, database, schema, table)
            metaCacheRepo.replaceColumns(datasourceId, db, schema, table, fresh.mapIndexed { i, c -> c.toCached(i) })
            // 无字段标记联动:访问到没有字段的表(不存在/IOT 溢出段等)打标记供扫描跳过;
            // 有字段则清除残留标记。强制刷新表结构(replaceTables 覆盖)也会还原标记,此处按实测结果重新标定。
            // 降级路径不写该标记(没真正读到业务库,不能据失败结果判定表无字段)
            metaCacheRepo.setNoColumns(datasourceId, db, schema, table, fresh.isEmpty())
            fresh
        }
    }

    /** 实时单表字段(不经缓存) */
    @Throws(SQLException::class)
    private fun fetchColumns(datasourceId: Long, database: String?, schema: String, table: String): List<ColumnMeta> {
        val ds = dataSourceService.get(datasourceId)
        val dialect = dialectOf(ds)
        dataSourceService.getConnection(datasourceId, database).use { conn ->
            return dialect.listColumns(conn, schema, table)
        }
    }

    /** 单表索引结构(索引名/唯一性/索引列),未扫描的表也可查看;回源失败且有缓存则降级 */
    @Throws(SQLException::class)
    fun listTableIndexes(datasourceId: Long, database: String?, schema: String, table: String, refresh: Boolean = false): List<IndexMeta> {
        val db = normalizeDb(database)
        val cacheReady = metaCacheRepo.isIndexCacheReady(datasourceId, db, schema, table)
        if (!refresh && cacheReady) {
            return readCachedIndexes(datasourceId, db, schema, table)
        }
        return cacheFallback.fetch(
            datasourceId,
            hasCache = { cacheReady },
            readCache = { readCachedIndexes(datasourceId, db, schema, table) },
        ) {
            val fresh = fetchIndexes(datasourceId, database, schema, table)
            metaCacheRepo.replaceIndexes(datasourceId, db, schema, table,
                fresh.flatMap { idx -> idx.columns.mapIndexed { i, col ->
                    MetaCacheRepository.CachedIndex(idx.name, idx.unique, i, col) } })
            fresh
        }
    }

    /** 本地索引缓存读成 IndexMeta(索引列展开行按索引名聚合,保持列序) */
    private fun readCachedIndexes(datasourceId: Long, db: String, schema: String, table: String): List<IndexMeta> =
        metaCacheRepo.listIndexes(datasourceId, db, schema, table)
            .groupBy { it.indexName }
            .map { (name, rows) -> IndexMeta(name, rows.first().unique, rows.map { it.columnName }) }

    /** 实时单表索引(不经缓存) */
    @Throws(SQLException::class)
    private fun fetchIndexes(datasourceId: Long, database: String?, schema: String, table: String): List<IndexMeta> {
        val ds = dataSourceService.get(datasourceId)
        val dialect = dialectOf(ds)
        dataSourceService.getConnection(datasourceId, database).use { conn ->
            return dialect.listIndexes(conn, schema, table)
        }
    }

    /** 单表建表 DDL(含索引):本地缓存优先,refresh=true 回源覆盖;回源失败且有缓存则降级 */
    @Throws(SQLException::class)
    fun tableDdl(datasourceId: Long, database: String?, schema: String, table: String, refresh: Boolean = false): String {
        val db = normalizeDb(database)
        val cached = metaCacheRepo.getDdl(datasourceId, db, schema, table)
        if (!refresh && cached != null) return cached
        return cacheFallback.fetch(
            datasourceId,
            hasCache = { cached != null },
            readCache = { cached.orEmpty() },
        ) {
            val ds = dataSourceService.get(datasourceId)
            val dialect = dialectOf(ds)
            val ddl = dataSourceService.getConnection(datasourceId, database).use { conn ->
                dialect.tableDdl(conn, schema, table)
            }
            metaCacheRepo.replaceDdl(datasourceId, db, schema, table, ddl)
            ddl
        }
    }

    /** 表列表页:每张表最近一次 DONE 扫描的信息(任务 id + 完成时间),本地查询不连业务库 */
    fun latestScanJobsByTable(datasourceId: Long, database: String?, schema: String): Map<String, ScanRepository.LatestScan> =
        scanRepository.latestDoneJobsByTable(datasourceId, database, schema)

    /** 表列表页:运行中任务里每张未完成表的分段进度,本地查询不连业务库 */
    fun runningScansByTable(datasourceId: Long, database: String?, schema: String): Map<String, ScanRepository.RunningScan> =
        scanRepository.runningScansByTable(datasourceId, database, schema)

    /**
     * 库列表页概览:schema 列表 + 表数量 + 占用空间 + 各 schema 最近一次扫描。
     * schema 列表/表数量/占用空间走本地缓存(schema_stat):首次访问从业务库元数据拉取并落库,
     * 之后只读缓存,由扫描创建时按 schema 刷新;最近扫描信息本就来自本地 H2,不参与缓存。
     */
    @Throws(SQLException::class)
    fun listSchemaStats(datasourceId: Long, database: String?, refresh: Boolean = false): List<SchemaStat> {
        val ds = dataSourceService.get(datasourceId)
        val dialect = dialectOf(ds)
        var cached = schemaStatRepo.findAll(datasourceId, database)
        if (cached.isEmpty() || refresh) {
            // 首次访问或强制刷新回源;断网时若有旧概览缓存则降级返回(库名列表此前已从 meta_database 缓存拿到)
            cached = cacheFallback.fetch(
                datasourceId,
                hasCache = { schemaStatRepo.findAll(datasourceId, database).isNotEmpty() },
                readCache = { schemaStatRepo.findAll(datasourceId, database) },
            ) { fetchAndCache(datasourceId, database) }
        }
        // 库过滤规则在读取路径同样生效:规则变更(含「未配置白名单 → 默认排除系统库」)后旧缓存无需重建;
        // 多库方言的 schema 层级不过滤(白名单作用于数据库层级,见 listDatabases)
        if (!dialect.supportsMultiDatabase()) {
            val keep = applySchemaFilter(cached.map { it.schemaName }, ds.schemaFilter, dialect.systemSchemas()).toSet()
            cached = cached.filter { it.schemaName in keep }
        }
        val latest = scanRepository.latestJobsBySchema(datasourceId, database)
        val docs = schemaDocRepo.findByDatasource(datasourceId, database ?: "")
        val stats = ArrayList<SchemaStat>(cached.size)
        for (c in cached) {
            val job = latest[c.schemaName]
            var scanAt: LocalDateTime? = null
            if (job != null) {
                scanAt = job.finishedAt ?: job.startedAt ?: job.createdAt
            }
            // 表数量为 0 时体积不是未知而是 0(聚合 SQL 对无表 schema 不产生分组,缓存为 null)
            val sizeBytes = c.sizeBytes ?: (if (c.tableCount?.toLong() == 0L) 0L else null)
            stats.add(
                SchemaStat(
                    c.schemaName, c.tableCount, sizeBytes,
                    job?.status?.name, scanAt,
                    job?.id,
                    job?.doneTables,
                    job?.totalTables,
                    docs[c.schemaName],
                )
            )
        }
        return stats
    }

    /** 库列表页编辑库描述(Word 报告「实例描述」列);空白表示清除 */
    fun updateSchemaDescription(datasourceId: Long, database: String?, schema: String, description: String?) {
        dataSourceService.get(datasourceId) // 数据源不存在时抛异常
        val text = description?.trim().orEmpty()
        if (text.length > 512) {
            throw IllegalArgumentException("描述长度不能超过 512 字")
        }
        if (text.isEmpty()) {
            schemaDocRepo.delete(datasourceId, database ?: "", schema)
        } else {
            schemaDocRepo.upsert(datasourceId, database ?: "", schema, text)
        }
    }

    /**
     * 库列表「批量设置描述」:读字典表(库名 -> 描述)按库名精准匹配(trim 后完全相等、忽略大小写)回写 schema_doc。
     * 字典表可来自另一个数据源(dictDatasourceId,空 = 目标数据源自身):读侧方言/连接按字典数据源,匹配候选与写入按目标数据源。
     * 单库方言候选为 schema 清单,命中即写;多库方言候选为 database 清单,命中库对其下每个 schema 写同一描述。
     * 已命中库的旧描述直接覆盖;空行跳过不清空;长度等约束沿用 [updateSchemaDescription](超长抛 400)
     */
    @Throws(SQLException::class)
    fun applySchemaDescriptionsFromDict(datasourceId: Long, req: SchemaDictDescRequest): SchemaDictApplyResult {
        val targetDialect = dialectOf(dataSourceService.get(datasourceId))
        val targetMultiDb = targetDialect.supportsMultiDatabase()
        val dictDsId = req.dictDatasourceId ?: datasourceId
        val dictDialect = dialectOf(dataSourceService.get(dictDsId))
        val dictMultiDb = dictDialect.supportsMultiDatabase()
        // 字典表全量读取(面向小数据量,不设行上限与 queryTimeout);标识符全部过方言 quote
        val sql = "SELECT ${dictDialect.quote(req.nameField!!)}, ${dictDialect.quote(req.descField!!)}" +
            " FROM ${dictDialect.quote(req.schema!!)}.${dictDialect.quote(req.table!!)}"
        val rows = ArrayList<Pair<String?, String?>>()
        dataSourceService.getConnection(dictDsId, if (dictMultiDb) req.db else null).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        rows.add(rs.getString(1) to rs.getString(2))
                    }
                }
            }
        }
        val (dict, skipped) = parseDictRows(rows)
        val candidates = if (targetMultiDb) listDatabases(datasourceId) else listSchemas(datasourceId, null)
        val match = matchDictDescriptions(dict, candidates)
        for (m in match.matched) {
            val desc = dict[m.dictKey]
            if (targetMultiDb) {
                for (schema in listSchemas(datasourceId, m.candidate)) {
                    updateSchemaDescription(datasourceId, m.candidate, schema, desc)
                }
            } else {
                updateSchemaDescription(datasourceId, null, m.candidate, desc)
            }
        }
        return SchemaDictApplyResult(rows.size, match.matched.size, skipped, match.unmatchedTotal, match.unmatched)
    }

    /** 无库概念方言的 database 归一为空串,与 schema_doc/table_doc/meta_* 缓存口径一致 */
    private fun normalizeDb(database: String?): String = database ?: ""

    /** 库描述 map(通用表选择器库/schema 栏描述展示用):schema_name -> description,空白描述不返回 */
    fun schemaDescriptions(datasourceId: Long, database: String?): Map<String, String> {
        dataSourceService.get(datasourceId) // 数据源不存在时抛异常
        return schemaDocRepo.findByDatasource(datasourceId, normalizeDb(database))
            .filterValues { it.isNotBlank() }
    }

    /**
     * 库描述读取(schema_doc,比对目标默认显示名回落链等展示口径用):db/schema 按方言归一——
     * 单库方言 db 归空串、schema 空时以 db(库名)兜底(写入口径:库列表页单库方言不传 db);
     * 多库方言 db 保留。数据源已删/无描述/blank 一律返回 null(调用方回落数据源名),不抛异常
     */
    fun schemaDescription(datasourceId: Long, database: String?, schema: String?): String? {
        val multiDb = try {
            dataSourceService.get(datasourceId).dbType
                ?.let { dialectFactory.get(it).supportsMultiDatabase() } == true
        } catch (e: Exception) {
            false // 数据源已删:按单库口径兜底查,查不到返回 null,静默降级
        }
        val schemaName = schema?.takeIf { it.isNotBlank() }
            ?: (if (!multiDb) database?.takeIf { it.isNotBlank() } else null)
            ?: return null
        val db = if (multiDb) normalizeDb(database) else ""
        return schemaDocRepo.find(datasourceId, db, schemaName)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * 缓存/快照读取键(按优先级递减):多库方言请求库是 JDBC URL 里配置的默认库时,追加空串槽位兜底——
     * 扫描与库列表页 db='' 兜底沉淀的缓存/快照都落在空串槽位,与按库名访问默认库是同一目录
     * (断网推导降级出真实库名后,比对选表器按库名取默认库的表/字段也能命中)。
     * 只用于读与降级路径;写路径仍按请求库名归一,空串槽位照旧由 db='' 入口写入。
     */
    private fun cacheDbKeys(ds: DataSourceConfig, dialect: DbDialect, database: String?): List<String> {
        val db = normalizeDb(database)
        if (!dialect.supportsMultiDatabase() || db.isEmpty()) return listOf(db)
        val urlDefault = DatasourceKeyMatcher.parseJdbcUrl(ds.jdbcUrl)?.database
        return if (!urlDefault.isNullOrBlank() && db == urlDefault) listOf(db, "") else listOf(db)
    }

    /**
     * schema 清单缓存键:多库方言 database 为空时回落到解析后的目标库(默认库),
     * 避免 schema 名写进库清单缓存槽位(meta_database 的 db_name='' 同时是数据源级库清单),
     * 否则库清单被 dbo 等 schema 名污染后,后续请求会把 schema 名当库名切 catalog 报错。
     * 连接池尚未建立时默认库未解析,返回空串(读路径缓存未命中,写路径须在连接建立后再取键)
     */
    private fun schemaCacheDb(dialect: DbDialect, datasourceId: Long, database: String?): String =
        if (dialect.supportsMultiDatabase() && database.isNullOrBlank()) {
            dataSourceService.resolveDatabase(datasourceId, null) ?: ""
        } else {
            normalizeDb(database)
        }

    // ---------- 本地沉淀推导降级(断网且清单缓存从未建立时,从已有本地元数据推导清单) ----------

    /**
     * 库清单本地推导降级:回源不可达且库清单缓存从未建立(未成功浏览/同步过库清单)时,
     * 从本地沉淀的元数据推导——多库方言取 meta_table/schema_stat 里出现过的库名(扫描/浏览沉淀),
     * 单库方言的「库」就是 schema,取库概览缓存(schema_stat)的 schema 清单。
     * 推导结果不回写 meta_database:它只是「本地见过哪些库」的并集、未必是全量,
     * 写回会被后续读取当成权威缓存;数据源恢复可达后 refresh 一次即重建真缓存。
     * 本地无任何沉淀时返回 null(不降级,由调用方抛出原始连接错误)。
     */
    private fun databasesFromLocalStats(datasourceId: Long, dialect: DbDialect): List<String>? {
        val names = if (dialect.supportsMultiDatabase()) {
            (metaCacheRepo.listDistinctTableDbNames(datasourceId) + schemaStatRepo.listDistinctDbNames(datasourceId)).distinct()
        } else {
            schemaStatRepo.findAll(datasourceId, null).map { it.schemaName }
        }
        if (names.isEmpty()) return null
        log.info("数据源 {} 库清单缓存未建立且回源不可达,已从本地元数据推导 {} 个库", datasourceId, names.size)
        return names
    }

    /**
     * schema 清单本地推导降级:清单缓存未建立且回源不可达时,用库列表页沉淀的库概览缓存
     * (schema_stat,行存在即就绪、本就存全量 schema)顶上;按读取键顺序尝试(请求库是 URL 默认库时
     * 额外看空串槽位,见 [cacheDbKeys])。不回写 meta_database:多库方言空 db 时默认库未解析,
     * 写回会把 schema 名灌进 db_name='' 库清单槽位(即 V61 迁移清理的污染形态)。
     * 本地无概览缓存时返回 null(不降级,由调用方抛出原始连接错误)。
     */
    private fun schemasFromLocalStats(datasourceId: Long, ds: DataSourceConfig, dialect: DbDialect, database: String?): List<String>? {
        for (db in cacheDbKeys(ds, dialect, database)) {
            val names = schemaStatRepo.findAll(datasourceId, db).map { it.schemaName }
            if (names.isNotEmpty()) {
                log.info("数据源 {} 库[{}] schema 清单缓存未建立且回源不可达,已从库概览缓存推导 {} 个 schema",
                    datasourceId, db, names.size)
                return names
            }
        }
        return null
    }

    // ---------- 扫描快照降级(断网且本地无缓存时,从最近一次 DONE 扫描还原结构并回填缓存) ----------

    /**
     * 表缓存缺表自愈:缓存就绪(整粒度拉取过)但行局部缺失(如 meta_table 里某行被删)时,
     * 取该 数据源+库+schema 最近一次 DONE 扫描的快照,把快照里有而缓存里没有的表按
     * [tablesFromScanSnapshot] 同口径 merge 回 meta_table(只补缺失、不覆盖已有行、不动就绪标记),
     * 并并入本次返回结果(按表名排序,保持缓存路径原有的有序口径)。
     *
     * 快照数据可能滞后(源库删表后仍会补回);`refresh=true` 回源成功后的整粒度覆盖会清掉滞后行,
     * 与断网快照降级的「仅兜底展示、回源即覆盖」语义一致。不设降级标志:返回的是缓存+快照的并集,
     * 不是「拿旧缓存顶替回源」。
     */
    private fun fillMissingTablesFromScanSnapshot(
        datasourceId: Long, dbKeys: List<String>, schema: String, db: String, cached: List<TableStat>
    ): List<TableStat> {
        val job = dbKeys.firstNotNullOfOrNull { scanRepository.latestDoneJob(datasourceId, it, schema) } ?: return cached
        val snapshotTables = scanRepository.listScanTables(job.id)
        if (snapshotTables.isEmpty()) return cached
        val existing = cached.mapNotNullTo(HashSet()) { it.name }
        val missing = snapshotTables.filter { it.tableName !in existing }
        if (missing.isEmpty()) return cached
        val restored = missing.map { t ->
            MetaCacheRepository.CachedTable(
                t.tableName, t.comment, t.storageInfo,
                if (t.sampled) t.estRows else (t.totalRows ?: t.estRows), t.sizeBytes
            )
        }
        metaCacheRepo.mergeTables(datasourceId, db, schema, restored)
        log.info("数据源 {} 库[{}/{}] 表缓存缺失 {} 张表,已从扫描任务 {} 快照补回",
            datasourceId, db, schema, restored.size, job.id)
        return (cached + restored.map { it.toTableStat() }).sortedBy { it.name ?: "" }
    }

    /**
     * 表清单快照还原:按读取键顺序取第一个有 DONE 任务的任务,其 scan_table → 整粒度覆盖 meta_table 后返回。
     * 任务内全部表都纳入(快照时存在的表);行数优先用非采样表的精确值,采样表的 total_rows 只是采样行数,
     * 不能当估算值(与 latestDoneJobsByTable 的口径一致)。无 DONE 任务或任务无表返回 null(不降级)。
     */
    private fun tablesFromScanSnapshot(datasourceId: Long, dbKeys: List<String>, schema: String): List<TableStat>? {
        val job = dbKeys.firstNotNullOfOrNull { scanRepository.latestDoneJob(datasourceId, it, schema) } ?: return null
        val tables = scanRepository.listScanTables(job.id)
        if (tables.isEmpty()) return null
        val cached = tables.map { t ->
            MetaCacheRepository.CachedTable(
                t.tableName, t.comment, t.storageInfo,
                if (t.sampled) t.estRows else (t.totalRows ?: t.estRows), t.sizeBytes)
        }
        // 回填到快照所属槽位(任务的 db_name 归一口径)
        metaCacheRepo.replaceTables(datasourceId, normalizeDb(job.dbName), schema, cached)
        log.info("数据源 {} 库[{}/{}] 断网且无结构缓存,已从扫描任务 {} 快照还原 {} 张表",
            datasourceId, job.dbName ?: "", schema, job.id, cached.size)
        return cached.map { it.toTableStat() }
    }

    /**
     * 单表字段快照还原:最近 DONE 任务里该表(须 DONE)的 scan_column → 整粒度覆盖 meta_column 后返回。
     * 快照不含原始 typeName/jdbcType/索引:typeName 以展示类型兜底、jdbcType 记 OTHER(仅断网展示用,
     * 回源恢复后首次刷新即被真实结构覆盖);表不在快照中或未扫描成功返回 null(由调用方抛出原始连接错误)。
     */
    private fun columnsFromScanSnapshot(datasourceId: Long, dbKeys: List<String>, schema: String, table: String): List<ColumnMeta>? {
        val job = dbKeys.firstNotNullOfOrNull { scanRepository.latestDoneJob(datasourceId, it, schema) } ?: return null
        val scanTable = scanRepository.findScanTableByName(job.id, table) ?: return null
        // 只看扫描成功的表:失败/未完成的表没有字段快照,空字段无从区分「无字段」与「没扫到」
        if (scanTable.status != ScanStatus.DONE) return null
        var pkSeq = 0
        val cached = scanRepository.listScanColumns(scanTable.id).mapIndexed { i, c ->
            val pk = c.keyLabel == "PK"
            MetaCacheRepository.CachedColumn(
                i, c.columnName ?: "", c.columnType ?: "", c.columnType ?: "", Types.OTHER,
                c.nullable ?: true, c.defaultValue, c.columnComment,
                pk, if (pk) ++pkSeq else 0, c.keyLabel == "UNI")
        }
        metaCacheRepo.replaceColumns(datasourceId, normalizeDb(job.dbName), schema, table, cached)
        log.info("数据源 {} 库[{}/{}] 表 {} 断网且无字段缓存,已从扫描任务 {} 快照还原 {} 个字段",
            datasourceId, job.dbName ?: "", schema, table, job.id, cached.size)
        return cached.map { it.toColumnMeta() }
    }

    /** schema 字段总数快照还原:最近 DONE 任务内 DONE 表的字段数求和 → 覆盖 meta_column_count 后返回 */
    private fun columnCountFromScanSnapshot(datasourceId: Long, database: String?, schema: String): Long? {
        val job = scanRepository.latestDoneJob(datasourceId, database, schema) ?: return null
        val count = scanRepository.countDoneColumnsByJob(job.id)
        metaCacheRepo.replaceColumnCount(datasourceId, normalizeDb(database), schema, count)
        return count
    }

    // ---------- 结构缓存模型转换 ----------

    private fun TableStat.toCached() = MetaCacheRepository.CachedTable(name ?: "", comment, storageInfo, estRows, sizeBytes)

    private fun MetaCacheRepository.CachedTable.toTableStat() = TableStat(tableName, estRows, sizeBytes, comment, storageInfo)

    private fun ColumnMeta.toCached(ordinal: Int) = MetaCacheRepository.CachedColumn(
        ordinal, name, typeName, displayType, jdbcType, nullable, defaultValue, comment, primaryKey, pkSeq, uniqueIndexFirst
    )

    private fun MetaCacheRepository.CachedColumn.toColumnMeta() = ColumnMeta(
        columnName, typeName, displayType, jdbcType, nullable, defaultValue, comment, primaryKey, pkSeq, uniqueIndexFirst
    )

    /** SchemaColumn 列表 → 字段清单缓存行:按表分组保持返回顺序生成表内 ordinal */
    private fun List<SchemaColumn>.toCachedSchemaColumns(): List<MetaCacheRepository.CachedSchemaColumn> {
        val ordinals = HashMap<String, Int>()
        return map { c ->
            val ord = ordinals[c.table] ?: 0
            ordinals[c.table] = ord + 1
            MetaCacheRepository.CachedSchemaColumn(c.table, ord, c.name, c.type, c.comment)
        }
    }

    private fun MetaCacheRepository.CachedSchemaColumn.toSchemaColumn() =
        SchemaColumn(tableName, columnName, colType ?: "", comment ?: "")

    /** 首次访问:从业务库元数据拉取 schema 列表/表数量/占用空间并整体落缓存;顺带刷新 schema 清单缓存 */
    @Throws(SQLException::class)
    private fun fetchAndCache(datasourceId: Long, database: String?): List<SchemaStatRepository.CachedStat> {
        val ds = dataSourceService.get(datasourceId)
        val dialect = dialectOf(ds)
        val stats = ArrayList<SchemaStatRepository.CachedStat>()
        val schemasAll: List<String>
        dataSourceService.getConnection(datasourceId, database).use { conn ->
            val counts = dialect.countTablesBySchema(conn)
            val sizes = dialect.sumSizeBySchema(conn)
            schemasAll = dialect.listSchemas(conn)
            // 库过滤规则同样作用于概览缓存(未配置白名单即默认排除系统库);多库方言的 schema 层级不过滤
            val schemas = if (dialect.supportsMultiDatabase()) schemasAll
            else applySchemaFilter(schemasAll, ds.schemaFilter, dialect.systemSchemas())
            for (schema in schemas) {
                stats.add(SchemaStatRepository.CachedStat(schema, counts[schema], sizes[schema]))
            }
        }
        // schema 清单缓存存全量(白名单在读取路径过滤),与概览缓存同次回源保持一致;
        // 多库方言仅在已解析出真实库名时落盘,严禁写进库清单槽位(db_name='')
        val targetDb = schemaCacheDb(dialect, datasourceId, database)
        if (!dialect.supportsMultiDatabase() || targetDb.isNotEmpty()) {
            metaCacheRepo.replaceSchemas(datasourceId, targetDb, schemasAll)
        }
        schemaStatRepo.replaceAll(datasourceId, database, stats)
        return stats
    }
}
