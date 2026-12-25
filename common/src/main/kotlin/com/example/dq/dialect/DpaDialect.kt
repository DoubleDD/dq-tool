package com.example.dq.dialect

import com.example.dq.model.ColumnMeta
import com.example.dq.model.DbType
import com.example.dq.model.IndexMeta
import com.example.dq.model.SchemaColumn
import com.example.dq.model.TableStat
import com.example.dq.util.DpaJdbcLog
import com.example.dq.util.SqlLogConnection
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore

/**
 * 数据中台(dpa-jdbc)方言。
 *
 * 元数据不走 DatabaseMetaData(驱动的 getTables 丢注释,getColumns 每次先全量 getTables 且 NULLABLE 写死 0,
 * 无主键),查询引擎是 Hive 解析器也没有 tables/table_columns 元数据表,不能按原稿直查 SQL。
 * 改为走与 dpa-jdbc 同源的数据资源 REST(实测可用):
 * - 表清单+字段: GET /x-data-resource-service/resources/tables?pageSize=100&pageNum=N&returnColumn=true
 * - 单表明细:   GET /x-data-resource-service/resources/tables/{name}?returnColumn=true&returnTag=false
 * REST 需要的访问令牌/地址从 Connection.unwrap(com.yunli.jdbc.YunliConnection) 的
 * getAccessToken() / getHttpUri() 取(驱动是 runtimeOnly,所以用反射,不在 common 编译期依赖)。
 *
 * 私有化部署一个项目只有一个 namespace_id,不参与过滤;没有真实库/schema 分层,
 * 统一用一个虚拟 schema [SCHEMA_NAME] 承接 dq-tool 的库→表层级。
 *
 * 表清单(表名/中文名/描述)用 `returnColumn=false`;只有确实需要字段的路径
 * (字段清单/字段总数)才带 `returnColumn=true`,避免整库字段大报文拖慢表列表首屏。
 *
 * 执行层已知限制(见 docs/plans/数据中台接入调研与确认清单.md):
 * - 查询引擎是 Hive 解析器:标识符必须用反引号(双引号被当字符串字面量 → PARSER-0001);
 * - 只能 createStatement + executeQuery,不能 prepareStatement(会抛 NotImplementedException);
 * - 查询结果所有列都按 STRING 返回,数值/布尔一律 getString 后手工解析;
 * - 空表 SUM 返回 NULL 时 getLong 会抛错,统计 SQL 用 COALESCE(SUM(...),0);
 * - setQueryTimeout / cancel 是 NOOP,只有连接属性 timeout 生效(见 connectionTimeoutProperties)。
 */
open class DpaDialect : AbstractDialect() {

    companion object {
        /** 没有真实库/schema 概念,虚拟一个 schema 名供 dq-tool 的库→表层级使用 */
        const val SCHEMA_NAME = "default"

        const val DRIVER_CLASS = "com.yunli.dpa.jdbc.Driver"

        private const val RESOURCE_TABLES = "/x-data-resource-service/resources/tables"
        private const val BULK_PAGE_SIZE = 100
        /** 现场 2 万+ 表时不再走 REST 全量分页 + 逐表补备注,直接采用标准 JDBC shares 清单 */
        private const val LARGE_TABLE_FAST_PATH_THRESHOLD = 5000
        private val JSON = ObjectMapper()
        private val HTTP: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

        /** 标准 JDBC 影子读并发池(守护线程):不与 REST 主路径争抢请求线程 */
        private val DUAL_POOL: ExecutorService = Executors.newCachedThreadPool { r ->
            Thread(r, "dpa-meta-dual").apply { isDaemon = true }
        }

        /** 影子标准读最多占 2 条连接,避免慢时把业务连接池(max=workers+2)占满 */
        private val DUAL_SLOTS = Semaphore(2)

        /** REST 表清单分页拉取线程池(第 1 页拿到 totalPages 后并行读剩余页) */
        private val BULK_PAGE_POOL: ExecutorService = Executors.newFixedThreadPool(8) { r ->
            Thread(r, "dpa-meta-pages").apply { isDaemon = true }
        }
    }

    override fun type(): DbType = DbType.DPA

    override fun driverClassName(): String = DRIVER_CLASS

    /** 查询引擎是 Hive 解析器:标识符必须用反引号(双引号会被当字符串字面量,报 [PARSER-0001]) */
    override fun quote(identifier: String): String = "`" + identifier.replace("`", "``") + "`"

