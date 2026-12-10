package com.example.dq.dialect

import com.example.dq.model.ColumnMeta
import com.example.dq.model.DbType
import com.example.dq.model.IndexMeta
import com.example.dq.model.NullRule
import com.example.dq.model.Range
import com.example.dq.model.SchemaColumn
import com.example.dq.model.TableStat

import com.example.dq.util.ConnectionFailureClassifier

import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/** PostgreSQL 方言(人大金仓 KingbaseES / 瀚高 HighGo 继承同口径) */
open class PostgresDialect : AbstractDialect() {

    /** 目标库系统目录能力快照:declarativePartition=PG 10+(relispartition),indexKeyAtts=PG 11+(indnkeyatts) */
    internal data class CatalogCapabilities(
        val declarativePartition: Boolean,
        val indexKeyAtts: Boolean,
    )

    /** 系统目录索引列明细(供 listIndexes 与 listColumns 主键/唯一键首列兜底共用) */
    internal data class PgIndexColumn(
        val indexName: String,
        val unique: Boolean,
        val primary: Boolean,
        val columnName: String,
        val keySeq: Int,
    )

    companion object {
        /**
         * 按 JDBC URL 缓存目标库系统目录能力(对齐 OracleDialect/DmDialect 缓存粒度):
         * 生产连接经 HikariProxyConnection + SqlLogConnection 动态代理每次借出都是新包装实例,
         * 按 Connection 引用缓存会 100% 不命中;URL 为空(如打桩单测)时不入全局缓存。
         */
        internal val CAPABILITY_CACHE = ConcurrentHashMap<String, CatalogCapabilities>()

        /**
         * 解析 SHOW statement_timeout 的返回值("0" / "5000ms" / "30s" / "1min 30s" / "1h")为秒;
         * 无法解析返回 null(调用方按无限制处理);纯函数便于单测(金仓/瀚高继承同口径)
         */
        internal fun parsePgTimeoutSeconds(raw: String?): Int? {
            if (raw == null) return null
            val s = raw.trim()
            if (s == "0") return 0
            var total = 0.0
            var matched = false
            for (m in Regex("""(\d+(?:\.\d+)?)\s*(ms|s|min|h)""").findAll(s)) {
                matched = true
                val v = m.groupValues[1].toDoubleOrNull() ?: return null
                total += when (m.groupValues[2]) {
                    "ms" -> v / 1000.0
                    "s" -> v
                    "min" -> v * 60
                    "h" -> v * 3600
                    else -> 0.0
                }
            }
            // 亚秒上限按 1s 计(保守);完全解析不出按「未知」交回调用方
            return if (matched) maxOf(1, ceil(total).toInt()) else null
        }
    }

    override fun type(): DbType {
        return DbType.POSTGRESQL
    }

    override fun driverClassName(): String {
        return "org.postgresql.Driver"
    }

    /** listSchemas 已排除 pg_ 前缀与 information_schema,此处仅为库过滤标注兜底 */
    override fun systemSchemas(): Set<String> {
        return setOf("pg_catalog", "information_schema", "pg_toast")
    }

    override fun quote(identifier: String): String {
        return "\"" + identifier.replace("\"", "\"\"") + "\""
    }

    @Throws(SQLException::class)
    override fun listSchemas(conn: Connection): List<String> {
        val schemas = ArrayList<String>()
        conn.createStatement().use { st ->
            st.executeQuery(
                    "SELECT schema_name FROM information_schema.schemata " +
                            "WHERE schema_name NOT LIKE 'pg\\_%' AND schema_name <> 'information_schema' " +
                            "ORDER BY schema_name").use { rs ->
                while (rs.next()) {
                    schemas.add(rs.getString(1))
                }
            }
        }
        return schemas
    }

    /** PG 的当前 schema 由 search_path 决定(瀚高继承同口径) */
    @Throws(SQLException::class)
    override fun currentSchema(conn: Connection): String? {
        return queryFirstString(conn, "SELECT current_schema()")
    }

    /** PG 系驱动仅在 autocommit=false + fetchSize>0 时走服务端游标,否则整表缓冲进客户端内存 */
    override fun configureStreamingRead(conn: Connection, stmt: Statement) {
        conn.autoCommit = false
        stmt.fetchSize = 1000
    }

