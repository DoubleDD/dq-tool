package com.example.dq.dialect

import com.example.dq.model.ColumnMeta
import com.example.dq.model.Range
import com.example.dq.util.SqlLogConnection
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.sql.Types

/** PG 分区元数据与采样的 JDBC 打桩测试;真实执行由 PostgresPartitionTest 覆盖 */
class PostgresPartitionSqlTest {

    private val dialect = PostgresDialect()

    private fun supportPartitions(conn: Connection, indexKeyAtts: Boolean = true) {
        val st = mockk<Statement>(relaxed = true)
        val rs = mockk<ResultSet>(relaxed = true)
        every { conn.createStatement() } returns st
        every { st.executeQuery(match { it.contains("a.attname = 'relispartition'") }) } returns rs
        every { rs.next() } returns true
        every { rs.getBoolean(1) } returns true
        every { rs.getBoolean(2) } returns indexKeyAtts
    }

    @Test
    fun `表清单SQL排除子分区并仅将主表送入递归树聚合`() {
        val conn = mockk<Connection>(relaxed = true)
        supportPartitions(conn)
        val ps = mockk<PreparedStatement>(relaxed = true)
        val rs = mockk<ResultSet>(relaxed = true)
        var sql = ""
        every { conn.prepareStatement(any()) } answers {
            sql = firstArg()
            ps
        }
        every { ps.executeQuery() } returns rs
        every { rs.next() } returnsMany listOf(true, false)
        every { rs.getString(1) } returns "events"
        every { rs.getLong(2) } returns 300L
        every { rs.getLong(3) } returns 4096L
        every { rs.wasNull() } returns false
        every { rs.getString(4) } returns "事件主表"
        every { rs.getString(5) } returns ""

        val tables = dialect.listTables(conn, "public", listOf("events"))

        assertEquals(1, tables.size)
        assertEquals("events", tables.single().name)
        assertEquals(300L, tables.single().estRows)
        assertEquals(4096L, tables.single().sizeBytes)
        assertTrue(sql.contains("c.relkind IN ('r', 'p') AND NOT c.relispartition"))
        assertTrue(sql.contains("WHERE v.relkind = 'p' UNION ALL"))
        assertTrue(sql.contains("JOIN pg_catalog.pg_inherits i ON i.inhparent = pt.relid"))
        assertTrue(sql.contains("COALESCE(ps.n_live_tup, 0)"))
        assertTrue(sql.contains("COALESCE(ps.size_bytes, 0)"))
        assertTrue(sql.contains("c.relname IN (?)"))
    }

    @Test
    fun `索引查询显式转换int2vector并过滤失效索引与INCLUDE附属列`() {
        val conn = mockk<Connection>(relaxed = true)
        supportPartitions(conn, indexKeyAtts = true)
        val ps = mockk<PreparedStatement>(relaxed = true)
        val rs = mockk<ResultSet>(relaxed = true)
        var sql = ""
        every { conn.prepareStatement(any()) } answers {
            sql = firstArg()
            ps
        }
        every { ps.executeQuery() } returns rs
        every { rs.next() } returnsMany listOf(true, true, false)
        every { rs.getString(1) } returns "uk_events"
        every { rs.getBoolean(2) } returns true
        every { rs.getBoolean(3) } returns false
        every { rs.getString(4) } returnsMany listOf("id", "created_at")
        every { rs.getInt(5) } returnsMany listOf(1, 2)

        val indexes = dialect.listIndexes(conn, "public", "events")

        assertEquals(1, indexes.size)
        assertEquals("uk_events", indexes.single().name)
        assertTrue(indexes.single().unique)
        assertEquals(listOf("id", "created_at"), indexes.single().columns)
        assertTrue(sql.contains("unnest(CAST(ix.indkey AS smallint[]))"), sql)
        assertFalse(sql.contains("unnest(ix.indkey)"), sql)
        assertTrue(sql.contains("ix.indisvalid"), sql)
        assertTrue(sql.contains("k.ord <= ix.indnkeyatts"), sql)

        // PG 10(无 indnkeyatts 列)自动回退 ix.indnatts
        val pg10Conn = mockk<Connection>(relaxed = true)
        supportPartitions(pg10Conn, indexKeyAtts = false)
        var pg10Sql = ""
        every { pg10Conn.prepareStatement(any()) } answers {
            pg10Sql = firstArg()
            ps
        }
        every { rs.next() } returns false
        dialect.listIndexes(pg10Conn, "public", "events")
        assertTrue(pg10Sql.contains("k.ord <= ix.indnatts"), pg10Sql)
    }

