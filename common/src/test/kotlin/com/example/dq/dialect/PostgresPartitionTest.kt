package com.example.dq.dialect

import com.example.dq.model.Range
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.sql.DriverManager

/** PG 系声明式分区:只暴露主表,统计递归汇总子分区,主表采样退化为子查询 LIMIT */
@Testcontainers
class PostgresPartitionTest {

    companion object {
        @Container
        @JvmField
        val PG: PostgreSQLContainer<*> = PostgreSQLContainer<Nothing>("postgres:16-alpine")
            .withDatabaseName("dqtest")
    }

    private val dialect = PostgresDialect()
    private lateinit var schema: String
    private lateinit var partSchema: String

    @BeforeEach
    fun setUp() {
        val suffix = System.nanoTime()
        schema = "dq_part_$suffix"
        partSchema = "dq_part_child_$suffix"
        DriverManager.getConnection(PG.jdbcUrl, PG.username, PG.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE SCHEMA $schema")
                st.execute("CREATE SCHEMA $partSchema")
                st.execute("CREATE TABLE $schema.events (" +
                    "id BIGINT NOT NULL, created_at DATE NOT NULL, name VARCHAR(20), " +
                    "CONSTRAINT events_pkey PRIMARY KEY (id, created_at)) PARTITION BY RANGE (created_at)")
                // 覆盖索引含 INCLUDE 非键列:验证 listIndexes 不会把 name 当成唯一索引键列
                st.execute("CREATE UNIQUE INDEX uk_events_id_date_inc ON $schema.events (id, created_at) INCLUDE (name)")
                // 跨 schema 子分区 + 多级子分区
                st.execute("CREATE TABLE $partSchema.events_2024 PARTITION OF $schema.events " +
                    "FOR VALUES FROM ('2024-01-01') TO ('2025-01-01')")
                st.execute("CREATE TABLE $schema.events_2025 PARTITION OF $schema.events " +
                    "FOR VALUES FROM ('2025-01-01') TO ('2026-01-01') PARTITION BY RANGE (created_at)")
                st.execute("CREATE TABLE $schema.events_2025_01 PARTITION OF $schema.events_2025 " +
                    "FOR VALUES FROM ('2025-01-01') TO ('2025-02-01')")
                st.execute("CREATE TABLE $schema.events_2025_rest PARTITION OF $schema.events_2025 " +
                    "FOR VALUES FROM ('2025-02-01') TO ('2026-01-01')")
                st.execute("INSERT INTO $schema.events VALUES " +
                    "(1, '2024-05-01', 'a'), (2, '2025-01-10', 'b'), (3, '2025-03-01', NULL)")
                // 未挂任何子分区的空分区主表:估算行数与体积应兜底为 0 而非 null
                st.execute("CREATE TABLE $schema.empty_part (id BIGINT, dt DATE) PARTITION BY RANGE (dt)")
                st.execute("CREATE TABLE $schema.plain (id INT PRIMARY KEY, note VARCHAR(10))")
                st.execute("INSERT INTO $schema.plain VALUES (1, 'p')")
                st.execute("COMMENT ON TABLE $schema.events IS '事件主表'")
                st.execute("COMMENT ON COLUMN $schema.events.name IS '名称'")
                // 先强制刷出会话本地待上报的插入计数,再 ANALYZE 覆盖为精确采样值(否则连接关闭补刷会叠加翻倍)
                st.execute("SELECT pg_stat_force_next_flush()")
            }
        }
        DriverManager.getConnection(PG.jdbcUrl, PG.username, PG.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("ANALYZE $partSchema.events_2024")
                st.execute("ANALYZE $schema.events_2025_01")
                st.execute("ANALYZE $schema.events_2025_rest")
                st.execute("ANALYZE $schema.plain")
            }
        }
    }

    @Test
    fun `表清单只含主表且行数体积字段索引口径一致`() {
        DriverManager.getConnection(PG.jdbcUrl, PG.username, PG.password).use { conn ->
            val tables = dialect.listTables(conn, schema)
            val byName = tables.associateBy { it.name }
            assertEquals(setOf("events", "empty_part", "plain"), byName.keys)
            assertEquals(3L, byName["events"]!!.estRows)
            assertTrue(byName["events"]!!.sizeBytes!! > 0)
            assertEquals("事件主表", byName["events"]!!.comment)
            assertEquals(0L, byName["empty_part"]!!.estRows)
            assertEquals(0L, byName["empty_part"]!!.sizeBytes)
            assertEquals(1L, byName["plain"]!!.estRows)
            // 仅存放子分区的 schema 不暴露任何表
            assertTrue(dialect.listTables(conn, partSchema).isEmpty())

            val filtered = dialect.listTables(conn, schema, listOf("events"))
            assertEquals(listOf("events"), filtered.map { it.name })
            assertEquals(3L, filtered.single().estRows)
            assertEquals(3, dialect.countTablesBySchema(conn)[schema])
            assertEquals(null, dialect.countTablesBySchema(conn)[partSchema])
            assertEquals(tables.sumOf { it.sizeBytes ?: 0L }, dialect.sumSizeBySchema(conn)[schema])

            val schemaColumns = dialect.listSchemaColumns(conn, schema)
            assertEquals(setOf("events", "empty_part", "plain"), schemaColumns.map { it.table }.toSet())
            assertFalse(schemaColumns.any { it.table.contains("2024") || it.table.contains("2025") })
            val eventColumns = dialect.listSchemaColumns(conn, schema, "events")
            assertEquals(listOf("id", "created_at", "name"), eventColumns.map { it.name })
            assertEquals("名称", eventColumns.single { it.name == "name" }.comment)
            assertEquals(7L, dialect.countColumns(conn, schema))

            val columns = dialect.listColumns(conn, schema, "events").associateBy { it.name }
            assertTrue(columns["id"]!!.primaryKey)
            assertEquals(1, columns["id"]!!.pkSeq)
            assertTrue(columns["created_at"]!!.primaryKey)
            assertEquals(2, columns["created_at"]!!.pkSeq)
            assertFalse(columns["name"]!!.uniqueIndexFirst)
            val indexes = dialect.listIndexes(conn, schema, "events")
            assertTrue(indexes.any { it.name == "events_pkey" && it.unique &&
                it.columns == listOf("id", "created_at") }, "分区主表主键索引缺失或列序错误: $indexes")
            assertTrue(indexes.any { it.name == "uk_events_id_date_inc" && it.unique &&
                it.columns == listOf("id", "created_at") }, "覆盖索引应排除 INCLUDE 非键列: $indexes")
        }
    }

    @Test
    fun `分区主表采样使用可执行的子查询LIMIT并保留分段谓词`() {
        DriverManager.getConnection(PG.jdbcUrl, PG.username, PG.password).use { conn ->
            val columns = dialect.listColumns(conn, schema, "events")
            val sampled = dialect.buildColumnStatsSql(conn, schema, "events", columns,
                null, null, emptyList(), true, 2L, 3L)
            assertFalse(sampled.contains("TABLESAMPLE"))
            assertTrue(sampled.contains("LIMIT 2"))
            conn.createStatement().use { st ->
                st.executeQuery(sampled).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(2L, rs.getLong(1))
                }
            }

            val key = columns.single { it.name == "created_at" }
            val range = Range("2025-01-01", "2026-01-01", false)
            val ranged = dialect.buildColumnStatsSql(conn, schema, "events", columns,
                range, key, emptyList(), true, 1L, 3L)
            assertTrue(ranged.contains("FROM (SELECT * FROM \"$schema\".\"events\" WHERE"))
            assertTrue(ranged.contains("\"created_at\" >= '2025-01-01'"))
            assertTrue(ranged.contains("LIMIT 1) AS dq_sample"))
            conn.createStatement().use { st ->
                st.executeQuery(ranged).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1L, rs.getLong(1))
                }
            }

            val plain = dialect.buildColumnStatsSql(conn, schema, "plain",
                dialect.listColumns(conn, schema, "plain"), null, null, emptyList(), true, 1L, 1L)
            assertTrue(plain.contains("TABLESAMPLE SYSTEM"))
            conn.createStatement().use { st ->
                st.executeQuery(plain).use { rs ->
                    assertTrue(rs.next())
                    assertNotNull(rs.getLong(1))
                }
            }
        }
    }
}
