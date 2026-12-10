package com.example.dq.scan

import com.example.dq.config.AppConfig
import com.example.dq.config.ScanConfig
import com.example.dq.dialect.DialectFactory
import com.example.dq.dialect.MetaReadContext
import com.example.dq.model.DataSourceRequest
import com.example.dq.model.NullRule
import com.example.dq.model.ScanColumnView
import com.example.dq.model.ScanJobView
import com.example.dq.model.ScanRequest
import com.example.dq.model.ScanStatus
import com.example.dq.repository.DataSourceRepository
import com.example.dq.repository.Jdbc
import com.example.dq.repository.MetaCacheRepository
import com.example.dq.repository.ScanRepository
import com.example.dq.repository.SchemaDocRepository
import com.example.dq.repository.SchemaInit
import com.example.dq.repository.SchemaStatRepository
import com.example.dq.repository.SystemSettingsRepository
import com.example.dq.repository.TableDocRepository
import com.example.dq.repository.TagRepository
import com.example.dq.repository.AiConfigRepository
import com.example.dq.service.AiConfigService
import com.example.dq.service.AiService
import com.example.dq.service.AutoTagService
import com.example.dq.service.DataSourceService
import com.example.dq.service.ExportService
import com.example.dq.service.MetadataService
import com.example.dq.service.ScanDocService
import com.example.dq.service.ScanService
import com.example.dq.service.SystemSettingsService
import com.example.dq.service.TableDocService
import com.example.dq.service.TagService
import com.example.dq.util.CryptoUtil
import com.example.dq.util.SqlLogConnection
import org.h2.jdbcx.JdbcDataSource
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.Test
import org.testcontainers.containers.MSSQLServerContainer
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.sql.DriverManager

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue

/**
 * 端到端:Testcontainers 起真实 MySQL/PG,走完整扫描流程(并发分段 + 空值规则 + 导出)。
 * 验证"分段累加 == 精确值"在真实数据库上成立。
 * 去 Spring 后改为手动构造:H2 内存库 + SchemaInit + 手动组装服务(对应原 dq.scan.workers=4 / chunks-per-table=10)。
 */
@Testcontainers
class ScanFlowTest {

    companion object {
        @Container
        @JvmField
        val MYSQL: MySQLContainer<*> = MySQLContainer<Nothing>("mysql:8.0")
            .withDatabaseName("dqtest")

        @Container
        @JvmField
        val PG: PostgreSQLContainer<*> = PostgreSQLContainer<Nothing>("postgres:15")
            .withDatabaseName("dqtest")

        @Container
        @JvmField
        val MSSQL: MSSQLServerContainer<*> = MSSQLServerContainer<Nothing>(
            "mcr.microsoft.com/mssql/server:2019-CU18-ubuntu-20.04")

        private const val ROWS = 2000
    }

    private val config = AppConfig(
        dataDir = Files.createTempDirectory("dq-it"),
        scan = ScanConfig(workers = 4, chunksPerTable = 10))

    private val dataSourceService: DataSourceService
    private val scanService: ScanService
    private val exportService: ExportService
    private val metadataService: MetadataService
    private val metaCacheRepo: MetaCacheRepository
    private val tableDocRepo: TableDocRepository
    private val scanRepo: ScanRepository