    /** 数据中台的 SQL 里表不带 schema 前缀(所有表在同一命名空间下),忽略传入的虚拟 schema */
    override fun qualifiedTable(schema: String, table: String): String = quote(table)

    override fun listSchemas(conn: Connection): List<String> = listOf(SCHEMA_NAME)

    override fun currentSchema(conn: Connection): String? = SCHEMA_NAME

    /** 没有真实 schema 可切;虚拟 schema 固定,不写驱动连接的 schema 字段 */
    override fun useSchema(conn: Connection, schema: String) {
    }

    /** 只有连接属性 timeout 生效(同时作请求体 timeout 和 WS 帧间等待超时);建连超时驱动写死 8000ms 无法配 */
    override fun connectionTimeoutProperties(connectTimeoutMs: Int, readTimeoutMs: Int): Map<String, String> =
        if (readTimeoutMs > 0) mapOf("timeout" to readTimeoutMs.toString()) else emptyMap()

    /** 连接测试展示的产品名/版本:驱动 databaseProductVersion 会执行 SELECT version(),不保证可用 */
    override fun databaseProductName(conn: Connection): String = "数据中台 dpa-jdbc"

    override fun databaseProductVersion(conn: Connection): String? = null

    // ==================== 元数据:数据资源 REST + 标准 JDBC 并行对照 ====================

    @Throws(SQLException::class)
    override fun listTables(conn: Connection, schema: String): List<TableStat> {
        // 先读标准 JDBC shares 表名(与 DBeaver 同源):大 schema 只用这一条轻量路径,
        // 2万+表时不去拉 REST 全量分页(200+ 页)和逐表备注(detail 请求 N 次),避免接口拖死。
        var standard: List<TableStat>? = null
        var standardError: Exception? = null
        val standardStarted = System.nanoTime()
        try {
            standard = standardListTables(conn)
            DpaJdbcLog.logger.info(
                "DPA 表清单 standard-jdbc 成功: count={} 耗时={}ms",
                standard.size, elapsedMs(standardStarted))
        } catch (e: Exception) {
            standardError = e
            DpaJdbcLog.logger.warn(
                "DPA 表清单 standard-jdbc 失败: 耗时={}ms: {}",
                elapsedMs(standardStarted), e.message ?: e.javaClass.simpleName, e)
        }
        if (standard != null && standard.size >= LARGE_TABLE_FAST_PATH_THRESHOLD) {
            DpaJdbcLog.logger.info(
                "DPA 表清单大 schema 快速路径: standard-jdbc={} 阈值={} 跳过 REST 全量分页与 shares-only 备注补齐",
                standard.size, LARGE_TABLE_FAST_PATH_THRESHOLD)
            return standard
        }

        var rest: List<TableStat>? = null
        var restError: Exception? = null
        try {
            rest = restRead("listTables") {
                fetchAllTables(conn, includeColumns = false).map { t ->
                    TableStat(t.name, null, null, commentOf(t.friendlyName, t.description), "")
                }
            }
        } catch (e: Exception) {
            restError = e
        }

        // 数据资源列表(/resources/tables)在现场可能少于中台共享表;标准 JDBC getTables 走 shares 接口,
        // 与 DBeaver 同源。两路取并集:其余 REST 表保留注释,shares 独有的表也要出现在表列表里。
        if (rest == null && standard == null) {
            throw restError ?: standardError ?: SQLException("数据中台表清单读取失败")
        }

        val byName = LinkedHashMap<String, TableStat>()
        rest?.forEach { t -> t.name?.let { byName.putIfAbsent(it, t) } }
        var standardOnly = 0
        val standardOnlyNames = ArrayList<String>()
        standard?.forEach { t ->
            val name = t.name ?: return@forEach
            if (byName.putIfAbsent(name, t) == null) {
                standardOnly++
                standardOnlyNames.add(name)
            }
        }
        // 标准 JDBC getTables 只吐 name/id(驱动内部丢弃了 shares 的其余字段),shares 独有表的备注为空;
        // 逐表走 REST 明细接口(/resources/tables/{name},与 getColumns 同源)补 friendlyName/description。
        var enriched = 0
        if (standardOnlyNames.isNotEmpty()) {
            val enrichStarted = System.nanoTime()
            for (name in standardOnlyNames) {
                try {
                    val detail = fetchTableDetail(conn, name) ?: continue
                    val comment = commentOf(detail.friendlyName, detail.description)
                    if (comment.isNotBlank()) {
                        val old = byName[name] ?: continue
                        byName[name] = old.copy(comment = comment)
                        enriched++
                    }
                } catch (e: Exception) {
                    DpaJdbcLog.logger.warn(
                        "DPA 表清单 shares-only 备注补齐失败: table={} 原因={}", name, e.message ?: e.javaClass.simpleName)
                }
            }
            DpaJdbcLog.logger.info(
                "DPA 表清单 shares-only 备注补齐: 待补={} 成功={} 耗时={}ms",
                standardOnlyNames.size, enriched, elapsedMs(enrichStarted))
        }
        val merged = byName.values.sortedBy { it.name }
        DpaJdbcLog.logger.info(
            "DPA 表清单合并: rest-api={} standard-jdbc={} standard-only={} 合计={}",
            rest?.size ?: -1, standard?.size ?: -1, standardOnly, merged.size)
        return merged
    }

