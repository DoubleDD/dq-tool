package com.example.dq.dialect

import com.example.dq.model.ColumnMeta
import com.example.dq.model.IndexMeta
import com.example.dq.model.NullRule
import com.example.dq.model.Range
import com.example.dq.model.SchemaColumn

import java.math.BigDecimal
import java.math.MathContext
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.TreeMap
import java.util.regex.Pattern
/** 各方言的通用实现:元数据读取、分段规划、统计 SQL 模板 */
abstract class AbstractDialect : DbDialect {

    /**
     * 生成 ` AND <col> IN (?,?,...)` 片段(表名过滤用);names 为空返回空串。
     * 绑定参数按 names 顺序追加在既有参数之后,配合 [bindNames] 使用。
     */
    protected fun tableNameInClause(column: String, names: Collection<String>?): String =
        if (names.isNullOrEmpty()) "" else " AND " + column + " IN (" + names.joinToString(", ") { "?" } + ")"

    /** 从 1-based 的 startIndex 起依次绑定 names,返回下一个可用下标 */
    protected fun bindNames(ps: PreparedStatement, startIndex: Int, names: Collection<String>?): Int {
        var i = startIndex
        names?.forEach { ps.setString(i++, it) }
        return i
    }

    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(AbstractDialect::class.java)

        private val NUMERIC_LITERAL: Pattern = Pattern.compile("-?\\d+(\\.\\d+)?")

        /** 每条统计 SQL 最多包含的列数(防 SQL 过长) */
        internal const val MAX_COLS_PER_SQL = 80