    @Test
    fun `字段列表在驱动漏报分区索引时由系统目录补齐PK与UNI标记`() {
        val conn = mockk<Connection>(relaxed = true)
        supportPartitions(conn)
        val meta = mockk<DatabaseMetaData>(relaxed = true)
        val emptyRs = mockk<ResultSet>(relaxed = true)
        every { emptyRs.next() } returns false
        every { conn.metaData } returns meta
        every { meta.url } returns ""
        // 模拟老版金仓/瀚高驱动对分区主表(relkind='p')的 getPrimaryKeys/getIndexInfo 均返回空
        every { meta.getPrimaryKeys(any(), any(), any()) } returns emptyRs
        every { meta.getIndexInfo(any(), any(), any(), any(), any()) } returns emptyRs

        val colRs = mockk<ResultSet>(relaxed = true)
        every { meta.getColumns(null, "public", "events", null) } returns colRs
        every { colRs.next() } returnsMany listOf(true, true, true, false)
        every { colRs.getString("COLUMN_NAME") } returnsMany listOf("id", "code", "name")
        every { colRs.getString("TYPE_NAME") } returnsMany listOf("int8", "varchar", "varchar")
        every { colRs.getInt("DATA_TYPE") } returnsMany listOf(Types.BIGINT, Types.VARCHAR, Types.VARCHAR)
        every { colRs.getInt("NULLABLE") } returns DatabaseMetaData.columnNoNulls
        every { colRs.getString("COLUMN_DEF") } returns null
        every { colRs.getString("REMARKS") } returns ""
        every { colRs.getInt("COLUMN_SIZE") } returnsMany listOf(19, 32, 50)
        every { colRs.getInt("DECIMAL_DIGITS") } returns 0

        val ps = mockk<PreparedStatement>(relaxed = true)
        val idxRs = mockk<ResultSet>(relaxed = true)
        every { conn.prepareStatement(match { it.contains("pg_catalog.pg_index") }) } returns ps
        every { ps.executeQuery() } returns idxRs
        every { idxRs.next() } returnsMany listOf(true, true, false)
        every { idxRs.getString(1) } returnsMany listOf("events_pkey", "uk_code")
        every { idxRs.getBoolean(2) } returns true
        every { idxRs.getBoolean(3) } returnsMany listOf(true, false)
        every { idxRs.getString(4) } returnsMany listOf("id", "code")
        every { idxRs.getInt(5) } returnsMany listOf(1, 1)

        val cols = dialect.listColumns(conn, "public", "events").associateBy { it.name }

        assertTrue(cols["id"]!!.primaryKey)
        assertEquals(1, cols["id"]!!.pkSeq)
        assertTrue(cols["code"]!!.uniqueIndexFirst)
        assertFalse(cols["name"]!!.primaryKey)
        assertFalse(cols["name"]!!.uniqueIndexFirst)
        assertEquals("id", dialect.pickChunkKey(cols.values.toList())?.name)
    }

    @Test
    fun `系统目录能力按URL跨代理连接命中缓存且连接故障不污染缓存`() {
        val url = "jdbc:kingbase8://127.0.0.1:54321/part_cache_" + System.nanoTime()
        try {
            val raw1 = mockk<Connection>(relaxed = true)
            val meta1 = mockk<DatabaseMetaData>(relaxed = true)
            every { raw1.metaData } returns meta1
            every { meta1.url } returns url
            supportPartitions(raw1)

            val raw2 = mockk<Connection>(relaxed = true)
            val meta2 = mockk<DatabaseMetaData>(relaxed = true)
            every { raw2.metaData } returns meta2
            every { meta2.url } returns url

            // 模拟生产 DataSourceService 每次借连接都包一层全新的 SqlLogConnection 动态代理
            val wrapped1 = SqlLogConnection.wrap(raw1)
            val wrapped2 = SqlLogConnection.wrap(raw2)

            assertTrue(dialect.capabilities(wrapped1).declarativePartition)
            assertTrue(dialect.capabilities(wrapped2).declarativePartition)
            verify(exactly = 1) { raw1.createStatement() }
            verify(exactly = 0) { raw2.createStatement() }
        } finally {
            PostgresDialect.CAPABILITY_CACHE.remove(url)
        }

        val brokenUrl = "jdbc:kingbase8://127.0.0.1:54321/broken_" + System.nanoTime()
        try {
            val brokenConn = mockk<Connection>(relaxed = true)
            val meta = mockk<DatabaseMetaData>(relaxed = true)
            val st = mockk<Statement>(relaxed = true)
            every { brokenConn.metaData } returns meta
            every { meta.url } returns brokenUrl
            every { brokenConn.createStatement() } returns st
            every { st.executeQuery(any()) } throws SQLException("connection reset", "08006")

            assertThrows(SQLException::class.java) { dialect.capabilities(brokenConn) }
            assertFalse(PostgresDialect.CAPABILITY_CACHE.containsKey(brokenUrl),
                "连接级异常不得把 false 写入能力缓存")
        } finally {
            PostgresDialect.CAPABILITY_CACHE.remove(brokenUrl)
        }
    }