    @Throws(SQLException::class)
    override fun countTablesBySchema(conn: Connection): Map<String, Int> {
        // 与 DBeaver 同源的标准 JDBC shares 清单就是全量表数量:一句 getTables 返回,不跑 listTables
        // 全量分页/备注补齐(2万+表时 schema-stats 会把表列表再次拖死);失败才回落轻量 REST totalElements。
        try {
            return mapOf(SCHEMA_NAME to standardListTables(conn).size)
        } catch (e: Exception) {
            DpaJdbcLog.logger.warn("DPA 表数量 standard-jdbc 失败,回落 REST: {}", e.message ?: e.javaClass.simpleName)
        }
        return restRead("countTablesBySchema") {
            val root = metadataRoot(conn, "$RESOURCE_TABLES?pageSize=1&pageNum=1")
            val total = root.path("totalElements").takeIf { it.isNumber }?.asInt()
            mapOf(SCHEMA_NAME to (total ?: root.path("data").size()))
        }
    }

    @Throws(SQLException::class)
    override fun countColumns(conn: Connection, schema: String): Long {
        shadowStandardRead("countColumns", conn) { standardCountColumns(it, schema) }
        return restRead("countColumns") {
            fetchAllTables(conn).sumOf { it.columns.size.toLong() }
        }
    }

    @Throws(SQLException::class)
    override fun listColumns(conn: Connection, schema: String, table: String): List<ColumnMeta> {
        shadowStandardRead("listColumns", conn) { standardListColumns(it, schema, table) }
        return restRead("listColumns") { restListColumns(conn, schema, table) }
    }

    /** 现有 REST 单表字段逻辑;listIndexes/tableDdl 内部复用,避免再次触发影子标准读 */
    private fun restListColumns(conn: Connection, schema: String, table: String): List<ColumnMeta> {
        val detail = fetchTableDetail(conn, table) ?: return emptyList()
        return toColumnMetas(detail.columns)
    }

    @Throws(SQLException::class)
    override fun listSchemaColumns(conn: Connection, schema: String): List<SchemaColumn> {
        shadowStandardRead("listSchemaColumns", conn) { standardListSchemaColumns(it, schema) }
        return restRead("listSchemaColumns") {
            val out = ArrayList<SchemaColumn>()
            for (t in fetchAllTables(conn)) {
                for (c in t.columns) {
                    out.add(SchemaColumn(t.name, c.name, displayTypeOf(c.type, c.length), commentOf(c.friendlyName, c.description)))
                }
            }
            out
        }
    }

    @Throws(SQLException::class)
    override fun listSchemaColumns(conn: Connection, schema: String, table: String): List<SchemaColumn> {
        shadowStandardRead("listSchemaColumns", conn) { standardListSchemaColumns(it, schema, table) }
        return restRead("listSchemaColumns") {
            val detail = fetchTableDetail(conn, table) ?: return@restRead emptyList()
            detail.columns.map {
                SchemaColumn(detail.name, it.name, displayTypeOf(it.type, it.length), commentOf(it.friendlyName, it.description))
            }
        }
    }

