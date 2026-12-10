package com.example.dq.service

import com.example.dq.dialect.DialectFactory
import com.example.dq.dialect.MetaReadContext
import com.example.dq.model.DataSourceConfig
import com.example.dq.model.DbType
import com.example.dq.repository.Jdbc
import com.example.dq.repository.MetaCacheRepository
import com.example.dq.repository.MetaWriteQueue
import com.example.dq.repository.ScanRepository
import com.example.dq.repository.SchemaDocRepository
import com.example.dq.repository.SchemaInit
import com.example.dq.repository.SchemaStatRepository
import com.example.dq.util.SqlLogConnection
import io.mockk.every
import io.mockk.mockk
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * 多库方言(Kingbase/SQLServer)库清单缓存污染与运行期自愈的对抗性集成回归:
 * 串起真实 MetadataService + MetaCacheRepository + MetaWriteQueue + DialectFactory(含 MetaReadCachingDialect)
 * + SqlLogConnection(含 MetaReadContext),覆盖非正常路径:
 * 1. 冷启动(defaultCatalogs 为空)且仅含系统库(过滤后 /databases 返回 [])时回落无 db 的 /schemas 与 /schema-stats;
 * 2. 驱动 conn.catalog 返回 null/空串导致 resolveDatabase 始终落空;
 * 3. 存量脏缓存(被 schema 名覆盖 + 双标记)与 V61 遗留空 DATABASE 标记在运行期自动回源重建并原子清掉非法标记;
 * 4. 存量脏缓存处于断网状态时绝不把脏 schema 名当库名返出,而是降级走本地沉淀推导;
 * 5. 单库方言(MySQL)在 db_name='' 下同时带 DATABASE/SCHEMA 标记或空列表缓存时完全不受自愈逻辑误伤。
 */
class MultiDbMetaCachePollutionTest {

    private fun newH2(tag: String): JdbcDataSource = JdbcDataSource().apply {
        setURL("jdbc:h2:mem:${tag}_${UUID.randomUUID()};DB_CLOSE_DELAY=-1")
        user = "sa"
    }

    /** 构造返回指定单列字符串列表的模拟 ResultSet */
    private fun stringRs(values: List<String>): ResultSet {
        var idx = -1
        return mockk(relaxed = true) {
            every { next() } answers { ++idx < values.size }
            every { getString(1) } answers { values[idx] }
        }
    }

    /** 构造模拟 Kingbase 连接:按查询 SQL 返回可控的 pg_database / schemata / 统计结果 */
    private fun fakeKingbaseConn(
        databases: List<String>,
        schemas: List<String>,
        dbQueries: AtomicInteger = AtomicInteger(),
        metaCtx: MetaReadContext? = null,
    ): Connection {
        val stmt = mockk<Statement>(relaxed = true) {
            every { executeQuery(any()) } answers {
                val sql = firstArg<String>()
                when {
                    sql.contains("pg_database") -> {
                        dbQueries.incrementAndGet()
                        stringRs(databases)
                    }
                    sql.contains("information_schema.schemata") -> stringRs(schemas)
                    else -> mockk(relaxed = true) { every { next() } returns false }
                }
            }
        }
        val raw = mockk<Connection>(relaxed = true) {
            every { createStatement() } returns stmt
        }
        return if (metaCtx != null) SqlLogConnection.wrap(raw, metaCtx) else raw
    }

    /** 提交一条同步空操作到同一写队列,排空所有先前的异步回填(submitAsync) */
    private fun drainWriteQueue(queue: MetaWriteQueue) {
        queue.submit { }
    }

