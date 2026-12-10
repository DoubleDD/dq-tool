package com.example.dq.service

import com.example.dq.config.AppConfig
import com.example.dq.dialect.DialectFactory
import com.example.dq.dialect.MetaReadContext
import com.example.dq.model.DataSourceRequest
import com.example.dq.model.DbType
import com.example.dq.repository.DataSourceRepository
import com.example.dq.repository.Jdbc
import com.example.dq.repository.MetaCacheRepository
import com.example.dq.repository.MetaSyncRepository
import com.example.dq.repository.MetaWriteQueue
import com.example.dq.repository.ScanRepository
import com.example.dq.repository.SchemaDocRepository
import com.example.dq.repository.SchemaInit
import com.example.dq.repository.SchemaStatRepository
import com.example.dq.util.CryptoUtil
import com.example.dq.util.SqlLogConnection
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Files
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 人大金仓 KingbaseES 多库方言容器集成测试(真实 com.kingbase8.Driver + 真实 PG 协议容器 + 真实 HikariCP/H2,零 mock):
 * KingbaseES 基于 PG 内核,kingbase8 JDBC 驱动走 PG v3 协议直连真实 PostgreSQL 容器,
 * 完整走通 DbType.KINGBASE → KingbaseDialect → MetaReadCachingDialect → DataSourceService 分库连接池 →
 * MetadataService → MetaCacheRepository/MetaWriteQueue → H2 全链路。
 *
 * 覆盖现场「辽宁数字水利平台」的完整故障链与运行期自愈:
 * 1. 默认库(test/kingbase)下挂数十业务 schema + 冷启动重启(清空连接池与 defaultCatalogs)反复点开绝不污染 db_name='';
 * 2. 跨库多数据库(water_db + test)分池枚举、表查询与冷启动不污染;
 * 3. 模拟受损现场(meta_database(db_name='') 被 dbo/ebi/wish-sys 占满 + 双标记,或 V61 遗留空 DATABASE 标记),
 *    不删数据源、不跑 DELETE 迁移、不点刷新,直接访问即运行期自愈重建真库清单;
 * 4. JDBC URL 未指定库名时的维护库候选回落(kingbase/test)与冷启动不污染。
 */