    /**
     * 中台只有主键标记,没有普通/唯一索引;主键本身是唯一约束,这里把它合成一个 PRIMARY 索引,
     * 让 ER 推导的唯一性短路与索引结构展示可复用(复合主键多列时不算单列唯一)。
     */
    @Throws(SQLException::class)
    override fun listIndexes(conn: Connection, schema: String, table: String): List<IndexMeta> {
        shadowStandardRead("listIndexes", conn) { standardListIndexes(it, schema, table) }
        return restRead("listIndexes") {
            val pkCols = restListColumns(conn, schema, table).filter { it.primaryKey }.sortedBy { it.pkSeq }
            if (pkCols.isEmpty()) emptyList()
            else listOf(IndexMeta("PRIMARY", true, pkCols.map { it.name }))
        }
    }

    /** 按元数据反向生成建表 DDL(中台没有原生 DDL);数据中台表不带 schema 前缀 */
    @Throws(SQLException::class)
    override fun tableDdl(conn: Connection, schema: String, table: String): String {
        shadowStandardRead("tableDdl", conn) { standardTableDdl(it, schema, table) }
        return restRead("tableDdl") {
            val cols = restListColumns(conn, schema, table)
            val pkCols = cols.filter { it.primaryKey }.sortedBy { it.pkSeq }
            val sb = StringBuilder("CREATE TABLE ").append(quote(table)).append(" (\n")
            val lines = ArrayList<String>()
            for (c in cols) {
                val line = StringBuilder("  ").append(quote(c.name)).append(' ')
                    .append(c.displayType.ifBlank { c.typeName })
                if (!c.nullable) line.append(" NOT NULL")
                if (!c.defaultValue.isNullOrBlank()) line.append(" DEFAULT ").append(c.defaultValue)
                lines.add(line.toString())
            }
            if (pkCols.isNotEmpty()) {
                lines.add("  PRIMARY KEY (" + pkCols.joinToString(", ") { quote(it.name) } + ")")
            }
            sb.append(lines.joinToString(",\n")).append("\n);\n")
            sb.toString()
        }
    }

    /** 空表 SUM 返回 NULL 时驱动的 getLong 会解析空串抛错 → 统计 SQL 统一 COALESCE 兜底为 0 */
    override fun sumOrZero(expr: String): String = "COALESCE(SUM($expr), 0)"

    // ==================== 双读对照:标准 JDBC DatabaseMetaData 影子路径 ====================

    /**
     * 现有 REST 路径照常返回;同时在独立线程、独立连接上以标准 JDBC DatabaseMetaData 读同一份元数据并记结果。
     * 标准 JDBC 抓到的表/字段用在服务端接口(即使字段注释/主键质量有缺陷)也可用于判定现场哪条链路正常。
     * 影子读失败只记 WARN 不影响主路径;无 MetaReadContext(单测直连方言)时跳过。
     */
    private fun <T> shadowStandardRead(op: String, conn: Connection, block: (Connection) -> T) {
        val ctx = SqlLogConnection.metaContextOf(conn) as? MetaReadContext ?: return
        val open = ctx.openConnection ?: return
        if (!DUAL_SLOTS.tryAcquire()) {
            DpaJdbcLog.logger.info("DPA 元数据双读 跳过: op={} line=standard-jdbc 原因=并发影子已达上限", op)
            return
        }
        val started = System.nanoTime()
        DpaJdbcLog.logger.info("DPA 元数据双读 开始: op={} line=standard-jdbc datasourceId={}", op, ctx.datasourceId)
        try {
            DUAL_POOL.submit {
                try {
                    open.invoke().use { stdConn -> block(stdConn) }.also { result ->
                        DpaJdbcLog.logger.info(
                            "DPA 元数据双读 完成: op={} line=standard-jdbc datasourceId={} result=成功 count={} 耗时={}ms",
                            op, ctx.datasourceId, resultSummary(result), elapsedMs(started))
                    }
                } catch (e: Throwable) {
                    DpaJdbcLog.logger.warn(
                        "DPA 元数据双读 完成: op={} line=standard-jdbc datasourceId={} result=失败 耗时={}ms: {}",
                        op, ctx.datasourceId, elapsedMs(started), e.message ?: e.javaClass.simpleName, e)
                } finally {
                    DUAL_SLOTS.release()
                }
            }
        } catch (e: RejectedExecutionException) {
            DUAL_SLOTS.release()
            DpaJdbcLog.logger.warn("DPA 元数据双读 跳过: op={} line=standard-jdbc 原因=线程池已关闭: {}", op, e.message, e)
        }
    }