    /** PG 系服务端语句上限:statement_timeout(USERSET,本会话可放宽;金仓/瀚高继承同口径) */
    override fun probeServerStatementLimitSeconds(conn: Connection): Int? {
        return try {
            conn.createStatement().use { st ->
                try {
                    st.execute("SET statement_timeout = 0")
                } catch (e: SQLException) {
                    // 放宽失败不致命,下面的 SHOW 读到的是仍生效的值
                }
                st.executeQuery("SHOW statement_timeout").use { rs ->
                    if (!rs.next()) return null
                    parsePgTimeoutSeconds(rs.getString(1))?.takeIf { it > 0 }
                }
            }
        } catch (e: Exception) {
            // 探测失败按无限制走流式,流式真被杀还有分页降级兜底
            null
        }
    }

    @Throws(SQLException::class)
    override fun useSchema(conn: Connection, schema: String) {
        executeCommand(conn, "SET search_path TO " + quote(schema))
    }

    /** PG 系(含金仓/瀚高):connectTimeout/socketTimeout 均以秒为单位 */
    @Throws(SQLException::class)
    override fun connectionTimeoutProperties(connectTimeoutMs: Int, readTimeoutMs: Int): Map<String, String> =
        buildMap {
            if (connectTimeoutMs > 0) put("connectTimeout", ((connectTimeoutMs + 999) / 1000).toString())
            if (readTimeoutMs > 0) put("socketTimeout", ((readTimeoutMs + 999) / 1000).toString())
        }