    @Test
    fun `库总体积按顶层表所在schema归集子分区空间`() {
        val conn = mockk<Connection>(relaxed = true)
        supportPartitions(conn)
        val st = mockk<Statement>(relaxed = true)
        val probeRs = mockk<ResultSet>(relaxed = true)
        val sumRs = mockk<ResultSet>(relaxed = true)
        var sumSql = ""
        every { conn.createStatement() } returns st
        every { st.executeQuery(any()) } answers {
            val q = firstArg<String>()
            if (q.contains("a.attname = 'relispartition'")) probeRs else {
                sumSql = q
                sumRs
            }
        }
        every { probeRs.next() } returns true
        every { probeRs.getBoolean(1) } returns true
        every { probeRs.getBoolean(2) } returns true
        every { sumRs.next() } returnsMany listOf(true, false)
        every { sumRs.getString(1) } returns "public"
        every { sumRs.getLong(2) } returns 8192L

        val sizes = dialect.sumSizeBySchema(conn)

        assertEquals(8192L, sizes["public"])
        assertTrue(sumSql.contains("WITH RECURSIVE roots(nspname, relid, relkind)"), sumSql)
        assertTrue(sumSql.contains("WHERE r.relkind = 'p' AND child.relispartition"), sumSql)
    }

    @Test
    fun `分区主表采样把分段谓词放进LIMIT子查询`() {
        val conn = mockk<Connection>(relaxed = true)
        supportPartitions(conn)
        val ps = mockk<PreparedStatement>(relaxed = true)
        val rs = mockk<ResultSet>(relaxed = true)
        every { conn.prepareStatement(match { it.contains("c.relkind = 'p'") }) } returns ps
        every { ps.executeQuery() } returns rs
        every { rs.next() } returns true
        val key = ColumnMeta("created_at", "date", Types.DATE, true, 1, false)
        val value = ColumnMeta("name", "varchar", Types.VARCHAR, false, 0, false)

        val sql = dialect.buildColumnStatsSql(conn, "public", "events", listOf(key, value),
            Range("2025-01-01", "2026-01-01", false), key, emptyList(), true, 100L, 10000L)

        assertFalse(sql.contains("TABLESAMPLE"))
        assertTrue(sql.contains("FROM (SELECT * FROM \"public\".\"events\" WHERE"))
        assertTrue(sql.contains("\"created_at\" >= '2025-01-01' AND \"created_at\" < '2026-01-01'"))
        assertTrue(sql.contains("LIMIT 100) AS dq_sample"))
    }

    @Test
    fun `普通表仍使用TABLESAMPLE`() {
        val conn = mockk<Connection>(relaxed = true)
        supportPartitions(conn)
        val ps = mockk<PreparedStatement>(relaxed = true)
        val rs = mockk<ResultSet>(relaxed = true)
        every { conn.prepareStatement(match { it.contains("c.relkind = 'p'") }) } returns ps
        every { ps.executeQuery() } returns rs
        every { rs.next() } returns false

        val sql = dialect.buildColumnStatsSql(conn, "public", "plain",
            listOf(ColumnMeta("id", "int8", Types.BIGINT, true, 1, false)),
            null, null, emptyList(), true, 100L, 10000L)

        assertTrue(sql.contains("TABLESAMPLE SYSTEM"))
        assertFalse(sql.contains("LIMIT"))
    }
}