    @Test
    fun `冷启动系统库过滤返回空后回落无db查询schema与概览绝不污染库清单`() {
        val h2 = newH2("kb_cold_start")
        SchemaInit.run(h2)
        val jdbc = Jdbc(h2)
        val queue = MetaWriteQueue()
        val metaCache = MetaCacheRepository(jdbc, queue)
        val dsId = 10L

        // 模拟重启前已缓存真实库清单(仅含金仓默认维护库,白名单为空时全部被 systemSchemas 过滤 → 前端拿到 [])
        metaCache.replaceDatabases(dsId, listOf("kingbase", "security", "test"))

        val dsConfig = DataSourceConfig().apply {
            id = dsId
            name = "辽宁数字水利平台"
            dbType = DbType.KINGBASE
            jdbcUrl = "jdbc:kingbase8://10.0.0.1:54321/test"
        }
        // 模拟重启后冷启动:首次建默认池时 resolveDatabase 初始为 null,建池后才解析出 "test"
        var defaultCatalog: String? = null
        val dsService = mockk<DataSourceService>(relaxed = true) {
            every { get(dsId) } returns dsConfig
            every { resolveDatabase(dsId, any()) } answers {
                val arg = secondArg<String?>()
                if (!arg.isNullOrBlank()) arg else defaultCatalog
            }
            every { getConnection(dsId, any()) } answers {
                val arg = secondArg<String?>()
                // 故意模拟最坏情况:哪怕连接上下文带了空 dbName(""),防线也必须拦住不污染 db_name=''
                val ctx = MetaReadContext(dsId, arg ?: "", metaCache)
                defaultCatalog = "test"
                fakeKingbaseConn(
                    databases = listOf("kingbase", "security", "test"),
                    schemas = listOf("dbo", "dbms_sql", "dbms_utility", "ebi", "wish-sys", "xxl_job"),
                    metaCtx = ctx,
                )
            }
        }
        val metadata = MetadataService(
            dsService, DialectFactory, ScanRepository(jdbc),
            SchemaStatRepository(jdbc), SchemaDocRepository(jdbc), metaCache,
        )

        // 1. 重启后点击数据源:/databases 命中缓存,过滤后返回 [](不建池,defaultCatalog 仍为 null)
        assertEquals(emptyList<String>(), metadata.listDatabases(dsId))
        assertEquals(null, defaultCatalog)

        // 2. 前端见 databases=[] 走 else 分支,调无 db 的 /schemas 和 /schema-stats
        val schemas = metadata.listSchemas(dsId, null)
        assertEquals(listOf("dbo", "dbms_sql", "dbms_utility", "ebi", "wish-sys", "xxl_job"), schemas)
        val stats = metadata.listSchemaStats(dsId, null)
        assertEquals(schemas, stats.map { it.name })

        // 排空异步写队列(旧 bug 中 MetaReadCachingDialect 的 submitAsync 就在这里把 schema 名写进 db_name='')
        drainWriteQueue(queue)

        // 3. 再次点击数据源:/databases 绝不能读出 schema 名,必须仍保持真实库清单
        assertEquals(listOf("kingbase", "security", "test"), metadata.listDatabases(dsId, unfiltered = true))
        assertEquals(emptyList<String>(), metadata.listDatabases(dsId, unfiltered = false))
        assertFalse(metaCache.isSchemaListReady(dsId, ""), "多库方言 db_name='' 绝不能出现 SCHEMA 标记")
        // 真实默认库 test 的 schema 缓存应已落盘
        assertEquals(schemas, metaCache.listNames(dsId, "test"))
    }

    @Test
    fun `驱动catalog始终为空时无db查询schema与概览仍正常返回且绝不污染或误读库清单`() {
        val h2 = newH2("kb_null_catalog")
        SchemaInit.run(h2)
        val jdbc = Jdbc(h2)
        val queue = MetaWriteQueue()
        val metaCache = MetaCacheRepository(jdbc, queue)
        val dsId = 20L
        metaCache.replaceDatabases(dsId, listOf("kingbase", "biz_db"))

        val dsConfig = DataSourceConfig().apply {
            id = dsId
            name = "无catalog金仓"
            dbType = DbType.KINGBASE
            jdbcUrl = "jdbc:kingbase8://10.0.0.1:54321/biz_db"
        }
        val dsService = mockk<DataSourceService>(relaxed = true) {
            every { get(dsId) } returns dsConfig
            // 极端异常:conn.catalog 始终为 null,resolveDatabase 永远返回 null
            every { resolveDatabase(dsId, null) } returns null
            every { getConnection(dsId, null) } answers {
                fakeKingbaseConn(
                    databases = listOf("kingbase", "biz_db"),
                    schemas = listOf("dbo", "ebi"),
                    metaCtx = MetaReadContext(dsId, "", metaCache),
                )
            }
        }
        val metadata = MetadataService(
            dsService, DialectFactory, ScanRepository(jdbc),
            SchemaStatRepository(jdbc), SchemaDocRepository(jdbc), metaCache,
        )

        // 即使 resolveDatabase 一直为空,listSchemas/listSchemaStats 仍正常返回数据,且不污染 db_name=''
        assertEquals(listOf("dbo", "ebi"), metadata.listSchemas(dsId, null))
        assertEquals(listOf("dbo", "ebi"), metadata.listSchemaStats(dsId, null).map { it.name })
        drainWriteQueue(queue)

        assertEquals(listOf("kingbase", "biz_db"), metaCache.listNames(dsId, ""))
        assertFalse(metaCache.isSchemaListReady(dsId, ""))

        // 即使强行写入一个非法的 db_name='' SCHEMA 标记,多库方言的 listSchemas(null) 也不应误读 db_name='' 里的库名当 schema
        jdbc.update(
            "INSERT INTO meta_cache_flag(datasource_id, db_name, schema_name, table_name, kind) VALUES (?,?,?,?,?)",
            dsId, "", "", "", "SCHEMA"
        )
        assertEquals(listOf("dbo", "ebi"), metadata.listSchemas(dsId, null))
    }