    /**
     * 探测目标库系统目录能力(relispartition 与 indnkeyatts):
     * - 金仓 V8R6 产品主版本号为 8 但内核是 PG 12,不能靠 getDatabaseMajorVersion 判断,统一查 pg_attribute;
     * - 连接级异常(断网/超时/查询取消)原样上抛交给上层缓存降级,绝不把 false 污染进缓存;
     * - 非 PG 引擎(如 H2 单测无 pg_attribute 表)或极老内核返回不支持并按 URL 缓存。
     */
    @Throws(SQLException::class)
    internal fun capabilities(conn: Connection): CatalogCapabilities {
        val urlKey = runCatching { conn.metaData?.url }.getOrNull()?.takeIf { it.isNotBlank() }
        if (urlKey != null) {
            CAPABILITY_CACHE[urlKey]?.let { return it }
        }
        val sql = "SELECT " +
                "EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a " +
                "  JOIN pg_catalog.pg_class c ON c.oid = a.attrelid " +
                "  JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                "  WHERE n.nspname = 'pg_catalog' AND c.relname = 'pg_class' " +
                "  AND a.attname = 'relispartition' AND NOT a.attisdropped), " +
                "EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a " +
                "  JOIN pg_catalog.pg_class c ON c.oid = a.attrelid " +
                "  JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                "  WHERE n.nspname = 'pg_catalog' AND c.relname = 'pg_index' " +
                "  AND a.attname = 'indnkeyatts' AND NOT a.attisdropped)"
        val probed = try {
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    if (rs.next()) {
                        CatalogCapabilities(rs.getBoolean(1), rs.getBoolean(2))
                    } else {
                        CatalogCapabilities(false, false)
                    }
                }
            }
        } catch (e: SQLException) {
            if (ConnectionFailureClassifier.isConnectionFailure(e) || e.sqlState.orEmpty().startsWith("57")) {
                throw e
            }
            CatalogCapabilities(false, false)
        }
        if (urlKey != null) {
            CAPABILITY_CACHE[urlKey] = probed
        }
        return probed
    }

    @Throws(SQLException::class)
    private fun supportsDeclarativePartitions(conn: Connection): Boolean =
        capabilities(conn).declarativePartition

    @Throws(SQLException::class)
    override fun listTables(conn: Connection, schema: String): List<TableStat> =
        queryTables(conn, schema, null)

    @Throws(SQLException::class)
    override fun listTables(conn: Connection, schema: String, tableNames: Collection<String>): List<TableStat> =
        queryTables(conn, schema, tableNames)

    private fun queryTables(conn: Connection, schema: String, tableNames: Collection<String>?): List<TableStat> {
        if (!supportsDeclarativePartitions(conn)) {
            return queryLegacyTables(conn, schema, tableNames)
        }
        val tables = ArrayList<TableStat>()
        // 只暴露普通表与分区主表;仅分区主表(relkind='p')进入递归树汇总全部叶子子分区('r')的行数与体积,
        // 普通表不进递归树避免大 schema 无谓开销,未挂子分区的空主表行数/体积兜底为 0
        val sql = "WITH RECURSIVE visible_tables AS (" +
                "SELECT c.oid, c.relname, c.relkind, c.reltablespace, c.reltuples FROM pg_catalog.pg_class c " +
                "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                "WHERE n.nspname = ? AND c.relkind IN ('r', 'p') AND NOT c.relispartition" +
                tableNameInClause("c.relname", tableNames) +
                "), partition_tree(root_oid, relid, relkind) AS (" +
                "SELECT v.oid, v.oid, v.relkind FROM visible_tables v WHERE v.relkind = 'p' " +
                "UNION ALL " +
                "SELECT pt.root_oid, child.oid, child.relkind FROM partition_tree pt " +
                "JOIN pg_catalog.pg_inherits i ON i.inhparent = pt.relid " +
                "JOIN pg_catalog.pg_class child ON child.oid = i.inhrelid " +
                "WHERE child.relispartition" +
                "), partition_stats AS (" +
                "SELECT pt.root_oid, " +
                "CAST(COALESCE(SUM(" + liveTupExpr("s.n_live_tup", "lc.reltuples") + "), 0) AS BIGINT) AS n_live_tup, " +
                "CAST(COALESCE(SUM(pg_catalog.pg_total_relation_size(pt.relid)), 0) AS BIGINT) AS size_bytes " +
                "FROM partition_tree pt " +
                "LEFT JOIN pg_catalog.pg_stat_all_tables s ON s.relid = pt.relid " +
                "LEFT JOIN pg_catalog.pg_class lc ON lc.oid = pt.relid " +
                "WHERE pt.relkind = 'r' GROUP BY pt.root_oid" +
                ") " +
                "SELECT v.relname, " +
                "CASE WHEN v.relkind = 'p' THEN COALESCE(ps.n_live_tup, 0) ELSE " + liveTupExpr("s.n_live_tup", "v.reltuples") + " END, " +
                "CASE WHEN v.relkind = 'p' THEN COALESCE(ps.size_bytes, 0) ELSE pg_catalog.pg_total_relation_size(v.oid) END, " +
                "COALESCE(pg_catalog.obj_description(v.oid, 'pg_class'), ''), COALESCE(ts.spcname, '') " +
                "FROM visible_tables v " +
                "LEFT JOIN pg_catalog.pg_stat_user_tables s ON s.relid = v.oid " +
                "LEFT JOIN partition_stats ps ON ps.root_oid = v.oid " +
                "LEFT JOIN pg_catalog.pg_tablespace ts ON ts.oid = v.reltablespace ORDER BY v.relname"
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, schema)
            bindNames(ps, 2, tableNames)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val rows = rs.getLong(2)
                    val estRows: Long? = if (rs.wasNull()) null else rows
                    val size = rs.getLong(3)
                    tables.add(TableStat(rs.getString(1), estRows, if (rs.wasNull()) null else size,
                            rs.getString(4), rs.getString(5)))
                }
            }
        }
        return tables
    }

    /**
     * 估算行数表达式:优先 pg_stat 的 n_live_tup;它为 0/缺失(统计被重置、重启、track_counts 关闭、
     * 数据导入/恢复后未收集)时回落 pg_class.reltuples(VACUUM/ANALYZE/建索引维护,未分析过为 0 或 -1);
     * 两者都无有效值时保持 n_live_tup 原值(可能为 NULL)
     */
    private fun liveTupExpr(liveTup: String, relTuples: String): String =
        "CASE WHEN COALESCE($liveTup, 0) > 0 THEN $liveTup " +
                "WHEN $relTuples > 0 THEN CAST($relTuples AS BIGINT) ELSE $liveTup END"

    private fun queryLegacyTables(conn: Connection, schema: String, tableNames: Collection<String>?): List<TableStat> {
        val tables = ArrayList<TableStat>()
        // 无 relispartition 的旧内核不支持声明式分区,维持原有普通表口径
        val sql = "SELECT c.relname, " + liveTupExpr("s.n_live_tup", "c.reltuples") + ", pg_catalog.pg_total_relation_size(c.oid), " +
                "COALESCE(pg_catalog.obj_description(c.oid, 'pg_class'), ''), COALESCE(ts.spcname, '') " +
                "FROM pg_catalog.pg_class c " +
                "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                "LEFT JOIN pg_catalog.pg_stat_user_tables s ON s.relid = c.oid " +
                "LEFT JOIN pg_catalog.pg_tablespace ts ON ts.oid = c.reltablespace " +
                "WHERE n.nspname = ? AND c.relkind = 'r'" +
                tableNameInClause("c.relname", tableNames) +
                " ORDER BY c.relname"
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, schema)
            bindNames(ps, 2, tableNames)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val rows = rs.getLong(2)
                    val estRows: Long? = if (rs.wasNull()) null else rows
                    tables.add(TableStat(rs.getString(1), estRows, rs.getLong(3),
                            rs.getString(4), rs.getString(5)))
                }
            }
        }
        return tables
    }

    @Throws(SQLException::class)
    override fun countTablesBySchema(conn: Connection): Map<String, Int> {
        val visibleTableFilter = if (supportsDeclarativePartitions(conn))
            "c.relkind IN ('r', 'p') AND NOT c.relispartition" else "c.relkind = 'r'"
        return queryCountByGroup(conn,
                "SELECT n.nspname, COUNT(*) FROM pg_catalog.pg_class c " +
                        "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                        "WHERE " + visibleTableFilter + " AND n.nspname NOT LIKE 'pg\\_%' " +
                        "AND n.nspname <> 'information_schema' GROUP BY n.nspname")
    }

    @Throws(SQLException::class)
    override fun sumSizeBySchema(conn: Connection): Map<String, Long> {
        if (!supportsDeclarativePartitions(conn)) {
            return queryLongByGroup(conn,
                    "SELECT n.nspname, SUM(pg_catalog.pg_total_relation_size(c.oid)) FROM pg_catalog.pg_class c " +
                            "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                            "WHERE c.relkind = 'r' AND n.nspname NOT LIKE 'pg\\_%' " +
                            "AND n.nspname <> 'information_schema' GROUP BY n.nspname")
        }
        // 按顶层可见表归属 schema 聚合叶子物理表体积(跨 schema 挂载子分区时仍归入主表所在 schema,与 listTables 一致)
        return queryLongByGroup(conn,
                "WITH RECURSIVE roots(nspname, relid, relkind) AS (" +
                        "SELECT n.nspname, c.oid, c.relkind FROM pg_catalog.pg_class c " +
                        "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                        "WHERE c.relkind IN ('r', 'p') AND NOT c.relispartition " +
                        "AND n.nspname NOT LIKE 'pg\\_%' AND n.nspname <> 'information_schema' " +
                        "UNION ALL " +
                        "SELECT r.nspname, child.oid, child.relkind FROM roots r " +
                        "JOIN pg_catalog.pg_inherits i ON i.inhparent = r.relid " +
                        "JOIN pg_catalog.pg_class child ON child.oid = i.inhrelid " +
                        "WHERE r.relkind = 'p' AND child.relispartition" +
                        ") " +
                        "SELECT r.nspname, CAST(SUM(CASE WHEN r.relkind = 'r' " +
                        "THEN pg_catalog.pg_total_relation_size(r.relid) ELSE 0 END) AS BIGINT) " +
                        "FROM roots r GROUP BY r.nspname")
    }

    @Throws(SQLException::class)
    override fun countColumns(conn: Connection, schema: String): Long {
        if (!supportsDeclarativePartitions(conn)) {
            return super.countColumns(conn, schema)
        }
        conn.prepareStatement(
                "SELECT COUNT(*) FROM pg_catalog.pg_class c " +
                        "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                        "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid " +
                        "WHERE n.nspname = ? AND c.relkind IN ('r', 'p') AND NOT c.relispartition " +
                        "AND a.attnum > 0 AND NOT a.attisdropped").use { ps ->
            ps.setString(1, schema)
            ps.executeQuery().use { rs ->
                return if (rs.next()) rs.getLong(1) else 0L
            }
        }
    }

    @Throws(SQLException::class)
    override fun listColumns(conn: Connection, schema: String, table: String): List<ColumnMeta> {
        val base = super.listColumns(conn, schema, table)
        val caps = capabilities(conn)
        if (base.isEmpty() || !caps.declarativePartition) {
            return base
        }
        // 老版金仓/瀚高 JDBC 驱动的 getPrimaryKeys/getIndexInfo 可能漏掉分区主表上的分区索引(relkind='I'),
        // 用系统目录查询统一补齐 PK 序号与唯一索引首列标记,保证字段明细展示与并发分段选键(pickChunkKey)一致
        val indexCols = queryPgIndexCols(conn, schema, table, caps)
        if (indexCols.isEmpty()) {
            return base
        }
        val pkSeqByCol = HashMap<String, Int>()
        val uniqueFirstCols = HashSet<String>()
        for (ic in indexCols) {
            if (ic.primary) {
                pkSeqByCol[ic.columnName] = ic.keySeq
            }
            if (ic.unique && ic.keySeq == 1) {
                uniqueFirstCols.add(ic.columnName)
            }
        }
        return base.map { col ->
            val pkSeq = pkSeqByCol[col.name]
            val isPk = pkSeq != null || col.primaryKey
            val finalPkSeq = pkSeq ?: col.pkSeq
            val isUniFirst = col.name in uniqueFirstCols || col.uniqueIndexFirst
            if (isPk == col.primaryKey && finalPkSeq == col.pkSeq && isUniFirst == col.uniqueIndexFirst) {
                col
            } else {
                col.copy(primaryKey = isPk, pkSeq = finalPkSeq, uniqueIndexFirst = isUniFirst)
            }
        }
    }

    @Throws(SQLException::class)
    override fun listSchemaColumns(conn: Connection, schema: String): List<SchemaColumn> {
        if (!supportsDeclarativePartitions(conn)) {
            return super.listSchemaColumns(conn, schema)
        }
        return queryVisibleSchemaColumns(conn, schema, null)
    }

    @Throws(SQLException::class)
    override fun listSchemaColumns(conn: Connection, schema: String, table: String): List<SchemaColumn> {
        if (!supportsDeclarativePartitions(conn)) {
            return super.listSchemaColumns(conn, schema, table)
        }
        return queryVisibleSchemaColumns(conn, schema, table)
    }

    private fun queryVisibleSchemaColumns(conn: Connection, schema: String, table: String?): List<SchemaColumn> {
        val columns = ArrayList<SchemaColumn>()
        val sql = "SELECT c.relname, a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod), " +
                "COALESCE(pg_catalog.col_description(a.attrelid, a.attnum), '') " +
                "FROM pg_catalog.pg_class c " +
                "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid " +
                "WHERE n.nspname = ? AND c.relkind IN ('r', 'p') AND NOT c.relispartition " +
                "AND a.attnum > 0 AND NOT a.attisdropped" +
                (if (table == null) "" else " AND c.relname = ?") +
                " ORDER BY c.relname, a.attnum"
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, schema)
            if (table != null) ps.setString(2, table)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    columns.add(SchemaColumn(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))
                }
            }
        }
        return columns
    }

    @Throws(SQLException::class)
    override fun listIndexes(conn: Connection, schema: String, table: String): List<IndexMeta> {
        val caps = capabilities(conn)
        if (!caps.declarativePartition) {
            return super.listIndexes(conn, schema, table)
        }
        val rows = queryPgIndexCols(conn, schema, table, caps)
        val uniqueByIndex = HashMap<String, Boolean>()
        val colsByIndex = HashMap<String, TreeMap<Int, String>>()
        for (r in rows) {
            uniqueByIndex[r.indexName] = r.unique
            colsByIndex.getOrPut(r.indexName) { TreeMap() }[r.keySeq] = r.columnName
        }
        return colsByIndex.entries.sortedBy { it.key }
            .map { (name, cols) -> IndexMeta(name, uniqueByIndex[name] ?: false, cols.values.toList()) }
    }

    /**
     * 直接读取 pg_index 系统目录(兼容普通索引 relkind='i' 与分区主表上的分区索引 relkind='I'):
     * - pg_index.indkey 类型为 int2vector,必须显式 CAST 为 smallint[] 再喂给 unnest,否则报 unnest(int2vector) 不存在;
     * - 过滤 ix.indisvalid 排除并发建索引失败残留的失效索引;
     * - PG 11+ 按 ix.indnkeyatts 截断,排除 INCLUDE 覆盖索引的非键附属列(PG 10 无此列时回退 ix.indnatts)。
     */
    @Throws(SQLException::class)
    internal fun queryPgIndexCols(
        conn: Connection,
        schema: String,
        table: String,
        caps: CatalogCapabilities,
    ): List<PgIndexColumn> {
        val keyCountCol = if (caps.indexKeyAtts) "ix.indnkeyatts" else "ix.indnatts"
        val sql = "SELECT i.relname, ix.indisunique, ix.indisprimary, a.attname, CAST(k.ord AS INT) " +
                "FROM pg_catalog.pg_class t " +
                "JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace " +
                "JOIN pg_catalog.pg_index ix ON ix.indrelid = t.oid " +
                "JOIN pg_catalog.pg_class i ON i.oid = ix.indexrelid " +
                "JOIN LATERAL unnest(CAST(ix.indkey AS smallint[])) WITH ORDINALITY AS k(attnum, ord) ON true " +
                "JOIN pg_catalog.pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum " +
                "WHERE n.nspname = ? AND t.relname = ? " +
                "AND t.relkind IN ('r', 'p') AND NOT t.relispartition " +
                "AND ix.indisvalid AND k.attnum > 0 AND k.ord <= " + keyCountCol +
                " ORDER BY i.relname, k.ord"
        val out = ArrayList<PgIndexColumn>()
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, schema)
            ps.setString(2, table)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out.add(PgIndexColumn(
                        rs.getString(1),
                        rs.getBoolean(2),
                        rs.getBoolean(3),
                        rs.getString(4),
                        rs.getInt(5),
                    ))
                }
            }
        }
        return out
    }

    /** 分区主表不支持 TABLESAMPLE,改为在带分段谓词的子查询内 LIMIT 后统计 */
    @Throws(SQLException::class)
    override fun buildColumnStatsSql(conn: Connection, schema: String, table: String, cols: List<ColumnMeta>,
                                     range: Range?, chunkKey: ColumnMeta?, rules: List<NullRule>?,
                                     sampled: Boolean, sampleRows: Long, estRows: Long?): String {
        if (!sampled || !supportsDeclarativePartitions(conn) || !isPartitionedTable(conn, schema, table)) {
            return super.buildColumnStatsSql(schema, table, cols, range, chunkKey, rules,
                    sampled, sampleRows, estRows)
        }
        val inner = StringBuilder("SELECT * FROM ").append(qualifiedTable(schema, table))
        chunkRangePredicate(range, chunkKey)?.let { inner.append(" WHERE ").append(it) }
        inner.append(limitClause(sampleRows))
        return buildColumnStatsSqlFrom("($inner) AS dq_sample", "", cols, null, null, rules)
    }

    private fun isPartitionedTable(conn: Connection, schema: String, table: String): Boolean {
        conn.prepareStatement(
                "SELECT 1 FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                        "WHERE n.nspname = ? AND c.relname = ? AND c.relkind = 'p'").use { ps ->
            ps.setString(1, schema)
            ps.setString(2, table)
            ps.executeQuery().use { rs -> return rs.next() }
        }
    }

    /** PG 用 TABLESAMPLE 块级采样,速度快且近似随机 */
    override fun sampledFrom(qualifiedTable: String, sampleRows: Long, estRows: Long?): String {
        var percent = 10.0
        if (estRows != null && estRows > 0) {
            percent = minOf(100.0, maxOf(0.01, 100.0 * sampleRows / estRows))
        }
        return "(SELECT * FROM $qualifiedTable TABLESAMPLE SYSTEM ($percent)) AS dq_sample"
    }

    override fun sampledLimit(sampleRows: Long): String {
        return ""
    }
}