    init {
        val ds = JdbcDataSource()
        ds.setURL("jdbc:h2:mem:dqit;DB_CLOSE_DELAY=-1")
        SchemaInit.run(ds)
        val jdbc = Jdbc(ds)
        val scanRepo = ScanRepository(jdbc)
        this.scanRepo = scanRepo
        val dsRepo = DataSourceRepository(jdbc)
        val schemaStatRepo = SchemaStatRepository(jdbc)
        metaCacheRepo = MetaCacheRepository(jdbc)
        tableDocRepo = TableDocRepository(jdbc)
        val crypto = CryptoUtil(config)
        val dialectFactory = DialectFactory
        dataSourceService = DataSourceService(dsRepo, crypto, dialectFactory, config, schemaStatRepo, metaCacheRepo)
        val executor = ScanExecutor(config)
        val tagRepo = TagRepository(jdbc)
        val aiTracker = ScanAiTracker(scanRepo)
        val autoTagService = AutoTagService(
            AiConfigService(AiConfigRepository(jdbc), crypto, config, AiService()), AiService(),
            TagService(tagRepo, dsRepo), tagRepo, scanRepo, TableDocRepository(jdbc),
            dataSourceService, dialectFactory, aiTracker)
        val aiConfigService = AiConfigService(AiConfigRepository(jdbc), crypto, config, AiService())
        metadataService = MetadataService(dataSourceService, dialectFactory, scanRepo, schemaStatRepo, SchemaDocRepository(jdbc),
            metaCacheRepo)
        val tableDocService = TableDocService(tableDocRepo, aiConfigService, AiService(), metadataService)
        val scanDocService = ScanDocService(aiConfigService, scanRepo, tableDocRepo, tableDocService, aiTracker)
        val systemSettingsService = SystemSettingsService(SystemSettingsRepository(jdbc), config)
        val chunkRunner = ChunkRunner(scanRepo, dataSourceService, dialectFactory, systemSettingsService, executor,
            TagService(tagRepo, dsRepo), autoTagService, scanDocService, aiTracker)
        scanService = ScanService(scanRepo, dsRepo, schemaStatRepo, metaCacheRepo, dataSourceService,
            dialectFactory, systemSettingsService, executor, chunkRunner, autoTagService, scanDocService, aiTracker)
        exportService = ExportService(scanService, tableDocRepo)
    }