@Testcontainers
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class KingbaseMultiDbContainerTest {

    companion object {
        @Container
        @JvmStatic
        val PG: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("test")
            .withUsername("kbuser")
            .withPassword("kbpass")
            .withEnv("POSTGRES_HOST_AUTH_METHOD", "md5")

        @BeforeAll
        @JvmStatic
        fun seedContainer() {
            // 在默认维护库 test 下建一批与现场同名的业务/Oracle兼容 schema 与表
            DriverManager.getConnection(PG.jdbcUrl, PG.username, PG.password).use { conn ->
                conn.createStatement().use { st ->
                    for (schema in listOf("dbo", "dbms_sql", "dbms_utility", "ebi", "wish-sys", "xxl_job", "ysdb")) {
                        val q = "\"$schema\""
                        st.execute("CREATE SCHEMA IF NOT EXISTS $q")
                        st.execute("CREATE TABLE IF NOT EXISTS $q.t_sample (id INT PRIMARY KEY, name VARCHAR(64))")
                    }
                    // 清理 PG 自带 postgres 库,使容器库布局贴近真实金仓(kingbase + test + 业务库 water_db)
                    st.execute("DROP DATABASE IF EXISTS postgres")
                    st.execute("CREATE DATABASE kingbase")
                    st.execute("CREATE DATABASE water_db")
                }
            }
            val waterUrl = PG.jdbcUrl.replace("/test", "/water_db")
            DriverManager.getConnection(waterUrl, PG.username, PG.password).use { conn ->
                conn.createStatement().use { st ->
                    st.execute("CREATE SCHEMA IF NOT EXISTS sh_hyd")
                    st.execute("CREATE TABLE IF NOT EXISTS sh_hyd.t_station (id INT PRIMARY KEY, st_name VARCHAR(64))")
                }
            }
        }
    }

    private lateinit var jdbc: Jdbc
    private lateinit var writeQueue: MetaWriteQueue
    private lateinit var metaCacheRepo: MetaCacheRepository
    private lateinit var dataSourceService: DataSourceService
    private lateinit var metadataService: MetadataService

    @BeforeEach
    fun setUp() {
        val h2 = JdbcDataSource().apply {
            setURL("jdbc:h2:mem:kb-container-${UUID.randomUUID()};DB_CLOSE_DELAY=-1")
            user = "sa"
        }
        SchemaInit.run(h2)
        jdbc = Jdbc(h2)
        writeQueue = MetaWriteQueue()
        metaCacheRepo = MetaCacheRepository(jdbc, writeQueue)
        val config = AppConfig(dataDir = Files.createTempDirectory("kb-container-test"))
        dataSourceService = DataSourceService(
            DataSourceRepository(jdbc), CryptoUtil(config), DialectFactory, config,
            SchemaStatRepository(jdbc), metaCacheRepo,
        )
        metadataService = MetadataService(
            dataSourceService, DialectFactory, ScanRepository(jdbc),
            SchemaStatRepository(jdbc), SchemaDocRepository(jdbc), metaCacheRepo,
        )
    }

    private fun kingbaseUrl(db: String?): String {
        val base = "jdbc:kingbase8://${PG.host}:${PG.firstMappedPort}"
        // kingbase8 驱动 Extended Query 协议会发金仓私有 VARCHAR OID(536871955),纯 PG 容器不认;
        // 加 preferQueryMode=simple 让驱动走标准 PG Simple Query 协议,同时顺带验证 KingbaseDialect.withDatabase 透传查询串
        return if (db.isNullOrBlank()) "$base?preferQueryMode=simple" else "$base/$db?preferQueryMode=simple"
    }

    /** 排空 MetaWriteQueue 中所有异步回填任务(MetaReadCachingDialect.submitAsync) */
    private fun drainWriteQueue() {
        writeQueue.submit { }
    }

    @Test
    fun `金仓真实驱动跨库枚举与重启冷启动无db查询绝不污染库清单`() {
        val dsId = dataSourceService.create(
            DataSourceRequest("辽宁数字水利平台", kingbaseUrl("test"), PG.username, PG.password, null, null)
        )
        assertEquals(DbType.KINGBASE, dataSourceService.get(dsId).dbType)

        // 1. 首次访问:listDatabases 查 pg_database,排除 kingbase/test 后剩 water_db
        val dbs = metadataService.listDatabases(dsId)
        assertEquals(listOf("water_db"), dbs)
        assertTrue(metadataService.listDatabases(dsId, unfiltered = true).containsAll(listOf("kingbase", "test", "water_db")))

        // 跨库按库分池访问 water_db 下的 schema 与表
        assertTrue(metadataService.listSchemas(dsId, "water_db").contains("sh_hyd"))
        assertTrue(metadataService.listTables(dsId, "water_db", "sh_hyd").any { it.name == "t_station" })

        // 2. 模拟软件重启(清空连接池与内存 defaultCatalogs,本地 H2 缓存保留)
        dataSourceService.recyclePool(dsId)

        // 验证冷启动首次 getConnection(dsId, null) 挂出的 MetaReadContext.dbName 是真实默认库 "test",而非 ""
        dataSourceService.getConnection(dsId, null).use { conn ->
            val ctx = SqlLogConnection.metaContextOf(conn) as MetaReadContext
            assertEquals("test", ctx.dbName, "金仓首次建默认池后 MetaReadContext.dbName 应为默认库 test")
        }

        // 3. 再次模拟软件重启:直接走 /databases(命中缓存不建池) → 无 db 的 /schemas 和 /schema-stats
        dataSourceService.recyclePool(dsId)
        assertEquals(listOf("water_db"), metadataService.listDatabases(dsId))
        val schemas = metadataService.listSchemas(dsId, null)
        assertTrue(schemas.containsAll(listOf("dbo", "dbms_sql", "dbms_utility", "ebi", "wish-sys", "xxl_job", "ysdb")),
            "应查出 test 库下全部业务 schema: $schemas")
        val stats = metadataService.listSchemaStats(dsId, null)
        assertTrue(stats.any { it.name == "wish-sys" && it.tableCount == 1 })

        // 排空异步回填写队列(旧 bug 就在这里把 dbo/ebi/wish-sys 写进了 meta_database db_name='')
        drainWriteQueue()

        // 4. 第三次模拟重启后再次点开数据源:库清单必须保持干净,绝不混入任何 schema 名
        dataSourceService.recyclePool(dsId)
        val dbsAfterRestart = metadataService.listDatabases(dsId)
        assertEquals(listOf("water_db"), dbsAfterRestart, "重启后库清单被 schema 名污染: $dbsAfterRestart")
        assertFalse(metaCacheRepo.isSchemaListReady(dsId, ""), "多库方言 db_name='' 绝不能存在 SCHEMA 标记")
        assertTrue(metaCacheRepo.listNames(dsId, "test").contains("wish-sys"))
    }

    @Test
    fun `模拟现场受损缓存不删库不刷新直接点开即运行期自愈恢复正常`() {
        val dsId = dataSourceService.create(
            DataSourceRequest("辽宁数字水利平台-受损", kingbaseUrl("test"), PG.username, PG.password, null, null)
        )
        // 精准复现受损用户本地 H2 里的脏数据:meta_database(db_name='') 全是 schema 名 + DATABASE/SCHEMA 双标记
        val pollutedSchemas = listOf("dbo", "dbms_sql", "dbms_utility", "ebi", "wish-sys", "xxl_job", "ysdb")
        pollutedSchemas.forEachIndexed { i, name ->
            jdbc.update("INSERT INTO meta_database(datasource_id, db_name, name, ordinal) VALUES (?,?,?,?)", dsId, "", name, i)
        }
        jdbc.update("INSERT INTO meta_cache_flag(datasource_id, db_name, schema_name, table_name, kind) VALUES (?,?,?,?,?)",
            dsId, "", "", "", "DATABASE")
        jdbc.update("INSERT INTO meta_cache_flag(datasource_id, db_name, schema_name, table_name, kind) VALUES (?,?,?,?,?)",
            dsId, "", "", "", "SCHEMA")

        // 用户升级后不删数据源、不点刷新(refresh=false),直接点击数据源:
        // 必须自动回源真库重建库清单并清除非法 SCHEMA 标记,不再拿 ebi/dbo/wish-sys 去建连接池报错
        val dbs = metadataService.listDatabases(dsId)
        assertEquals(listOf("water_db"), dbs)
        assertFalse(metaCacheRepo.isSchemaListReady(dsId, ""))
        assertTrue(metaCacheRepo.isDatabaseListReady(dsId))

        // 按自愈后的真库名继续浏览 schema 与表,全程无 FATAL: database does not exist
        for (db in dbs) {
            val schemas = metadataService.listSchemas(dsId, db)
            assertTrue(schemas.contains("sh_hyd"))
        }

        // 同样验证 V61 遗留空 DATABASE 标记(无行、无 SCHEMA 标记、残留 DATABASE 标记)也能直接自愈
        val dsOrphan = dataSourceService.create(
            DataSourceRequest("金仓-V61遗留空标记", kingbaseUrl("test"), PG.username, PG.password, null, null)
        )
        jdbc.update("INSERT INTO meta_cache_flag(datasource_id, db_name, schema_name, table_name, kind) VALUES (?,?,?,?,?)",
            dsOrphan, "", "", "", "DATABASE")
        assertEquals(listOf("water_db"), metadataService.listDatabases(dsOrphan))
    }

    @Test
    fun `金仓URL未指定库名时维护库回落与冷启动查询不污染库清单`() {
        // URL 不带 /db:驱动默认按用户名 kbuser 连库会失败,KingbaseDialect.connectionUrlCandidates 应回落到 kingbase/test
        val dsId = dataSourceService.create(
            DataSourceRequest("金仓-无默认库URL", kingbaseUrl(null), PG.username, PG.password, null, null)
        )

        val dbs = metadataService.listDatabases(dsId)
        assertEquals(listOf("water_db"), dbs)

        // 冷启动后无 db 查 schema:回落连上 kingbase 维护库,MetaReadContext 拿到真实库名,不污染 db_name=''
        dataSourceService.recyclePool(dsId)
        metadataService.listSchemas(dsId, null)
        drainWriteQueue()

        assertEquals(listOf("water_db"), metadataService.listDatabases(dsId))
        assertFalse(metaCacheRepo.isSchemaListReady(dsId, ""))
    }

    @Test
    fun `金仓执行页面刷新及元数据同步中途失败后重启再点开均不污染库清单`() {
        val dsId = dataSourceService.create(
            DataSourceRequest("辽宁数字水利平台-刷新", kingbaseUrl("test"), PG.username, PG.password, null, null)
        )
        // 1. 走库列表页「刷新」完整链路(refresh=true):databases → 逐库 schemas/schema-stats/tables/schema-columns
        val refreshedDbs = metadataService.listDatabases(dsId, refresh = true)
        assertEquals(listOf("water_db"), refreshedDbs)
        for (db in refreshedDbs) {
            val schemas = metadataService.listSchemas(dsId, db, refresh = true)
            assertTrue(schemas.contains("sh_hyd"))
            assertTrue(metadataService.listSchemaStats(dsId, db, refresh = true).any { it.name == "sh_hyd" && it.tableCount == 1 })
            assertTrue(metadataService.listTables(dsId, db, "sh_hyd", refresh = true).any { it.name == "t_station" })
            assertTrue(metadataService.listSchemaColumns(dsId, db, "sh_hyd", refresh = true).any { it.table == "t_station" })
        }

        // 2. 再跑一次整数据源 MetaSyncService(在 PG 容器上会在 kingbase8 驱动内置 getColumns 处中途失败,顺带验证同步中断不污染库清单)
        val metaSyncService = MetaSyncService(MetaSyncRepository(jdbc), metadataService, dataSourceService, DialectFactory)
        val jobId = metaSyncService.submit(listOf(dsId))
        val deadline = System.currentTimeMillis() + 30_000
        var detail = metaSyncService.detail(jobId)
        while (detail.job.status in setOf("PENDING", "RUNNING")) {
            assertTrue(System.currentTimeMillis() < deadline, "元数据同步超时: ${detail.job.status}")
            Thread.sleep(50)
            detail = metaSyncService.detail(jobId)
        }

        // 3. 模拟重启软件后再次点开数据源(含冷启动无 db 查询)
        dataSourceService.recyclePool(dsId)
        assertEquals(listOf("water_db"), metadataService.listDatabases(dsId))
        assertTrue(metadataService.listSchemas(dsId, "water_db").contains("sh_hyd"))
        assertTrue(metadataService.listSchemas(dsId, null).contains("wish-sys"))
        drainWriteQueue()

        // 4. 再次重启复查:库清单缓存绝不被任何 schema 名覆盖
        dataSourceService.recyclePool(dsId)
        assertEquals(listOf("water_db"), metadataService.listDatabases(dsId))
        assertFalse(metaCacheRepo.isSchemaListReady(dsId, ""))
    }
}