    /** REST 主路径的开始/完成/失败日志(op+line+结果规模+耗时),与标准 JDBC 影子行配对排查 */
    private fun <T> restRead(op: String, block: () -> T): T {
        val started = System.nanoTime()
        DpaJdbcLog.logger.info("DPA 元数据双读 开始: op={} line=rest-api", op)
        try {
            val result = block()
            DpaJdbcLog.logger.info(
                "DPA 元数据双读 完成: op={} line=rest-api result=成功 count={} 耗时={}ms",
                op, resultSummary(result), elapsedMs(started))
            return result
        } catch (e: Exception) {
            DpaJdbcLog.logger.warn(
                "DPA 元数据双读 完成: op={} line=rest-api result=失败 耗时={}ms: {}",
                op, elapsedMs(started), e.message ?: e.javaClass.simpleName, e)
            throw e
        }
    }

    private fun elapsedMs(started: Long): Long = (System.nanoTime() - started) / 1_000_000

    private fun resultSummary(result: Any?): String = when (result) {
        is Collection<*> -> result.size.toString()
        is Map<*, *> -> result.values.sumOf { (it as? Number)?.toInt() ?: 0 }.toString()
        is Number -> result.toString()
        is String -> "${result.length}字符"
        else -> "-"
    }

    /** 标准 JDBC 表清单:同 DBeaver 的 DatabaseMetaData.getTables;不改写/拼接驱动返回的备注等 */
    private fun standardListTables(conn: Connection): List<TableStat> {
        val rows = ArrayList<TableStat>()
        conn.metaData.getTables(null, null, "%", null).use { rs ->
            while (rs.next()) {
                val name = rs.getString("TABLE_NAME")?.trim().orEmpty()
                if (name.isEmpty()) continue
                rows.add(TableStat(name, null, null,
                    rs.getString("REMARKS")?.trim().orEmpty(), ""))
            }
        }
        return rows.sortedBy { it.name }
    }

    /** AbstractDialect 通用标准 JDBC 实现(单表字段:getPrimaryKeys/getIndexInfo/getColumns) */
    private fun standardListColumns(conn: Connection, schema: String, table: String): List<ColumnMeta> =
        super.listColumns(conn, schema, table)

    /**
     * 标准 JDBC 整库字段:先 getTables 拿表名,再逐表 getColumns(明确 tableName)。
     * dpa-jdbc 的 getColumns 不支持 tableNamePattern=null(驱动直接 NPE),不能调无表名的整库重载。
     */
    private fun standardListSchemaColumns(conn: Connection, schema: String): List<SchemaColumn> {
        val out = ArrayList<SchemaColumn>()
        for (t in standardListTables(conn)) {
            val table = t.name ?: continue
            out.addAll(super.listSchemaColumns(conn, schema, table))
        }
        return out
    }

    /** AbstractDialect 通用标准 JDBC 实现(单表 lite 字段) */
    private fun standardListSchemaColumns(conn: Connection, schema: String, table: String): List<SchemaColumn> =
        super.listSchemaColumns(conn, schema, table)

    /** AbstractDialect 通用标准 JDBC 实现(索引:getIndexInfo) */
    private fun standardListIndexes(conn: Connection, schema: String, table: String): List<IndexMeta> =
        super.listIndexes(conn, schema, table)

    /** 标准 JDBC 整库字段总数:同整库字段,逐表 getColumns(不用 dpa-jdbc 会 NPE 的 getColumns(table=null)) */
    private fun standardCountColumns(conn: Connection, schema: String): Long {
        var count = 0L
        for (t in standardListTables(conn)) {
            val table = t.name ?: continue
            count += super.listSchemaColumns(conn, schema, table).size
        }
        return count
    }

    /** AbstractDialect 通用标准 JDBC 实现(按字段/索引元数据拼 DDL) */
    private fun standardTableDdl(conn: Connection, schema: String, table: String): String =
        AbstractDialect.buildTableDdl(::quote, schema, table,
            standardListColumns(conn, schema, table), standardListIndexes(conn, schema, table))

    // ==================== REST 客户端(测试可覆盖) ====================