    @Test
    fun `存量脏缓存与V61遗留空DATABASE标记在运行期自动回源重建且原子清除非法标记`() {
        val h2 = newH2("kb_runtime_heal")
        SchemaInit.run(h2)
        val jdbc = Jdbc(h2)
        val queue = MetaWriteQueue()
        val metaCache = MetaCacheRepository(jdbc, queue)

        // 场景 A:被 schema 名污染的 KINGBASE(不跑任何 DELETE 迁移,直接模拟用户原样打开)
        val dsPolluted = 30L
        jdbc.update("INSERT INTO meta_database(datasource_id, db_name, name, ordinal) VALUES (?,?,?,?)", dsPolluted, "", "ebi", 0)
        jdbc.update("INSERT INTO meta_database(datasource_id, db_name, name, ordinal) VALUES (?,?,?,?)", dsPolluted, "", "wish-sys", 1)
        jdbc.update("INSERT INTO meta_database(datasource_id, db_name, name, ordinal) VALUES (?,?,?,?)", dsPolluted, "water_db", "ebi", 0)
        jdbc.update("INSERT INTO meta_cache_flag(datasource_id, db_name, schema_name, table_name, kind) VALUES (?,?,?,?,?)",
            dsPolluted, "", "", "", "DATABASE")
        jdbc.update("INSERT INTO meta_cache_flag(datasource_id, db_name, schema_name, table_name, kind) VALUES (?,?,?,?,?)",
            dsPolluted, "", "", "", "SCHEMA")
        jdbc.update("INSERT INTO meta_cache_flag(datasource_id, db_name, schema_name, table_name, kind) VALUES (?,?,?,?,?)",
            dsPolluted, "water_db", "", "", "SCHEMA")

        // 场景 B:V61 清理后遗留空 DATABASE 标记的 KINGBASE(db_name='' 无行、无 SCHEMA 标记、残留 DATABASE 标记)
        val dsOrphan = 31L
        jdbc.update("INSERT INTO meta_cache_flag(datasource_id, db_name, schema_name, table_name, kind) VALUES (?,?,?,?,?)",
            dsOrphan, "", "", "", "DATABASE")

        val queriesA = AtomicInteger(0)
        val queriesB = AtomicInteger(0)
        val dsService = mockk<DataSourceService>(relaxed = true) {
            every { get(dsPolluted) } returns DataSourceConfig().apply {
                id = dsPolluted; name = "辽宁数字水利平台"; dbType = DbType.KINGBASE
                jdbcUrl = "jdbc:kingbase8://10.0.0.1:54321/water_db"
            }
            every { get(dsOrphan) } returns DataSourceConfig().apply {
                id = dsOrphan; name = "遗留空标记金仓"; dbType = DbType.KINGBASE
                jdbcUrl = "jdbc:kingbase8://10.0.0.1:54321/biz_db"
            }
            every { getConnection(dsPolluted) } answers {
                fakeKingbaseConn(listOf("kingbase", "water_db"), listOf("ebi"), queriesA, MetaReadContext(dsPolluted, "water_db", metaCache))
            }
            every { getConnection(dsOrphan) } answers {
                fakeKingbaseConn(listOf("kingbase", "biz_db"), listOf("public"), queriesB, MetaReadContext(dsOrphan, "biz_db", metaCache))
            }
        }
        val metadata = MetadataService(
            dsService, DialectFactory, ScanRepository(jdbc),
            SchemaStatRepository(jdbc), SchemaDocRepository(jdbc), metaCache,
        )

        // 场景 A:不点刷新(refresh=false)直接访问 → 自动识别污染、回源重建真库清单并原子清除非法 SCHEMA 标记
        assertEquals(listOf("water_db"), metadata.listDatabases(dsPolluted))
        assertEquals(1, queriesA.get())
        assertTrue(metaCache.isDatabaseListReady(dsPolluted))
        assertFalse(metaCache.isSchemaListReady(dsPolluted, ""), "自愈重建后必须同步清掉 db_name='' 的非法 SCHEMA 标记")
        // 真实库 water_db 下原有 schema 缓存完好保留
        assertEquals(listOf("ebi"), metaCache.listNames(dsPolluted, "water_db"))
        assertTrue(metaCache.isSchemaListReady(dsPolluted, "water_db"))
        // 第二次直接命中健康缓存,不再回源
        assertEquals(listOf("water_db"), metadata.listDatabases(dsPolluted))
        assertEquals(1, queriesA.get())

        // 场景 B:V61 遗留空 DATABASE 标记 → 自动回源重建 biz_db,第二次命中缓存
        assertEquals(listOf("biz_db"), metadata.listDatabases(dsOrphan))
        assertEquals(1, queriesB.get())
        assertEquals(listOf("biz_db"), metadata.listDatabases(dsOrphan))
        assertEquals(1, queriesB.get())
    }

