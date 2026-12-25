package com.example.dq.dialect

import com.example.dq.model.ColumnMeta
import com.example.dq.model.DbType
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.ResultSet
import java.sql.Types

/** 数据中台 dpa-jdbc 方言:URL 识别、Hive 反引号、元数据 REST 解析与统计 SQL 的 COALESCE 兜底 */
class DpaDialectTest {

    private val dialect = DpaDialect()
    private val om = ObjectMapper()

    private fun fixtureDialect(provider: (String) -> JsonNode): DpaDialect =
        object : DpaDialect() {
            override fun metadataRoot(conn: Connection, path: String): JsonNode = provider(path)
        }

    private fun bulkRoot(tablesJson: String): JsonNode =
        om.readTree("""{"code":200,"totalPages":1,"totalElements":2,"data":$tablesJson}""")

    @Test
    fun `jdbc yunli URL 识别为 DPA 且方言已注册`() {
        assertEquals(DbType.DPA, DbType.fromJdbcUrl("jdbc:yunli://10.0.0.1:8080"))
        assertEquals(DbType.DPA, DbType.fromJdbcUrl("JDBC:YUNLI://h:1?engine=mpp"))
        val registered = DialectFactory.get(DbType.DPA)
        assertEquals(DbType.DPA, registered.type())
        assertEquals("com.yunli.dpa.jdbc.Driver", registered.driverClassName())
    }

    @Test
    fun `Hive 标识符用反引号转义且表不带虚拟 schema 前缀`() {
        assertEquals("`a``b`", dialect.quote("a`b"))
        assertEquals(listOf("default"), dialect.listSchemas(mockk(relaxed = true)))
        assertEquals("default", dialect.currentSchema(mockk(relaxed = true)))
    }

    @Test
    fun `统计 SQL 对 SUM 用 COALESCE 兜底且全部标识符用反引号`() {
        val cols = listOf(
            ColumnMeta(name = "name", typeName = "string", displayType = "string(128)",
                jdbcType = Types.VARCHAR, nullable = true, defaultValue = null, comment = "",
                primaryKey = false, pkSeq = 0, uniqueIndexFirst = false),
            ColumnMeta(name = "id", typeName = "bigint", displayType = "bigint",
                jdbcType = Types.BIGINT, nullable = true, defaultValue = null, comment = "",
                primaryKey = true, pkSeq = 1, uniqueIndexFirst = false),
        )
        val sql = dialect.buildColumnStatsSql("default", "t", cols, null, null, null, false, 0, null)
        assertTrue(sql.contains("COALESCE(SUM(CASE WHEN `name` IS NULL THEN 1 ELSE 0 END), 0) AS c0_null"), sql)
        assertTrue(sql.contains("COALESCE(SUM(CASE WHEN TRIM(`name`) = '' THEN 1 ELSE 0 END), 0) AS c0_empty"), sql)
        assertFalse(sql.contains("c1_empty"), sql)
        assertTrue(sql.contains("FROM `t`"), sql)
        assertFalse(sql.contains("\"name\""), sql)
        assertFalse(sql.contains("\"default\".\"t\""), sql)
    }

    @Test
    fun `listColumns 解析 REST 明细并映射四种类型与主键序号`() {
        val detail = om.readTree("""{"code":200,"data":{"name":"t","friendlyName":"表一","description":"表描述","columns":[
            {"name":"id","type":"BIGINT","length":null,"friendlyName":"用户ID","description":"主键ID","primaryKey":true},
            {"name":"name","type":"string","length":128,"friendlyName":"姓名","description":"","primaryKey":false},
            {"name":"created_at","type":"timestamp","length":null,"friendlyName":null,"description":null,"primaryKey":false},
            {"name":"score","type":"double","length":null,"friendlyName":null,"description":null,"primaryKey":false}
        ]}}""")
        val d = fixtureDialect { path ->
            assertTrue(path.endsWith("/tables/t?returnColumn=true&returnTag=false"), path)
            detail
        }
        val cols = d.listColumns(mockk(relaxed = true), "default", "t")
        assertEquals(listOf("id", "name", "created_at", "score"), cols.map { it.name })
        val id = cols[0]
        assertEquals(Types.BIGINT, id.jdbcType)
        assertEquals("bigint", id.displayType)
        assertEquals("用户ID — 主键ID", id.comment)
        assertTrue(id.primaryKey)
        assertEquals(1, id.pkSeq)
        assertTrue(id.nullable)
        assertNull(id.defaultValue)
        assertFalse(id.uniqueIndexFirst)

        assertEquals(Types.VARCHAR, cols[1].jdbcType)
        assertEquals("string(128)", cols[1].displayType)
        assertEquals("姓名", cols[1].comment)
        assertEquals(0, cols[1].pkSeq)
        assertEquals(Types.TIMESTAMP, cols[2].jdbcType)
        assertEquals(Types.DOUBLE, cols[3].jdbcType)
    }

    @Test
    fun `listTables 走 REST 轻量表头清单并合并中文名与描述`() {
        val root = bulkRoot("""[
            {"name":"t2","friendlyName":"","description":null,"columns":[]},
            {"name":"t1","friendlyName":"表一","description":"表一描述","columns":[]},
            {"name":"t3","friendlyName":"","description":"只有描述","columns":[]}
        ]""")
        val d = fixtureDialect { path ->
            assertTrue(path.contains("pageSize=100") && path.contains("returnColumn=false"), path)
            root
        }
        val tables = d.listTables(mockk(relaxed = true), "default")
        assertEquals(listOf("t1", "t2", "t3"), tables.map { it.name })
        assertEquals("表一 — 表一描述", tables[0].comment)
        assertEquals("", tables[1].comment)
        assertEquals("只有描述", tables[2].comment)
        assertNull(tables[0].estRows)
        assertNull(tables[0].sizeBytes)
    }