    @Test
    fun `mysql全流程`() {
        seed(MYSQL.jdbcUrl, MYSQL.username, MYSQL.password, "mysql")
        val dsId = dataSourceService.create(DataSourceRequest(
            "it-mysql", MYSQL.jdbcUrl, MYSQL.username, MYSQL.password, null, null))

        // 未扫描的表也可查字段元数据(表列表点击表名直达的结构明细)
        val metas = metadataService.listTableColumns(dsId, null, "dqtest", "users")
            .associateBy { it.name }
        assertEquals(4, metas.size)
        assertTrue(metas["id"]!!.primaryKey)
        assertEquals("姓名", metas["name"]!!.comment)
        assertTrue(metas["name"]!!.isCharacter())

        // 未扫描的表也可查索引结构(主键索引 + 复合非唯一索引,列按顺序)
        val indexes = metadataService.listTableIndexes(dsId, null, "dqtest", "users")
        assertTrue(indexes.any { it.name == "PRIMARY" && it.unique && it.columns == listOf("id") },
            "主键索引缺失: " + indexes)
        assertTrue(indexes.any { it.name == "idx_status_remark" && !it.unique && it.columns == listOf("status", "remark") },
            "复合索引缺失或列序错误: " + indexes)

        // 首次访问已落本地缓存:字段/索引缓存就绪,再次查询不连业务库(命中缓存)
        assertTrue(metaCacheRepo.isColumnCacheReady(dsId, "", "dqtest", "users"))
        assertTrue(metaCacheRepo.isIndexCacheReady(dsId, "", "dqtest", "users"))
        val cachedMetas = metadataService.listTableColumns(dsId, null, "dqtest", "users")
        assertEquals(metas.keys.toList(), cachedMetas.map { it.name })

        // 首次访问库列表:从业务库元数据拉取表数量/占用空间并落缓存(覆盖方言聚合 SQL)
        val before = metadataService.listSchemaStats(dsId, null)
            .first { it.name == "dqtest" }
        assertEquals(1, before.tableCount)
        assertNotNull(before.sizeBytes)
        assertTrue(before.sizeBytes!! > 0)

        val jobId = scanService.createScan(ScanRequest(dsId, "dqtest", null, null, true,
            listOf(NullRule("status", listOf("0", "-1")),
                NullRule("remark", listOf("N/A"))), null))

        val job = awaitDone(jobId)
        assertEquals(ScanStatus.DONE, job.status) { "任务失败: " + job.error }
        assertEquals(100.0, job.progressPercent, 0.01)

        val users = job.tables!!.first { it.tableName == "users" }
        assertEquals(ScanStatus.DONE, users.status)
        assertEquals(ROWS.toLong(), users.totalRows)
        assertTrue(users.totalChunks >= 5)
        assertEquals(users.totalChunks, users.doneChunks)
        // 表级元数据:注释 + 存储引擎
        assertEquals("用户表", users.comment)
        assertEquals("InnoDB", users.storageInfo)

        // 扫描同步刷新结构缓存:createScan 写入表清单,planTable 写入字段/索引
        assertTrue(metaCacheRepo.isTableCacheReady(dsId, "", "dqtest"))
        assertEquals(listOf("users"), metaCacheRepo.listTables(dsId, "", "dqtest").map { it.tableName })

        val cols = scanService.getColumns(jobId, "users").associateBy { it.columnName }
        // 字段级元数据:注释/类型长度/键约束/可空
        assertEquals("姓名", cols["name"]!!.columnComment)
        assertTrue(cols["name"]!!.columnType!!.lowercase().startsWith("varchar(50)"))
        assertEquals("PK", cols["id"]!!.keyLabel)
        assertEquals(false, cols["id"]!!.nullable)
        // name:每 10 行 NULL → 200;每 7 行空串(排除同时为 10 的倍数的 28 行)→ 285-28=257
        val name = cols["name"]!!
        assertEquals(ROWS.toLong(), name.totalRows)
        assertEquals(200L, name.nullCount)
        assertEquals(257L, name.emptyCount)
        // status:NULL 200 行;0 和 -1 各 100 行 → 规则命中 200
        val status = cols["status"]!!
        assertEquals(200L, status.nullCount)
        assertEquals(200L, status.ruleHitCount)
        // remark:'N/A' 100 行
        assertEquals(100L, cols["remark"]!!.ruleHitCount)

        // 导出
        tableDocRepo.upsert(dsId, "", "dqtest", "users", "AI 生成的用户表说明", "test-model")
        val out = ByteArrayOutputStream()
        exportService.export(jobId, out)
        assertTrue(out.size() > 1000)
        assertEquals('P'.code.toByte(), out.toByteArray()[0]) // xlsx 是 zip

        // 「字段汇总」sheet:数据行数 == 所有 DONE 表字段数之和(第 0 行是表头)
        XSSFWorkbook(ByteArrayInputStream(out.toByteArray())).use { wb ->
            val summary = wb.getSheet("字段汇总")
            assertNotNull(summary, "导出应包含「字段汇总」sheet")
            val expected = job.tables!!.filter { it.status == ScanStatus.DONE }
                .sumOf { scanService.getColumns(jobId, it.tableName!!).size }
            assertEquals(expected, summary.lastRowNum)
        }

        // 「表列表」sheet:「表描述」列取 AI 生成/人工维护的表说明(table_doc),未勾选时不导出
        XSSFWorkbook(ByteArrayInputStream(out.toByteArray())).use { wb ->
            val tables = wb.getSheet("表列表")
            val header = tables.getRow(0).map { it.stringCellValue }
            val descIdx = header.indexOf("表描述")
            assertTrue(descIdx > 0, "表列表应包含「表描述」列: " + header)
            assertEquals("AI 生成的用户表说明", tables.getRow(1).getCell(descIdx).stringCellValue)
        }
        val outNoDesc = ByteArrayOutputStream()
        exportService.export(jobId, listOf("comment", "status"), null, outNoDesc)
        XSSFWorkbook(ByteArrayInputStream(outNoDesc.toByteArray())).use { wb ->
            val header = wb.getSheet("表列表").getRow(0).map { it.stringCellValue }
            assertEquals(listOf("英文表名", "中文表名", "状态"), header)
        }

        // DONE 的任务不允许续扫
        try {
            scanService.resume(jobId)
            throw AssertionError("DONE 任务续扫应抛异常")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("续扫"))
        }