    /** 读取数据中台 REST 的根 JSON({code,totalPages,totalElements,data})。测试子类覆盖,不发真实 HTTP */
    internal open fun metadataRoot(conn: Connection, path: String): JsonNode {
        val started = System.nanoTime()
        val dsId = (SqlLogConnection.metaContextOf(conn) as? MetaReadContext)?.datasourceId?.toString() ?: "-"
        var url = path
        try {
            val ctx = httpContext(conn)
            url = ctx.base + path
            // 与 JDBC 建连共用 dpa.jdbc 日志,超时/挂起时至少能看到「请求开始」这一条与目标地址
            DpaJdbcLog.logger.info("DPA JDBC REST 请求开始: datasourceId={} GET {}", dsId, url)
            val req = HttpRequest.newBuilder(URI.create(url))
                .header("x-token", ctx.token)
                .header("Content-Type", "application/json; charset=UTF-8")
                .timeout(Duration.ofSeconds(120))
                .GET().build()
            val resp = try {
                HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw SQLException("数据中台元数据接口被中断: $path", e)
            } catch (e: Exception) {
                throw SQLException("数据中台元数据接口请求失败: $path: ${e.message}", e)
            }
            if (resp.statusCode() != 200) throw SQLException("数据中台元数据接口返回 HTTP ${resp.statusCode()}: $path")
            val root = try {
                JSON.readTree(resp.body())
            } catch (e: Exception) {
                throw SQLException("数据中台元数据接口返回非 JSON: $path", e)
            }
            val code = root.path("code").asText()
            if (code != "200") throw SQLException("数据中台元数据接口失败[$code]: ${root.path("error").asText()}")
            DpaJdbcLog.logger.info(
                "DPA JDBC REST 请求成功: datasourceId={} GET {} HTTP {} code={} 耗时={}ms 响应={}字节",
                dsId, url, resp.statusCode(), code, (System.nanoTime() - started) / 1_000_000, resp.body().length)
            return root
        } catch (e: Exception) {
            DpaJdbcLog.logger.warn(
                "DPA JDBC REST 请求失败: datasourceId={} GET {} 耗时={}ms: {}",
                dsId, url, (System.nanoTime() - started) / 1_000_000,
                e.message ?: e.javaClass.simpleName, e)
            throw e
        }
    }

    private data class DpaHttpContext(val base: String, val token: String)

    private fun httpContext(conn: Connection): DpaHttpContext {
        val cls = try {
            Class.forName("com.yunli.jdbc.YunliConnection")
        } catch (e: Exception) {
            throw SQLException("无法加载 dpa-jdbc 连接类: ${e.message}", e)
        }
        val target = try {
            conn.unwrap(cls)
        } catch (e: SQLException) {
            throw SQLException("当前连接不是 dpa-jdbc 连接,无法读取数据中台元数据", e)
        }
        return try {
            val token = cls.getMethod("getAccessToken").invoke(target) as? String
                ?: throw SQLException("dpa-jdbc 未返回访问令牌")
            val uri = cls.getMethod("getHttpUri").invoke(target) as URI
            DpaHttpContext(uri.toString().trimEnd('/'), token)
        } catch (e: SQLException) {
            throw e
        } catch (e: Exception) {
            throw SQLException("读取数据中台访问令牌失败: ${e.message}", e)
        }
    }

    // ==================== REST JSON → 模型 ====================

    private data class DpaColumn(
        val name: String,
        val type: String,
        val length: Int?,
        val friendlyName: String?,
        val description: String?,
        val primaryKey: Boolean,
    )

    private data class DpaTable(
        val name: String,
        val friendlyName: String?,
        val description: String?,
        val columns: List<DpaColumn>,
    )