    @Test
    fun `污染缓存遇到断网时绝不返回脏schema名而是降级到本地沉淀推导`() {
        val h2 = newH2("kb_polluted_offline")
        SchemaInit.run(h2)
        val jdbc = Jdbc(h2)
        val metaCache = MetaCacheRepository(jdbc)
        val statRepo = SchemaStatRepository(jdbc)
        val dsId = 40L

        // db_name='' 被脏 schema 名占着,但 meta_table 里沉淀过真实库 water_db
        jdbc.update("INSERT INTO meta_database(datasource_id, db_name, name, ordinal) VALUES (?,?,?,?)", dsId, "", "ebi", 0)
        jdbc.update("INSERT INTO meta_database(datasource_id, db_name, name, ordinal) VALUES (?,?,?,?)", dsId, "", "wish-sys", 1)
        jdbc.update("INSERT INTO meta_cache_flag(datasource_id, db_name, schema_name, table_name, kind) VALUES (?,?,?,?,?)",
            dsId, "", "", "", "DATABASE")
        jdbc.update("INSERT INTO meta_cache_flag(datasource_id, db_name, schema_name, table_name, kind) VALUES (?,?,?,?,?)",
            dsId, "", "", "", "SCHEMA")
        metaCache.replaceTables(dsId, "water_db", "ebi", listOf(MetaCacheRepository.CachedTable("t1", null, null, 10L, 100L)))

        val dsService = mockk<DataSourceService>(relaxed = true) {
            every { get(dsId) } returns DataSourceConfig().apply {
                id = dsId; name = "断网污染金仓"; dbType = DbType.KINGBASE
                jdbcUrl = "jdbc:kingbase8://10.0.0.1:54321/water_db"
            }
            every { getConnection(dsId) } throws SQLException("Connection refused", "08001", ConnectException("Connection refused"))
        }
        val metadata = MetadataService(
            dsService, DialectFactory, ScanRepository(jdbc),
            statRepo, SchemaDocRepository(jdbc), metaCache,
        )

        // 断网时绝不能把脏缓存里的 ebi/wish-sys 当库名返出,而应降级推导本地沉淀的 water_db
        assertEquals(listOf("water_db"), metadata.listDatabases(dsId))
        assertTrue(metadata.consumeCacheFallback())
    }

    @Test
    fun `单库方言db_name空串带SCHEMA标记或空缓存不触发多库自愈误伤`() {
        val h2 = newH2("mysql_not_affected")
        SchemaInit.run(h2)
        val jdbc = Jdbc(h2)
        val metaCache = MetaCacheRepository(jdbc)
        val dsId = 50L
        // 单库方言合法形态:db_name='' 同时带 DATABASE 与 SCHEMA 标记
        metaCache.replaceDatabases(dsId, listOf("app_db"))
        metaCache.replaceSchemas(dsId, "", listOf("app_db"))

        val dsService = mockk<DataSourceService>(relaxed = true) {
            every { get(dsId) } returns DataSourceConfig().apply {
                id = dsId; name = "MySQL单库"; dbType = DbType.MYSQL
                jdbcUrl = "jdbc:mysql://10.0.0.1:3306/app_db"
            }
            // 若误触发回源会直接抛错
            every { getConnection(dsId) } throws AssertionError("单库方言合法缓存不应被误判为脏缓存回源")
        }
        val metadata = MetadataService(
            dsService, DialectFactory, ScanRepository(jdbc),
            SchemaStatRepository(jdbc), SchemaDocRepository(jdbc), metaCache,
        )

        assertEquals(listOf("app_db"), metadata.listDatabases(dsId))
    }
}