        // 库列表页概览:表数量 + 占用空间 + 最近扫描状态(扫描后读缓存)
        val dqtest = metadataService.listSchemaStats(dsId, null)
            .first { it.name == "dqtest" }
        assertEquals(1, dqtest.tableCount)
        assertNotNull(dqtest.sizeBytes)
        assertEquals("DONE", dqtest.lastScanStatus)
        assertNotNull(dqtest.lastScanAt)
    }

    @Test
    fun `postgres全流程`() {
        seed(PG.jdbcUrl, PG.username, PG.password, "pg")
        val dsId = dataSourceService.create(DataSourceRequest(
            "it-pg", PG.jdbcUrl, PG.username, PG.password, null, null))

        // 未扫描的表也可查字段元数据(表列表点击表名直达的结构明细)
        val metas = metadataService.listTableColumns(dsId, null, "public", "users")
            .associateBy { it.name }
        assertEquals(4, metas.size)
        assertTrue(metas["id"]!!.primaryKey)
        assertEquals("姓名", metas["name"]!!.comment)

        // 未扫描的表也可查索引结构(主键约束索引名随库变化,按唯一性+列断言;复合索引列按顺序)
        val indexes = metadataService.listTableIndexes(dsId, null, "public", "users")
        assertTrue(indexes.any { it.unique && it.columns == listOf("id") },
            "主键索引缺失: " + indexes)
        assertTrue(indexes.any { it.name == "idx_status_remark" && !it.unique && it.columns == listOf("status", "remark") },
            "复合索引缺失或列序错误: " + indexes)

        val jobId = scanService.createScan(ScanRequest(dsId, "public", null, null, true,
            listOf(NullRule("status", listOf("0", "-1"))), null))

        val job = awaitDone(jobId)
        assertEquals(ScanStatus.DONE, job.status) { "任务失败: " + job.error }

        val cols = scanService.getColumns(jobId, "users").associateBy { it.columnName }
        assertEquals(ROWS.toLong(), cols["name"]!!.totalRows)
        assertEquals(200L, cols["name"]!!.nullCount)
        assertEquals(257L, cols["name"]!!.emptyCount)
        assertEquals(200L, cols["status"]!!.ruleHitCount)
        // PG 元数据:表/字段注释、默认表空间显示为空
        val users = job.tables!!.first { it.tableName == "users" }
        assertEquals("用户表", users.comment)
        assertEquals("姓名", cols["name"]!!.columnComment)

        // 库列表页概览:public 有 1 张表且最近扫描 DONE
        val pub = metadataService.listSchemaStats(dsId, null)
            .first { it.name == "public" }
        assertEquals(1, pub.tableCount)
        assertNotNull(pub.sizeBytes)
        assertEquals("DONE", pub.lastScanStatus)
    }

    @Test
    fun `mssql全流程`() {
        // mssql-jdbc 12.x 默认 encrypt=true,容器自签证书需要关闭
        val url = MSSQL.jdbcUrl + ";encrypt=false"
        seed(url, MSSQL.username, MSSQL.password, "mssql")
        val dsId = dataSourceService.create(DataSourceRequest(
            "it-mssql", url, MSSQL.username, MSSQL.password, null, null))

        // 未扫描的表也可查字段元数据(表列表点击表名直达的结构明细)
        val metas = metadataService.listTableColumns(dsId, null, "dbo", "users")
            .associateBy { it.name }
        assertEquals(4, metas.size)
        assertTrue(metas["id"]!!.primaryKey)
        assertEquals("姓名", metas["name"]!!.comment)

        // 未扫描的表也可查索引结构(主键约束索引名随库变化,按唯一性+列断言;复合索引列按顺序)
        val indexes = metadataService.listTableIndexes(dsId, null, "dbo", "users")
        assertTrue(indexes.any { it.unique && it.columns == listOf("id") },
            "主键索引缺失: " + indexes)
        assertTrue(indexes.any { it.name == "idx_status_remark" && !it.unique && it.columns == listOf("status", "remark") },
            "复合索引缺失或列序错误: " + indexes)

        val jobId = scanService.createScan(ScanRequest(dsId, "dbo", null, null, true,
            listOf(NullRule("status", listOf("0", "-1"))), null))

        val job = awaitDone(jobId)
        assertEquals(ScanStatus.DONE, job.status) { "任务失败: " + job.error }

        val users = job.tables!!.first { it.tableName == "users" }
        assertEquals(ROWS.toLong(), users.totalRows)
        assertTrue(users.totalChunks >= 5)
        assertEquals("用户表", users.comment) // 扩展属性 MS_Description

        val cols = scanService.getColumns(jobId, "users").associateBy { it.columnName }
        assertEquals(200L, cols["name"]!!.nullCount)
        assertEquals(257L, cols["name"]!!.emptyCount)
        assertEquals(200L, cols["status"]!!.ruleHitCount)
        assertEquals("姓名", cols["name"]!!.columnComment)
        assertEquals("PK", cols["id"]!!.keyLabel)
    }

    @Test
    fun `mssql多库选择`() {
        // 数据源 URL 不带 databaseName,连接落在默认库;通过 database 参数选择目标库
        val url = MSSQL.jdbcUrl + ";encrypt=false"
        DriverManager.getConnection(url, MSSQL.username, MSSQL.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("IF DB_ID('testdb2') IS NULL CREATE DATABASE testdb2")
            }
        }
        DriverManager.getConnection(url + ";databaseName=testdb2",
            MSSQL.username, MSSQL.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("DROP TABLE IF EXISTS t2")
                st.execute("CREATE TABLE t2(id BIGINT PRIMARY KEY, v VARCHAR(50))")
                for (i in 1..100) {
                    st.execute("INSERT INTO t2 VALUES($i,'v$i')")
                }
            }
        }

        val dsId = dataSourceService.create(DataSourceRequest(
            "it-mssql-multidb", url, MSSQL.username, MSSQL.password, null, null))

        // 库列表包含 testdb2;元数据查询随 database 参数落到目标库
        assertTrue(metadataService.listDatabases(dsId).contains("testdb2"))
        assertTrue(metadataService.listSchemas(dsId, "testdb2").contains("dbo"))
        assertTrue(metadataService.listTables(dsId, "testdb2", "dbo")
            .any { it.name == "t2" })
        // 默认库下没有 t2,确认没有串库
        assertTrue(metadataService.listTables(dsId, null, "dbo")
            .none { it.name == "t2" })

        val jobId = scanService.createScan(ScanRequest(dsId, "dbo", "testdb2", null, true, listOf(), null))
        val job = awaitDone(jobId)
        assertEquals(ScanStatus.DONE, job.status) { "任务失败: " + job.error }
        assertEquals("testdb2", job.dbName)
        val t2 = job.tables!!.first { it.tableName == "t2" }
        assertEquals(100L, t2.totalRows)

        // 库列表页概览按 database 隔离:testdb2 的 dbo 有 1 张表且最近扫描 DONE
        val dbo = metadataService.listSchemaStats(dsId, "testdb2")
            .first { it.name == "dbo" }
        assertEquals(1, dbo.tableCount)
        assertNotNull(dbo.sizeBytes)
        assertEquals("DONE", dbo.lastScanStatus)

        // 模拟应用重启(清空连接池与 defaultCatalogs,保留本地 H2 缓存):
        // 1. 验证首次 getConnection(dsId, null) 建默认池后,MetaReadContext.dbName 已是解析出的默认库(非空串)
        dataSourceService.recyclePool(dsId)
        dataSourceService.getConnection(dsId, null).use { conn ->
            val ctx = SqlLogConnection.metaContextOf(conn) as MetaReadContext
            assertTrue(ctx.dbName.isNotEmpty(), "首次建默认池后 MetaReadContext.dbName 不得为空串")
        }
        // 2. 再次冷启动后直接走无 db 的 listSchemas/listSchemaStats,绝不能把 dbo 等 schema 名写进 db_name='' 覆盖库清单
        dataSourceService.recyclePool(dsId)
        assertTrue(metadataService.listSchemas(dsId, null).contains("dbo"))
        assertTrue(metadataService.listSchemaStats(dsId, null).any { it.name == "dbo" })
        // 等读拦截器可能的异步回填落盘后复查库清单:仍应包含 testdb2,且绝不含 dbo
        Thread.sleep(300)
        val dbsAfterColdStart = metadataService.listDatabases(dsId)
        assertTrue(dbsAfterColdStart.contains("testdb2"), "冷启动读 schema 后库清单丢失 testdb2: $dbsAfterColdStart")
        assertTrue("dbo" !in dbsAfterColdStart, "冷启动读 schema 后库清单被 dbo 污染: $dbsAfterColdStart")
    }

    @Test
    fun `mysql续扫时不存在表按空表跳过`() {
        seed(MYSQL.jdbcUrl, MYSQL.username, MYSQL.password, "mysql")
        val dsId = dataSourceService.create(DataSourceRequest(
            "it-mysql-resume", MYSQL.jdbcUrl, MYSQL.username, MYSQL.password, null, null))

        fun dropVictim() = DriverManager.getConnection(MYSQL.jdbcUrl, MYSQL.username, MYSQL.password).use { conn ->
            conn.createStatement().use { st -> st.execute("DROP TABLE IF EXISTS victim") }
        }
        fun createVictim() = DriverManager.getConnection(MYSQL.jdbcUrl, MYSQL.username, MYSQL.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE victim(id BIGINT PRIMARY KEY)")
                st.execute("INSERT INTO victim VALUES(1)")
            }
        }

        // 表结构缓存落库(含 victim),随后删表模拟「本地缓存里有、业务库已不存在」
        createVictim()
        assertTrue(metadataService.listTables(dsId, null, "dqtest").any { it.name == "victim" })
        dropVictim()

        // 访问字段列表发现没有字段:打无字段标记;重建后有字段:标记清除
        assertTrue(metadataService.listTableColumns(dsId, null, "dqtest", "victim", true).isEmpty())
        assertTrue(metaCacheRepo.isNoColumns(dsId, "", "dqtest", "victim"))
        createVictim()
        assertEquals(1, metadataService.listTableColumns(dsId, null, "dqtest", "victim", true).size)
        assertFalse(metaCacheRepo.isNoColumns(dsId, "", "dqtest", "victim"))
        dropVictim()

        // 构造失败任务:victim 规划失败(FAILED,已计入完成数),users 未规划(totalChunks=0)
        val jobId = scanRepo.insertJob(dsId, null, "dqtest", true, null, 2)
        val victimId = scanRepo.insertScanTable(jobId, "victim", 1L, null, null, null)
        scanRepo.insertScanTable(jobId, "users", ROWS.toLong(), null, null, null)
        scanRepo.finishTable(victimId, ScanStatus.FAILED, null, "规划失败: 表不存在")
        scanRepo.incrementJobDoneTables(jobId)
        scanRepo.finishJob(jobId, ScanStatus.FAILED, "1 张表统计失败")

        // 续扫:victim 已不存在,按空表置 DONE(0) 跳过,不再让整个任务失败;users 重新规划扫完
        scanService.resume(jobId)
        val job = awaitDone(jobId)
        assertEquals(ScanStatus.DONE, job.status) { "任务失败: " + job.error }
        val victim = job.tables!!.first { it.tableName == "victim" }
        assertEquals(ScanStatus.DONE, victim.status)
        assertEquals(0L, victim.totalRows)
        // FAILED→DONE 翻转不得重复计数
        assertEquals(2, job.doneTables)
        assertEquals(ROWS.toLong(), job.tables!!.first { it.tableName == "users" }.totalRows)
        // 续扫探测到 victim 无字段,无字段标记重新打上
        assertTrue(metaCacheRepo.isNoColumns(dsId, "", "dqtest", "victim"))
    }

    @Test
    fun `单表扫描 只拉该表且不冲掉全量表缓存`() {
        seed(MYSQL.jdbcUrl, MYSQL.username, MYSQL.password, "mysql")
        val dsId = dataSourceService.create(DataSourceRequest(
            "it-mysql-single", MYSQL.jdbcUrl, MYSQL.username, MYSQL.password, null, null))
        fun ddl(sql: String) = DriverManager.getConnection(MYSQL.jdbcUrl, MYSQL.username, MYSQL.password)
            .use { conn -> conn.createStatement().use { it.execute(sql) } }
        try {
            // 临时表 + 全量拉一次:本地表缓存 = users + orders
            ddl("DROP TABLE IF EXISTS orders")
            ddl("CREATE TABLE orders(id BIGINT PRIMARY KEY, amount INT)")
            ddl("INSERT INTO orders VALUES(1,10),(2,20)")
            val allNames = metadataService.listTables(dsId, null, "dqtest").map { it.name }
            assertTrue(allNames.containsAll(listOf("users", "orders")), "全量表清单: $allNames")

            // 业务库删掉 orders(本地缓存仍留着它),再只扫 users:
            // 过滤字典查询只回 users;mergeTables 局部合并不得把 orders 从缓存删掉(区别于 replaceTables 整粒度覆盖)
            ddl("DROP TABLE orders")
            val jobId = scanService.createScan(ScanRequest(dsId, "dqtest", null, listOf("users"), true, listOf(), null))
            val job = awaitDone(jobId)
            assertEquals(ScanStatus.DONE, job.status) { "任务失败: " + job.error }
            assertEquals(listOf("users"), job.tables!!.map { it.tableName })

            val cached = metaCacheRepo.listTables(dsId, "", "dqtest").map { it.tableName }
            assertTrue(cached.contains("orders"), "单表扫描不应把全量表缓存冲成部分清单: $cached")
            assertTrue(cached.contains("users"))
        } finally {
            runCatching { ddl("DROP TABLE IF EXISTS orders") }
        }
    }

    @Test
    fun `单表扫描 选中的表不存在时任务落FAILED`() {
        val dsId = dataSourceService.create(DataSourceRequest(
            "it-mysql-single-missing", MYSQL.jdbcUrl, MYSQL.username, MYSQL.password, null, null))
        // 建任务即刻返回(不再同步校验),校验失败由后台引导落到任务 error
        val jobId = scanService.createScan(ScanRequest(dsId, "dqtest", null, listOf("no_such_table"), true, listOf(), null))
        val job = awaitDone(jobId)
        assertEquals(ScanStatus.FAILED, job.status)
        assertTrue(job.error!!.contains("选中的表在库中不存在"), "错误信息: " + job.error)
    }

    @Test
    fun `扫描从原始库覆盖陈旧缓存 不信任本地结构`() {
        seed(MYSQL.jdbcUrl, MYSQL.username, MYSQL.password, "mysql")
        val dsId = dataSourceService.create(DataSourceRequest(
            "it-mysql-overwrite", MYSQL.jdbcUrl, MYSQL.username, MYSQL.password, null, null))
        // 预置与现实不符的本地缓存:虚构 ghost 表、users 字段全错且带「无字段」标记
        metaCacheRepo.replaceTables(dsId, "", "dqtest", listOf(
            MetaCacheRepository.CachedTable("ghost", null, null, null, null),
            MetaCacheRepository.CachedTable("users", "旧注释", null, null, null)))
        metaCacheRepo.replaceColumns(dsId, "", "dqtest", "users", listOf(
            MetaCacheRepository.CachedColumn(0, "bogus", "VARCHAR", "varchar(1)", 12, true, null, null, false, 0, false)))
        metaCacheRepo.setNoColumns(dsId, "", "dqtest", "users", true)

        val jobId = scanService.createScan(ScanRequest(dsId, "dqtest", null, listOf("users"), true, listOf(), null))
        val job = awaitDone(jobId)
        assertEquals(ScanStatus.DONE, job.status) { "任务失败: " + job.error }

        // 扫描结构只从原始库读:本地陈旧字段被覆盖,「无字段」标记被真实结果纠正
        val cols = metaCacheRepo.listColumns(dsId, "", "dqtest", "users").map { it.columnName }
        assertTrue(cols.containsAll(listOf("id", "name", "status", "remark")), "字段应被原始库覆盖: $cols")
        assertFalse(cols.contains("bogus"))
        assertFalse(metaCacheRepo.isNoColumns(dsId, "", "dqtest", "users"))
    }

    /** 造数:name 每 10 行 NULL、每 7 行空串;status 每 10 行 NULL、每 20 行 0、每 20 行错开 -1;remark 每 20 行 'N/A' */
    private fun seed(url: String, user: String, pass: String, kind: String) {
        DriverManager.getConnection(url, user, pass).use { conn ->
            conn.createStatement().use { st ->
                st.execute("DROP TABLE IF EXISTS users")
                when (kind) {
                    "pg" -> {
                        st.execute("CREATE TABLE users(id BIGINT PRIMARY KEY, name VARCHAR(50), status INT, remark VARCHAR(50))")
                        st.execute("COMMENT ON TABLE users IS '用户表'")
                        st.execute("COMMENT ON COLUMN users.name IS '姓名'")
                    }
                    "mssql" -> {
                        st.execute("CREATE TABLE users(id BIGINT PRIMARY KEY, name VARCHAR(50), status INT, remark VARCHAR(50))")
                        st.execute("EXEC sp_addextendedproperty @name=N'MS_Description', @value=N'用户表', "
                            + "@level0type=N'SCHEMA', @level0name=N'dbo', @level1type=N'TABLE', @level1name=N'users'")
                        st.execute("EXEC sp_addextendedproperty @name=N'MS_Description', @value=N'姓名', "
                            + "@level0type=N'SCHEMA', @level0name=N'dbo', @level1type=N'TABLE', @level1name=N'users', "
                            + "@level2type=N'COLUMN', @level2name=N'name'")
                    }
                    else -> {
                        st.execute("CREATE TABLE users(id BIGINT PRIMARY KEY COMMENT '主键', "
                            + "name VARCHAR(50) COMMENT '姓名', status INT, remark VARCHAR(50)) "
                            + "ENGINE=InnoDB COMMENT='用户表'")
                    }
                }
                // 复合非唯一索引:验证索引结构查询的列顺序
                st.execute("CREATE INDEX idx_status_remark ON users(status, remark)")
                for (i in 1..ROWS) {
                    val name = if (i % 10 == 0) "NULL" else if (i % 7 == 0) "''" else "'n$i'"
                    val status = if (i % 10 == 0) "NULL"
                        else (if (i % 20 == 2) 0 else if (i % 20 == 5) -1 else i).toString()
                    val remark = if (i % 20 == 0) "'N/A'" else "'r$i'"
                    st.execute("INSERT INTO users VALUES($i,$name,$status,$remark)")
                }
                // 刷新统计信息,保证分段规划拿到准确的估算行数
                when (kind) {
                    "pg" -> st.execute("ANALYZE users")
                    "mysql" -> st.execute("ANALYZE TABLE users")
                }
            }
        }
    }

    private fun awaitDone(jobId: Long): ScanJobView {
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline) {
            val job = scanService.getJob(jobId)
            if (job.status == ScanStatus.DONE || job.status == ScanStatus.FAILED
                || job.status == ScanStatus.CANCELED
            ) {
                return job
            }
            Thread.sleep(500)
        }
        throw AssertionError("任务超时未完成")
    }
}