    @Test
    fun `大 schema 表清单走标准 JDBC 快速路径且不再拉 REST 分页和逐表备注`() {
        val conn = mockk<Connection>(relaxed = true)
        val meta = mockk<DatabaseMetaData>(relaxed = true)
        val rs = mockk<ResultSet>(relaxed = true)
        val names = (1..5000).map { "t$it" }
        every { conn.metaData } returns meta
        every { meta.getTables(null, null, "%", null) } returns rs
        every { rs.next() } returnsMany (List(names.size) { true } + false)
        every { rs.getString("TABLE_NAME") } returnsMany names
        every { rs.getString("REMARKS") } returns ""
        var restCalls = 0
        val d = fixtureDialect { restCalls++; error("大 schema 不应再走 REST 全量分页/逐表备注") }

        val tables = d.listTables(conn, "default")

        assertEquals(5000, tables.size)
        assertEquals(0, restCalls)
    }

    @Test
    fun `REST 表清单多页时并发拉全且按表名排序`() {
        val d = fixtureDialect { path ->
            val page = Regex("pageNum=(\\d+)").find(path)!!.groupValues[1].toInt()
            om.readTree("""{"code":200,"totalPages":3,"data":[{"name":"t${4 - page}"}]}""")
        }
        val tables = d.listTables(mockk(relaxed = true), "default")
        assertEquals(listOf("t1", "t2", "t3"), tables.map { it.name })
    }

    @Test
    fun `countTablesBySchema 优先取标准 JDBC 表数量且 countColumns 汇总批量字段`() {
        val restRoot = bulkRoot("""[
            {"name":"t1","friendlyName":"表一","columns":[]},
            {"name":"t2","columns":[]}
        ]""")
        val conn = mockk<Connection>(relaxed = true)
        val meta = mockk<DatabaseMetaData>(relaxed = true)
        val rs = mockk<ResultSet>(relaxed = true)
        every { conn.metaData } returns meta
        every { meta.getTables(null, null, "%", null) } returns rs
        every { rs.getString("REMARKS") } returns ""
        every { rs.next() } returnsMany listOf(true, true, false)
        every { rs.getString("TABLE_NAME") } returnsMany listOf("t2", "t3")
        val detail3 = om.readTree("""{"code":200,"data":{"name":"t3","friendlyName":"表三","description":"共享表","columns":[]}}""")
        val d = fixtureDialect { path -> if (path.contains("/tables/t3?")) detail3 else restRoot }

        // 数据资源 REST 只有 t1/t2,标准 JDBC shares 多出 t3:listTables 并集应含三张
        val merged = d.listTables(conn, "default")
        assertEquals(listOf("t1", "t2", "t3"), merged.map { it.name })
        assertEquals("表一", merged[0].comment)
        // shares 独有的表用 REST 明细接口补回 friendlyName/description 备注
        assertEquals("表三 — 共享表", merged[2].comment)

        // countTablesBySchema 用 shares 标准 JDBC 表数量,不再为了计数重跑 listTables 全量分页
        every { rs.next() } returnsMany listOf(true, true, false)
        every { rs.getString("TABLE_NAME") } returnsMany listOf("t2", "t3")
        assertEquals(mapOf("default" to 2), d.countTablesBySchema(conn))

        val bulk = bulkRoot("""[
            {"name":"t1","columns":[{"name":"a","type":"bigint"},{"name":"b","type":"string"}]},
            {"name":"t2","columns":[{"name":"c","type":"double"}]}
        ]""")
        val colsD = fixtureDialect { path ->
            assertTrue(path.contains("returnColumn=true"), path)
            bulk
        }
        assertEquals(3L, colsD.countColumns(mockk(relaxed = true), "default"))
        val schemaCols = colsD.listSchemaColumns(mockk(relaxed = true), "default")
        assertEquals(listOf("t1.a", "t1.b", "t2.c"), schemaCols.map { it.table + "." + it.name })
        assertEquals(listOf("bigint", "string", "double"), schemaCols.map { it.type })
    }

    @Test
    fun `listIndexes 用主键合成唯一索引且 tableDdl 不带 schema`() {
        val detail = om.readTree("""{"code":200,"data":{"name":"t","columns":[
            {"name":"a","type":"bigint","primaryKey":true},
            {"name":"b","type":"string","length":32,"primaryKey":true},
            {"name":"c","type":"double","primaryKey":false}
        ]}}""")
        val d = fixtureDialect { detail }
        val conn = mockk<Connection>(relaxed = true)
        val indexes = d.listIndexes(conn, "default", "t")
        assertEquals(1, indexes.size)
        assertEquals("PRIMARY", indexes[0].name)
        assertTrue(indexes[0].unique)
        assertEquals(listOf("a", "b"), indexes[0].columns)

        val ddl = d.tableDdl(conn, "default", "t")
        assertTrue(ddl.contains("CREATE TABLE `t`"), ddl)
        assertTrue(ddl.contains("PRIMARY KEY (`a`, `b`)"), ddl)
        assertFalse(ddl.contains("default"), ddl)
    }

    @Test
    fun `连接属性只注入 timeout 且产品名不依赖驱动元数据`() {
        assertEquals(mapOf("timeout" to "600000"), dialect.connectionTimeoutProperties(15000, 600000))
        assertEquals(emptyMap<String, String>(), dialect.connectionTimeoutProperties(15000, 0))
        assertEquals("数据中台 dpa-jdbc", dialect.databaseProductName(mockk(relaxed = true)))
        assertNull(dialect.databaseProductVersion(mockk(relaxed = true)))
    }
}