    /**
     * 拉取全部表。表列表只需表头(名称/中英文说明),用 returnColumn=false 避免把整库字段
     * 一并拉回;需要字段的调用(countColumns/listSchemaColumns)才传 includeColumns=true。
     */
    private fun fetchAllTables(conn: Connection, includeColumns: Boolean = true): List<DpaTable> {
        val all = LinkedHashMap<String, DpaTable>()
        fun merge(root: JsonNode) {
            val data = root.path("data")
            if (data.isArray) {
                for (n in data) {
                    val t = parseTable(n)
                    if (t.name.isNotEmpty()) all.putIfAbsent(t.name, t)
                }
            }
        }
        fun pagePath(page: Int) =
            "$RESOURCE_TABLES?pageSize=$BULK_PAGE_SIZE&pageNum=$page&returnColumn=$includeColumns"

        val first = metadataRoot(conn, pagePath(1))
        merge(first)
        val totalPages = first.path("totalPages").asInt(1).coerceAtLeast(1)
        if (totalPages > 1) {
            // 2 万张表 / pageSize=100 是 200 页,串行要 1 分钟以上:拿到 totalPages 后 8 路由并行拉
            val futures = (2..totalPages).map { page ->
                BULK_PAGE_POOL.submit(Callable { metadataRoot(conn, pagePath(page)) })
            }
            try {
                for (f in futures) merge(f.get())
            } catch (e: ExecutionException) {
                futures.forEach { it.cancel(true) }
                val cause = e.cause
                when (cause) {
                    is SQLException -> throw cause
                    is RuntimeException -> throw cause
                    else -> throw SQLException("数据中台元数据分页读取失败: ${cause?.message}", cause)
                }
            } catch (e: InterruptedException) {
                futures.forEach { it.cancel(true) }
                Thread.currentThread().interrupt()
                throw SQLException("数据中台元数据分页读取被中断", e)
            }
        }
        return all.values.sortedBy { it.name }
    }

    private fun fetchTableDetail(conn: Connection, table: String): DpaTable? {
        val path = "$RESOURCE_TABLES/${encodePath(table)}?returnColumn=true&returnTag=false"
        val data = metadataRoot(conn, path).path("data")
        if (!data.isObject) return null
        return parseTable(data).takeIf { it.name.isNotEmpty() }
    }

    private fun parseTable(node: JsonNode): DpaTable {
        val cols = ArrayList<DpaColumn>()
        for (c in node.path("columns")) {
            val cn = c.path("name").asText("").trim()
            if (cn.isEmpty()) continue
            cols.add(DpaColumn(
                name = cn,
                type = c.path("type").asText("").trim().lowercase(),
                length = intOrNull(c.path("length")),
                friendlyName = textOrNull(c, "friendlyName"),
                description = textOrNull(c, "description"),
                primaryKey = c.path("primaryKey").asBoolean(false),
            ))
        }
        return DpaTable(
            name = node.path("name").asText("").trim(),
            friendlyName = textOrNull(node, "friendlyName"),
            description = textOrNull(node, "description"),
            columns = cols,
        )
    }

    private fun toColumnMetas(cols: List<DpaColumn>): List<ColumnMeta> {
        var pkSeq = 0
        return cols.map { c ->
            val seq = if (c.primaryKey) ++pkSeq else 0
            ColumnMeta(
                name = c.name,
                typeName = c.type,
                displayType = displayTypeOf(c.type, c.length),
                jdbcType = jdbcTypeOf(c.type),
                // 表结构没有 nullable 字段;按用户确认口径统一按「可空(未知)」处理,不默认 NOT NULL
                nullable = true,
                defaultValue = null,
                comment = commentOf(c.friendlyName, c.description),
                primaryKey = c.primaryKey,
                pkSeq = seq,
                uniqueIndexFirst = false,
            )
        }
    }

    private fun textOrNull(node: JsonNode, field: String): String? {
        val n = node.path(field)
        if (n.isMissingNode || n.isNull) return null
        val s = n.asText().trim()
        return s.ifEmpty { null }
    }

    private fun intOrNull(n: JsonNode): Int? {
        if (n.isMissingNode || n.isNull) return null
        if (n.isNumber) return n.asInt()
        return n.asText().trim().toIntOrNull()
    }

    private fun encodePath(s: String): String =
        URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20")

    /** 中台 type 只有 4 种实际值(大小写混有 string/STRING);未知值不抛错,降级 OTHER */
    private fun jdbcTypeOf(type: String): Int = when (type) {
        "bigint" -> Types.BIGINT
        "double" -> Types.DOUBLE
        "timestamp" -> Types.TIMESTAMP
        "string" -> Types.VARCHAR
        else -> Types.OTHER
    }

    private fun displayTypeOf(type: String, length: Int?): String =
        if (type == "string" && length != null && length > 0) "string($length)" else type

    /** friendly_name 是中文名、description 是描述;合并展示,两者都空返回空串 */
    private fun commentOf(friendlyName: String?, description: String?): String {
        val f = friendlyName?.trim().orEmpty()
        val d = description?.trim().orEmpty()
        return when {
            f.isEmpty() -> d
            d.isEmpty() || d == f -> f
            else -> "$f — $d"
        }
    }
}