        /**
         * 按字段/索引元数据拼接建表 DDL(各方言降级共用,纯函数便于单测):
         * 仅含字段、主键与索引定义,不含注释与表选项;与主键列完全一致的索引跳过(已由 PRIMARY KEY 体现)
         */
        internal fun buildTableDdl(quote: (String) -> String, schema: String, table: String,
                                   cols: List<ColumnMeta>, indexes: List<IndexMeta>): String {
            val sb = StringBuilder()
            sb.append("CREATE TABLE ").append(quote(schema)).append('.').append(quote(table)).append(" (\n")
            val lines = ArrayList<String>()
            for (c in cols) {
                val line = StringBuilder("  ").append(quote(c.name)).append(' ')
                        .append(c.displayType.ifBlank { c.typeName })
                if (!c.nullable) line.append(" NOT NULL")
                if (!c.defaultValue.isNullOrBlank()) line.append(" DEFAULT ").append(c.defaultValue)
                lines.add(line.toString())
            }
            val pkCols = cols.filter { it.primaryKey }.sortedBy { it.pkSeq }
            if (pkCols.isNotEmpty()) {
                lines.add("  PRIMARY KEY (" + pkCols.joinToString(", ") { quote(it.name) } + ")")
            }
            sb.append(lines.joinToString(",\n")).append("\n);\n")
            val pkColNames = pkCols.map { it.name }
            for (idx in indexes) {
                if (pkColNames.isNotEmpty() && idx.columns == pkColNames) continue // 主键背后的索引不再重复输出
                sb.append("\nCREATE ").append(if (idx.unique) "UNIQUE " else "").append("INDEX ")
                        .append(quote(idx.name)).append(" ON ").append(quote(schema)).append('.').append(quote(table))
                        .append(" (").append(idx.columns.joinToString(", ") { quote(it) }).append(");\n")
            }
            return sb.toString()
        }
    }

    /** MySQL 系用 catalog 定位库;PG/DM 系用 schema */
    protected open fun catalogBased(): Boolean = false

    override fun schemaIsCatalog(): Boolean = catalogBased()

    /** 执行 "分组键, COUNT(*)" 两列聚合查询,供 countTablesBySchema 各实现复用 */
    @Throws(SQLException::class)
    protected fun queryCountByGroup(conn: Connection, sql: String): MutableMap<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                while (rs.next()) {
                    counts[rs.getString(1)] = rs.getInt(2)
                }
            }
        }
        return counts
    }

    /** 执行 "分组键, SUM(字节)" 两列聚合查询,供 sumSizeBySchema 各实现复用 */
    @Throws(SQLException::class)
    protected fun queryLongByGroup(conn: Connection, sql: String): MutableMap<String, Long> {
        val sums = LinkedHashMap<String, Long>()
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                while (rs.next()) {
                    sums[rs.getString(1)] = rs.getLong(2)
                }
            }
        }
        return sums
    }

    /** 执行单列单行查询,返回首行首列字符串(无行返回 null);供 currentSchema 各实现复用 */
    @Throws(SQLException::class)
    protected fun queryFirstString(conn: Connection, sql: String): String? {
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                return if (rs.next()) rs.getString(1) else null
            }
        }
    }

    /** 执行无返回语句(SET/ALTER SESSION 等会话级命令);供 useSchema 各实现复用 */
    @Throws(SQLException::class)
    protected fun executeCommand(conn: Connection, sql: String) {
        conn.createStatement().use { st -> st.execute(sql) }
    }

    @Throws(SQLException::class)
    override fun listColumns(conn: Connection, schema: String, table: String): List<ColumnMeta> {
        val meta = conn.metaData
        val catalog = if (catalogBased()) schema else null
        val schemaPattern = if (catalogBased()) null else schema

        // 主键列及序号
        val pk = LinkedHashMap<String, Int>()
        meta.getPrimaryKeys(catalog, schemaPattern, table).use { rs ->
            while (rs.next()) {
                pk[rs.getString("COLUMN_NAME")] = rs.getShort("KEY_SEQ").toInt()
            }
        }

        // 唯一索引首列
        // approximate 必须传 true:ojdbc 23c 在 approximate=false 且非本地事务时会先执行
        // DBMS_STATS.GATHER_TABLE_STATS(schema, table) 再查索引——只读工具不该改写客户库的统计信息,
        // 且收集失败(权限不足)时驱动内 CallableStatement 不 close,逐表泄漏游标直至 ORA-01000;
        // 此处只取索引名/列名/序号,不读 CARDINALITY,近似结果无影响
        val uniqueFirst = HashMap<String, String>() // indexName -> firstColumn
        val uniqueOrd = HashMap<String, Int>()
        try {
            meta.getIndexInfo(catalog, schemaPattern, table, true, true).use { rs ->
                while (rs.next()) {
                    val idx = rs.getString("INDEX_NAME")
                    val col = rs.getString("COLUMN_NAME")
                    if (idx == null || col == null) continue
                    val ord = rs.getInt("ORDINAL_POSITION")
                    val prev = uniqueOrd[idx]
                    if (prev == null || ord < prev) {
                        uniqueOrd[idx] = ord
                        uniqueFirst[idx] = col
                    }
                }
            }
        } catch (ignored: SQLException) {
            // 部分驱动不支持 getIndexInfo,忽略,仅影响分段键选择
        }

        val cols = ArrayList<ColumnMeta>()
        meta.getColumns(catalog, schemaPattern, table, null).use { rs ->
            while (rs.next()) {
                val name = rs.getString("COLUMN_NAME")
                val typeName = rs.getString("TYPE_NAME")
                val jdbcType = rs.getInt("DATA_TYPE")
                val pkSeq = pk[name]
                val uniqueFirstCol = uniqueFirst.containsValue(name)
                val nullable = rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls
                val defaultValue = rs.getString("COLUMN_DEF")
                val comment = rs.getString("REMARKS")
                val size = rs.getInt("COLUMN_SIZE")
                var digits = 0
                try {
                    digits = rs.getInt("DECIMAL_DIGITS")
                } catch (ignored: SQLException) {
                    // 部分驱动不支持 DECIMAL_DIGITS
                }
                cols.add(ColumnMeta(name, typeName, displayType(typeName, size, digits), jdbcType,
                        nullable, defaultValue, comment ?: "",
                        pkSeq != null, pkSeq ?: 0, uniqueFirstCol))
            }
        }
        return cols
    }

    /** 整库字段清单:与 [listColumns] 同一 catalog/schema 口径,JDBC 元数据一次取全库(table 传 null) */
    @Throws(SQLException::class)
    override fun listSchemaColumns(conn: Connection, schema: String): List<SchemaColumn> =
        querySchemaColumns(conn, schema, null)

    /** 单表字段清单(lite):与整库版同 catalog/schema 口径,table 限定为具体表名(分批拉取用) */
    @Throws(SQLException::class)
    override fun listSchemaColumns(conn: Connection, schema: String, table: String): List<SchemaColumn> =
        querySchemaColumns(conn, schema, table)

    /** listSchemaColumns 两个重载的公共实现:tablePattern 为 null 时取整个 schema */
    @Throws(SQLException::class)
    private fun querySchemaColumns(conn: Connection, schema: String, tablePattern: String?): List<SchemaColumn> {
        val meta = conn.metaData
        val catalog = if (catalogBased()) schema else null
        val schemaPattern = if (catalogBased()) null else schema
        val columns = ArrayList<SchemaColumn>()
        meta.getColumns(catalog, schemaPattern, tablePattern, null).use { rs ->
            while (rs.next()) {
                val size = rs.getInt("COLUMN_SIZE")
                var digits = 0
                try {
                    digits = rs.getInt("DECIMAL_DIGITS")
                } catch (ignored: SQLException) {
                    // 部分驱动不支持 DECIMAL_DIGITS
                }
                columns.add(SchemaColumn(
                        rs.getString("TABLE_NAME"),
                        rs.getString("COLUMN_NAME"),
                        displayType(rs.getString("TYPE_NAME"), size, digits),
                        rs.getString("REMARKS") ?: ""))
            }
        }
        return columns
    }

    /** 表索引结构:索引名 + 是否唯一 + 按 ORDINAL_POSITION 排序的索引列;主键索引也包含在内 */
    @Throws(SQLException::class)
    override fun listIndexes(conn: Connection, schema: String, table: String): List<IndexMeta> {
        val meta = conn.metaData
        val catalog = if (catalogBased()) schema else null
        val schemaPattern = if (catalogBased()) null else schema

        val uniqueByIndex = HashMap<String, Boolean>()
        val colsByIndex = HashMap<String, TreeMap<Int, String>>()
        try {
            // approximate=true:同 listColumns,避免 ojdbc 23c 附带执行 DBMS_STATS.GATHER_TABLE_STATS
            meta.getIndexInfo(catalog, schemaPattern, table, false, true).use { rs ->
                while (rs.next()) {
                    val idx = rs.getString("INDEX_NAME")
                    val col = rs.getString("COLUMN_NAME")
                    // 跳过表统计行(null 索引名)与表达式/函数索引行(null 列名)
                    if (idx == null || col == null) continue
                    uniqueByIndex[idx] = !rs.getBoolean("NON_UNIQUE")
                    colsByIndex.getOrPut(idx) { TreeMap() }[rs.getInt("ORDINAL_POSITION")] = col
                }
            }
        } catch (ignored: SQLException) {
            // 部分驱动不支持 getIndexInfo,返回空(索引结构展示缺省,不影响字段)
        }
        return colsByIndex.entries
            .sortedBy { it.key }
            .map { (name, cols) -> IndexMeta(name, uniqueByIndex[name] ?: false, cols.values.toList()) }
    }

    /** 表结构 DDL:默认按字段/索引元数据拼接(降级口径);有原生取数语句的方言覆盖 */
    @Throws(SQLException::class)
    override fun tableDdl(conn: Connection, schema: String, table: String): String {
        return buildTableDdl(::quote, schema, table, listColumns(conn, schema, table), listIndexes(conn, schema, table))
    }

    /**
     * 经 DBMS_METADATA.GET_DDL 取原生 DDL(Oracle/达梦可用):表 DDL + 未内嵌的索引 DDL。
     * GET_DDL('TABLE') 是否内嵌索引取决于会话 transform 设置,故按 listIndexes 逐个比对补取;
     * 权限不足(ORA-31603 等)或包不存在时返回 null,由调用方降级为 [tableDdl] 默认拼接
     */
    protected fun dbmsMetadataDdl(conn: Connection, schema: String, table: String): String? {
        return try {
            val esc = { s: String -> s.replace("'", "''") }
            val sb = StringBuilder()
            val tableDdl = queryFirstString(conn,
                    "SELECT DBMS_METADATA.GET_DDL('TABLE', '" + esc(table) + "', '" + esc(schema) + "') FROM DUAL")
            if (tableDdl.isNullOrBlank()) return null
            sb.append(tableDdl.trim())
            for (idx in listIndexes(conn, schema, table)) {
                if (sb.contains(idx.name)) continue // 已内嵌在表 DDL 中
                val idxDdl = queryFirstString(conn,
                        "SELECT DBMS_METADATA.GET_DDL('INDEX', '" + esc(idx.name) + "', '" + esc(schema) + "') FROM DUAL")
                if (!idxDdl.isNullOrBlank()) sb.append("\n\n").append(idxDdl.trim())
            }
            sb.toString()
        } catch (e: SQLException) {
            log.warn("DBMS_METADATA.GET_DDL 失败,降级为元数据拼接: {}.{} - {}", schema, table, e.message)
            null
        }
    }

    /** 统计指定库/schema 下所有基表的字段总数;只算基表(与 listTables 一致),不含视图 */
    @Throws(SQLException::class)
    override fun countColumns(conn: Connection, schema: String): Long {
        val meta = conn.metaData
        val catalog = if (catalogBased()) schema else null
        val schemaPattern = if (catalogBased()) null else schema
        val baseTables = HashSet<String>()
        meta.getTables(catalog, schemaPattern, null, arrayOf("TABLE")).use { rs ->
            while (rs.next()) {
                baseTables.add(rs.getString("TABLE_NAME"))
            }
        }
        var count = 0L
        meta.getColumns(catalog, schemaPattern, null, null).use { rs ->
            while (rs.next()) {
                if (baseTables.contains(rs.getString("TABLE_NAME"))) {
                    count++
                }
            }
        }
        return count
    }

    /** 由类型名+长度+小数位拼展示类型:varchar(50)、decimal(10,2)、bigint */
    protected open fun displayType(typeName: String?, size: Int, decimalDigits: Int): String {
        if (typeName == null) {
            return ""
        }
        if (decimalDigits > 0) {
            return "$typeName($size,$decimalDigits)"
        }
        if (size > 0 && isCharOrBinaryType(typeName)) {
            return "$typeName($size)"
        }
        return typeName
    }

    private fun isCharOrBinaryType(typeName: String): Boolean {
        val t = typeName.lowercase()
        return t.contains("char") || t.contains("text") || t.contains("clob")
                || t.contains("binary") || t.contains("blob") || t.contains("varchar")
    }

    override fun pickChunkKey(cols: List<ColumnMeta>): ColumnMeta? {
        val pkCols = cols.filter { it.primaryKey }.sortedBy { it.pkSeq }
        if (pkCols.size == 1 && pkCols[0].isComparable()) {
            return pkCols[0]
        }
        if (pkCols.isNotEmpty() && pkCols[0].isComparable()) {
            return pkCols[0]
        }
        return cols.firstOrNull { it.uniqueIndexFirst && it.isComparable() }
    }

    @Throws(SQLException::class)
    override fun planChunks(conn: Connection, schema: String, table: String,
                            chunkKey: ColumnMeta?, estRows: Long, chunksPerTable: Int): List<Range> {
        if (chunkKey == null || estRows <= 0) {
            return listOf(Range.whole())
        }
        val qTable = qualifiedTable(schema, table)
        val qKey = quote(chunkKey.name)

        val ranges = ArrayList<Range>()
        if (chunkKey.isNumeric()) {
            conn.createStatement().use { st ->
                st.executeQuery("SELECT MIN($qKey), MAX($qKey) FROM $qTable").use { rs ->
                    if (rs.next() && rs.getObject(1) != null) {
                        val min = rs.getBigDecimal(1)
                        val max = rs.getBigDecimal(2)
                        ranges.addAll(splitNumeric(min, max, chunksPerTable))
                    }
                }
            }
        } else {
            // 非数值键:按估算行数步进取边界值
            // 采用 seek(keyset)+固定步进:每段从上一段边界(prev)之后取第 step 条,避免
            // OFFSET 深分页每次从索引头扫 N 行(O(N²) 全表遍历,大表 varchar 键场景会把服务器 IO 打满)
            val step = maxOf(1L, estRows / chunksPerTable)
            var prev: String? = null
            for (i in 1 until chunksPerTable) {
                var boundary: String? = null
                conn.createStatement().use { st ->
                    st.executeQuery(boundaryQuery(conn, qTable, qKey, prev, step, chunkKey)).use { rs ->
                        if (rs.next()) {
                            boundary = readBoundaryValue(rs, chunkKey)
                        }
                    }
                }
                if (boundary == null) {
                    break // 没那么多行了
                }
                if (prev == null || prev != boundary) {
                    ranges.add(Range(prev, boundary, false))
                    prev = boundary
                }
            }
            if (ranges.isNotEmpty()) {
                ranges.add(Range(prev, null, false))
            }
        }

        if (ranges.isEmpty()) {
            // 查不到任何分段边界(键全为 NULL,或非 NULL 行数不足 step):whole 已覆盖全表含 NULL 行,
            // 直接返回,不能再追加 nullChunk 段,否则 NULL 行被统计两次
            return listOf(Range.whole())
        }

        // 分段键为 NULL 的行需要补充分段
        conn.createStatement().use { st ->
            st.executeQuery(nullChunkProbeQuery(conn, qTable, qKey)).use { rs ->
                if (rs.next()) {
                    ranges.add(Range(null, null, true))
                }
            }
        }
        return ranges
    }

    private fun splitNumeric(min: BigDecimal, max: BigDecimal, n: Int): List<Range> {
        val ranges = ArrayList<Range>()
        if (min >= max) {
            ranges.add(Range(min.toPlainString(), null, false))
            return ranges
        }
        var step = max.subtract(min).divide(BigDecimal.valueOf(n.toLong()), MathContext.DECIMAL64)
        if (step < BigDecimal.ONE && min.stripTrailingZeros().scale() <= 0) {
            step = BigDecimal.ONE // 整型键保证每段至少跨 1
        }
        var cur = min
        for (i in 0 until n) {
            val next = cur.add(step)
            val last = i == n - 1 || next >= max
            ranges.add(Range(cur.toPlainString(), if (last) null else next.toPlainString(), false))
            if (last) {
                break
            }
            cur = next
        }
        return ranges
    }

    /** 统计字符列空串用的去两端空白表达式;SQL Server 2016- 无 TRIM,方言可覆盖 */
    protected open fun trimExpr(quotedCol: String): String = "TRIM($quotedCol)"

    override fun selectorLayout(cols: List<ColumnMeta>, rules: List<NullRule>?): List<BooleanArray> {
        val layout = ArrayList<BooleanArray>(cols.size)
        for (c in cols) {
            val hasRule = rules != null && rules.any { it.matches(c.name) }
            layout.add(booleanArrayOf(c.isCharacter(), hasRule)) // null 计数恒有
        }
        return layout
    }

    override fun buildColumnStatsSql(schema: String, table: String, cols: List<ColumnMeta>,
                                     range: Range?, chunkKey: ColumnMeta?, rules: List<NullRule>?,
                                     sampled: Boolean, sampleRows: Long, estRows: Long?): String {
        val qTable = qualifiedTable(schema, table)
        val from = if (sampled) sampledFrom(qTable, sampleRows, estRows) else qTable
        val suffix = if (sampled) sampledLimit(sampleRows) else ""
        return buildColumnStatsSqlFrom(from, suffix, cols, range, chunkKey, rules)
    }

    /**
     * 聚合求和表达式:默认 SUM(...);个别引擎 SUM 空集返回 NULL(驱动 getLong 解析空串会抛错)时,
     * 方言可覆盖为 COALESCE(SUM(...), 0) 兜底。
     */
    protected open fun sumOrZero(expr: String): String = "SUM($expr)"

    /** 按指定 FROM 源与尾部采样后缀组装统计 SQL(供子类按表特性定制采样源而无需复制外层聚合与谓词拼装) */
    protected fun buildColumnStatsSqlFrom(from: String, sampledSuffix: String, cols: List<ColumnMeta>,
                                          range: Range?, chunkKey: ColumnMeta?, rules: List<NullRule>?): String {
        val select = StringBuilder("SELECT COUNT(*) AS total")
        for (i in cols.indices) {
            val c = cols[i]
            val q = quote(c.name)
            select.append(", ").append(sumOrZero("CASE WHEN " + q + " IS NULL THEN 1 ELSE 0 END"))
                .append(" AS c").append(i).append("_null")
            if (c.isCharacter()) {
                select.append(", ").append(sumOrZero("CASE WHEN " + trimExpr(q) + " = '' THEN 1 ELSE 0 END"))
                    .append(" AS c").append(i).append("_empty")
            }
            if (rules != null) {
                val values = rules.filter { it.matches(c.name) }
                        .flatMap { it.values }.distinct()
                if (values.isNotEmpty()) {
                    val caseExpr = StringBuilder("CASE WHEN ").append(q).append(" IN (")
                    for (j in values.indices) {
                        if (j > 0) caseExpr.append(", ")
                        caseExpr.append(literal(values[j], c))
                    }
                    caseExpr.append(") THEN 1 ELSE 0 END")
                    select.append(", ").append(sumOrZero(caseExpr.toString()))
                        .append(" AS c").append(i).append("_rule")
                }
            }
        }

        val sql = StringBuilder(select).append(" FROM ").append(from)

        val predicate = chunkRangePredicate(range, chunkKey)
        if (predicate != null) {
            sql.append(" WHERE ").append(predicate)
        }
        if (sampledSuffix.isNotEmpty()) {
            sql.append(sampledSuffix)
        }
        return sql.toString()
    }

    /** 分段谓词;分区主表采样时需放进子查询,保证 LIMIT 作用于当前分段而非全表 */
    protected fun chunkRangePredicate(range: Range?, chunkKey: ColumnMeta?): String? {
        if (range == null || chunkKey == null ||
                (range.start == null && range.end == null && !range.nullChunk)) {
            return null
        }
        val qKey = quote(chunkKey.name)
        if (range.nullChunk) {
            return "$qKey IS NULL"
        }
        val predicates = ArrayList<String>()
        if (range.start != null) {
            predicates.add(qKey + " >= " + literal(range.start, chunkKey))
        }
        if (range.end != null) {
            predicates.add(qKey + " < " + literal(range.end, chunkKey))
        }
        return predicates.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
    }

    /** 采样 FROM 子句;默认不特殊处理(配合 sampledLimit 退化为 LIMIT 采样,结果有偏) */
    protected open fun sampledFrom(qualifiedTable: String, sampleRows: Long, estRows: Long?): String {
        return qualifiedTable
    }

    /** 采样 LIMIT 后缀;已用 TABLESAMPLE 的方言返回空串 */
    protected open fun sampledLimit(sampleRows: Long): String {
        return limitClause(sampleRows)
    }

    override fun sampleRowsSql(schema: String, table: String, columns: List<String>, limit: Int): String {
        val cols = if (columns.isEmpty()) "*" else columns.joinToString(", ") { quote(it) }
        val from = if (schema.isBlank()) quote(table) else qualifiedTable(schema, table)
        return "SELECT $cols FROM $from" + limitClause(limit.toLong())
    }

    override fun distinctSampleSql(schema: String, table: String, column: String, limit: Int): String {
        val q = quote(column)
        val from = if (schema.isBlank()) quote(table) else qualifiedTable(schema, table)
        return "SELECT DISTINCT $q FROM $from WHERE $q IS NOT NULL" + limitClause(limit.toLong())
    }

    override fun hasDuplicateSql(schema: String, table: String, column: String): String {
        val q = quote(column)
        val from = if (schema.isBlank()) quote(table) else qualifiedTable(schema, table)
        return "SELECT $q FROM $from WHERE $q IS NOT NULL GROUP BY $q HAVING COUNT(*) > 1" + limitClause(1)
    }

    override fun maxValueSql(schema: String, table: String, column: String): String {
        val from = if (schema.isBlank()) quote(table) else qualifiedTable(schema, table)
        return "SELECT MAX(${quote(column)}) FROM $from"
    }

    override fun countRowsSql(schema: String, table: String, where: String?): String {
        val from = if (schema.isBlank()) quote(table) else qualifiedTable(schema, table)
        return "SELECT COUNT(*) FROM $from" + wherePart(where)
    }

    override fun pageRowsSql(conn: Connection, schema: String, table: String, columns: List<String>,
                             where: String?, orderBy: String?, offset: Long, limit: Int): String {
        val from = if (schema.isBlank()) quote(table) else qualifiedTable(schema, table)
        return pageRowsSql(from, columns, where, orderBy, offset, limit)
    }

    override fun streamAllSql(schema: String, table: String, columns: List<String>): String {
        val from = if (schema.isBlank()) quote(table) else qualifiedTable(schema, table)
        val cols = if (columns.isEmpty()) "*" else columns.joinToString(", ") { quote(it) }
        return "SELECT $cols FROM $from"
    }

    override fun configureStreamingRead(conn: Connection, stmt: Statement) {
        // 多数驱动默认就按 fetchSize 分批取数,显式设一批的量即可。
        // SQL Server 例外:驱动默认 responseBuffering=full 会整表缓冲进客户端内存(fetchSize 被忽略),
        // 真流式要连接 URL 属性 responseBuffering=adaptive,不便在池化连接上改——
        // 单侧 50 万行上限 + 比对列为字段子集,客户端缓冲可接受,先不引入 URL 级改造
        stmt.fetchSize = 1000
    }

    /** LIMIT/OFFSET 分页(MySQL/PG/Kingbase/OceanBase/达梦通用);拆出纯函数便于单测 */
    internal fun pageRowsSql(qTable: String, columns: List<String>, where: String?, orderBy: String?, offset: Long, limit: Int): String {
        val cols = if (columns.isEmpty()) "*" else columns.joinToString(", ") { quote(it) }
        return "SELECT $cols FROM $qTable" + wherePart(where) + orderPart(orderBy) + " LIMIT $limit OFFSET $offset"
    }

    /** WHERE 子句片段(用户输入原文透传,本地单机工具与 DataGrip 同口径) */
    protected fun wherePart(where: String?): String = if (where.isNullOrBlank()) "" else " WHERE $where"

    /** ORDER BY 子句片段(用户输入原文透传) */
    protected fun orderPart(orderBy: String?): String = if (orderBy.isNullOrBlank()) "" else " ORDER BY $orderBy"

    /** LIMIT 子句方言 */
    protected open fun limitClause(n: Long): String {
        return " LIMIT $n"
    }

    /** 边界值查询的分页后缀(带 ORDER BY 的查询) */
    protected open fun boundarySuffix(offset: Long): String {
        return " LIMIT 1 OFFSET $offset"
    }

    /** 非数值分段键的边界值查询:seek(keyset)+固定步进。
     *  prev 为空时从头取第 offset 行(首段);非空时取 "大于 prev 后偏移 offset 行" 的值,
     *  避免每次从头 OFFSET 深分页。seek 条件经 [literal] 渲染:Oracle 的 DATE/TIMESTAMP 键
     *  由方言覆写为显式 TO_TIMESTAMP,不依赖会话 NLS 隐式转换(ORA-01861) */
    @Throws(SQLException::class)
    protected open fun boundaryQuery(conn: Connection, qTable: String, qKey: String,
                                     prev: String?, offset: Long, key: ColumnMeta): String {
        val seek = if (prev == null) "" else " AND " + qKey + " > " + literal(prev, key)
        return "SELECT " + qKey + " FROM " + qTable +
                " WHERE " + qKey + " IS NOT NULL" + seek +
                " ORDER BY " + qKey +
                boundarySuffix(offset)
    }

    /** 边界值读取:默认按字符串原样;方言可覆写为固定格式输出,与 [literal] 的显式转换配套 */
    @Throws(SQLException::class)
    protected open fun readBoundaryValue(rs: ResultSet, key: ColumnMeta): String = rs.getString(1)

    /** 分段键 NULL 行探测查询 */
    @Throws(SQLException::class)
    protected open fun nullChunkProbeQuery(conn: Connection, qTable: String, qKey: String): String {
        return "SELECT 1 FROM " + qTable + " WHERE " + qKey + " IS NULL" +
                " ORDER BY " + qKey + limitClause(1)
    }

    /** 字面量渲染:数值列且值合法时原样输出,否则按字符串转义 */
    protected open fun literal(value: String?, col: ColumnMeta): String {
        if (col.isNumeric() && value != null && NUMERIC_LITERAL.matcher(value).matches()) {
            return value
        }
        return quoteString(value!!)
    }

    protected open fun quoteString(value: String): String {
        return "'" + value.replace("'", "''") + "'"
    }

    protected open fun qualifiedTable(schema: String, table: String): String {
        return quote(schema) + "." + quote(table)
    }
}
