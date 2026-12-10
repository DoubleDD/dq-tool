package com.example.dq.repository

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Flyway 迁移两条路径验证(H2 内存库,无需容器):
 * - 新库:空库执行 V1~V4 全量迁移
 * - 老库:先按迁移前 schema.sql 建好表(无 license_info),baselineOnMigrate 应基线到 V1 后只执行 V2
 */
class FlywayMigrationTest {

    private fun memDs(name: String) = JdbcDataSource().apply {
        setURL("jdbc:h2:mem:$name;DB_CLOSE_DELAY=-1")
        user = "sa"
    }

    private fun tableExists(ds: JdbcDataSource, table: String): Boolean =
        ds.connection.use { conn ->
            conn.metaData.getTables(null, null, table.uppercase(), null).use { it.next() }
        }

    @Test
    fun `新库全量迁移`() {
        val ds = memDs("fresh_${UUID.randomUUID()}")
        SchemaInit.run(ds)

        assertTrue(tableExists(ds, "scan_job"))
        assertTrue(tableExists(ds, "scan_chunk"))
        assertTrue(tableExists(ds, "license_info"))
        assertTrue(tableExists(ds, "tag_def"))
        assertTrue(tableExists(ds, "table_tag"))
        assertTrue(tableExists(ds, "system_settings"))
        // 系统「空表」标记随迁移自动插入
        Jdbc(ds).queryOne("SELECT COUNT(*) FROM tag_def WHERE name='空表' AND kind='EMPTY'") {
            it.getLong(1)
        }.let { assertEquals(1L, it) }
        // 系统「备份表」标记随 V55 迁移自动插入(tag_type=0 系统标记,不作为 AI 候选)
        Jdbc(ds).queryOne("SELECT COUNT(*) FROM tag_def WHERE name='备份表' AND kind='BACKUP' AND tag_type=0") {
            it.getLong(1)
        }.let { assertEquals(1L, it) }
        // 迁移历史:V1~V4(flyway 表名为小写带引号,H2 中需原样引用;history 表还含建表标记行,按版本号过滤)
        Jdbc(ds).queryOne(
            """SELECT COUNT(*) FROM "flyway_schema_history" WHERE "version" IN ('1','2','3','4') AND "success" = TRUE""",
        ) { it.getLong(1) }.let { assertEquals(4L, it) }
    }

    @Test
    fun `已是最新的库第二次执行走快速路径跳过 Flyway`() {
        val ds = memDs("uptodate_${UUID.randomUUID()}")
        // 首次:全量迁移
        assertTrue(SchemaInit.run(ds), "新库应执行 Flyway 迁移")
        // 二次:库已是最新,应跳过(桌面应用后续启动的常态路径)
        assertTrue(!SchemaInit.run(ds), "已是最新的库应跳过 Flyway")
        // 跳过不影响库表完整性
        assertTrue(tableExists(ds, "scan_job"))
        assertTrue(tableExists(ds, "tag_def"))
    }

    @Test
    fun `老库 baseline 后增量迁移`() {
        val ds = memDs("legacy_${UUID.randomUUID()}")
        // 模拟老库:执行 V1 内容建表(相当于老版本 schema.sql 已跑过),无 flyway_schema_history
        val v1 = String(
            requireNotNull(javaClass.getResourceAsStream("/db/migration/V1__baseline.sql")).readBytes()
        )
        ds.connection.use { conn ->
            conn.createStatement().use { st ->
                v1.split(";")
                    .map { it.trim() }
                    .filter { chunk -> chunk.lines().any { l -> l.isNotBlank() && !l.trim().startsWith("--") } }
                    .forEach { st.execute(it) }
            }
        }
        assertTrue(tableExists(ds, "scan_job"))
        // 模拟 db_mode 引入前的更老库:data_source 表无 db_mode 列(旧版 schema.sql 时期创建的库)
        ds.connection.use { conn ->
            conn.createStatement().use { st -> st.execute("ALTER TABLE data_source DROP COLUMN db_mode") }
        }

        SchemaInit.run(ds)

        // baseline(V1 标记为已应用)+ V2 实际执行
        val jdbc = Jdbc(ds)
        assertTrue(tableExists(ds, "license_info"))
        // V3 增量:标记表创建 + 系统「空表」标记插入,老库升级路径同样生效
        assertTrue(tableExists(ds, "tag_def"))
        assertTrue(tableExists(ds, "table_tag"))
        jdbc.queryOne("SELECT COUNT(*) FROM tag_def WHERE name='空表' AND kind='EMPTY'") {
            it.getLong(1)
        }.let { assertEquals(1L, it) }
        // V55 增量:系统「备份表」标记,老库升级路径同样生效(升级前若已有同名人工标记会被合并为系统标记)
        jdbc.queryOne("SELECT COUNT(*) FROM tag_def WHERE name='备份表' AND kind='BACKUP'") {
            it.getLong(1)
        }.let { assertEquals(1L, it) }
        // V2 补列恢复 db_mode(否则 DataSourceService 读该列会报列不存在)
        val dbModeBack = ds.connection.use { conn ->
            conn.metaData.getColumns(null, null, "DATA_SOURCE", "DB_MODE").use { it.next() }
        }
        assertTrue(dbModeBack)
        val appliedV2 = jdbc.queryOne(
            """SELECT COUNT(*) FROM "flyway_schema_history" WHERE "version" = '2' AND "success" = TRUE""",
        ) { it.getLong(1) }
        assertEquals(1L, appliedV2)
        // V4 补列:老库升级路径同样补齐 SSH 隧道配置列
        for (col in listOf("SSH_ENABLED", "SSH_HOST", "SSH_PORT", "SSH_USERNAME", "SSH_AUTH_METHOD",
            "SSH_PASSWORD_ENC", "SSH_PRIVATE_KEY_ENC", "SSH_PASSPHRASE_ENC")) {
            val exists = ds.connection.use { conn ->
                conn.metaData.getColumns(null, null, "DATA_SOURCE", col).use { it.next() }
            }
            assertTrue(exists, "老库缺少 V4 补列: $col")
        }
        val appliedV4 = jdbc.queryOne(
            """SELECT COUNT(*) FROM "flyway_schema_history" WHERE "version" = '4' AND "success" = TRUE""",
        ) { it.getLong(1) }
        assertEquals(1L, appliedV4)
        // V18 补列:老库升级路径同样补齐数据源分组列
        val groupColBack = ds.connection.use { conn ->
            conn.metaData.getColumns(null, null, "DATA_SOURCE", "GROUP_NAME").use { it.next() }
        }
        assertTrue(groupColBack, "老库缺少 V18 补列: GROUP_NAME")
    }

    @Test
    fun `V47 老库升级回填人工审核标记与原始关系快照`() {
        val ds = memDs("relation_v47_${UUID.randomUUID()}")
        // 先迁到 V46(模拟已发布版本的库),再塞入存量关系数据
        Flyway.configure()
            .dataSource(ds)
            .locations("classpath:db/migration")
            .target(MigrationVersion.fromVersion("46"))
            .load()
            .migrate()
        val jdbc = Jdbc(ds)
        fun rel(oneTable: String, oneCol: String, manyTable: String, manyCol: String,
                source: String, status: String): Long =
            jdbc.insert(
                "INSERT INTO table_relation(datasource_id, db_name, schema_name, one_table, one_column, " +
                    "many_table, many_column, cardinality, status, source, confidence, overlap_ratio, remark) " +
                    "VALUES (1,'','PUBLIC',?,?,?,?,'ONE_TO_MANY',?,?,'HIGH',0.9,NULL)",
                oneTable, oneCol, manyTable, manyCol, status, source)

        val confirmed = rel("t1", "id", "t2", "t2_id", "NAME_MATCH", "CONFIRMED")
        val rejected = rel("t3", "id", "t4", "t4_id", "NAME_MATCH", "REJECTED")
        val candidate = rel("t5", "id", "t6", "t6_id", "SEMANTIC", "CANDIDATE")
        val manual = rel("t7", "id", "t8", "t8_id", "MANUAL", "CONFIRMED")
        // 反向存储的重复行(与 t1/t2 同一字段对),回填时应被方向无关去重掉
        rel("t2", "t2_id", "t1", "id", "NAME_MATCH", "CANDIDATE")

        SchemaInit.run(ds) // 应用 V47

        fun reviewed(id: Long): Boolean =
            jdbc.queryOne("SELECT reviewed FROM table_relation WHERE id=?", id) { it.getBoolean(1) }!!
        // 非候选态与人工补充视为人工已审核;纯候选为未审核
        assertTrue(reviewed(confirmed))
        assertTrue(reviewed(rejected))
        assertTrue(reviewed(manual))
        assertEquals(false, reviewed(candidate))

        // 原始关系快照:派生关系回填(状态 CANDIDATE),人工补充不回填,反向重复只留一条
        val originals = jdbc.query(
            "SELECT one_table, many_table, status FROM table_relation_original ORDER BY id"
        ) { Triple(it.getString(1), it.getString(2), it.getString(3)) }
        assertEquals(3, originals.size)
        assertTrue(originals.all { it.third == "CANDIDATE" })
        assertTrue(originals.none { it.first == "t7" })
        assertEquals(1, originals.count { it.first == "t1" && it.second == "t2" })
        assertEquals(0, originals.count { it.first == "t2" && it.second == "t1" })
    }

    private fun fileDs(dir: Path, dbName: String = "dqconfig") = com.zaxxer.hikari.HikariDataSource(
        com.zaxxer.hikari.HikariConfig().apply {
            jdbcUrl = "jdbc:h2:file:${dir.toAbsolutePath().resolve(dbName)};AUTO_SERVER=TRUE"
            username = "sa"
            password = ""
            maximumPoolSize = 4
            minimumIdle = 2
        }
    )

    private fun unzip(zipFile: Path, targetDir: Path) {
        Files.createDirectories(targetDir)
        ZipInputStream(Files.newInputStream(zipFile)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val out = targetDir.resolve(Path.of(entry.name).fileName)
                    Files.newOutputStream(out).use { zis.copyTo(it) }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun listZips(dir: Path): List<String> =
        if (!Files.isDirectory(dir)) emptyList()
        else Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    @Test
    fun `全新空文件库首次迁移与已是最新跳过均不产生备份`(@TempDir tmp: Path) {
        val backupDir = tmp.resolve("backups")
        fileDs(tmp).use { ds ->
            assertTrue(SchemaInit.run(ds, "db/migration", backupDir, "dqconfig"))
            assertTrue(listZips(backupDir).isEmpty(), "全新空库无业务数据,不应生成备份")

            assertFalse(SchemaInit.run(ds, "db/migration", backupDir, "dqconfig"))
            assertTrue(listZips(backupDir).isEmpty(), "已是最新走快速路径不应生成备份")
        }
    }

    @Test
    fun `存量文件库升级迁移前自动热备且解压后可完整还原迁移前版本与数据`(@TempDir tmp: Path) {
        val dbDir = tmp.resolve("data")
        val backupDir = dbDir.resolve("backups")
        val zips = fileDs(dbDir).use { ds ->
            // 模拟老版本 V74 存量库并写入一条业务数据
            Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("74"))
                .load()
                .migrate()
            Jdbc(ds).insert(
                "INSERT INTO data_source(name, db_type, jdbc_url, username, password_enc) VALUES (?,?,?,?,?)",
                "辽宁数字水利平台", "KINGBASE", "jdbc:kingbase8://10.0.0.1:54321/test", "u", "p"
            )

            // 升级到最新版本:迁移前必须先写出热备 zip
            assertTrue(SchemaInit.run(ds, "db/migration", backupDir, "dqconfig"))
            listZips(backupDir)
        }
        assertEquals(1, zips.size, "应生成 1 份迁移前备份: $zips")
        assertTrue(zips[0].startsWith("dqconfig-v74-to-v"), zips[0])

        // 真实解压备份到独立目录并用 H2 打开验证:还原出的库版本仍是 V74 且业务数据完整无损
        val restoreDir = tmp.resolve("restored")
        unzip(backupDir.resolve(zips[0]), restoreDir)
        fileDs(restoreDir).use { restoredDs ->
            val restoredJdbc = Jdbc(restoredDs)
            val restoredVer = restoredJdbc.queryOne(
                """SELECT "version" FROM "flyway_schema_history" WHERE "success" = TRUE ORDER BY "installed_rank" DESC LIMIT 1"""
            ) { it.getString(1) }
            assertEquals("74", restoredVer, "备份快照应停留在迁移前的 V74")
            val restoredName = restoredJdbc.queryOne("SELECT name FROM data_source") { it.getString(1) }
            assertEquals("辽宁数字水利平台", restoredName)
        }
    }

    @Test
    fun `迁移前自动备份最多保留两个版本且按库隔离不误删手工文件与重试快照`(@TempDir tmp: Path) {
        val dbDir = tmp.resolve("data")
        val backupDir = dbDir.resolve("backups")
        Files.createDirectories(backupDir)
        // 放一个用户手工备份文件 + 另一个库(dqaiusage)的备份,验证绝不误删
        Files.writeString(backupDir.resolve("manual-backup.zip"), "keep")
        Files.writeString(backupDir.resolve("dqaiusage-v1-to-v2-20261201-000000.zip"), "keep")

        fileDs(dbDir).use { ds ->
            Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("73"))
                .load()
                .migrate()

            // 连续模拟 3 个版本升级的迁移前备份:v73→v74, v74→v75, v75→v76
            val b1 = SchemaInit.backupBeforeMigrate(ds, backupDir, "dqconfig", 73, 74)
            val b2 = SchemaInit.backupBeforeMigrate(ds, backupDir, "dqconfig", 74, 75)
            assertNotNull(b1)
            assertNotNull(b2)
            // 模拟 v74→v75 迁移失败后重启重试:必须复用原 b2 文件,不新生成、不把 b1 挤掉
            val b2Retry = SchemaInit.backupBeforeMigrate(ds, backupDir, "dqconfig", 74, 75)
            assertEquals(b2, b2Retry)
            assertEquals(2, listZips(backupDir).count { it.startsWith("dqconfig-") })

            // 第 3 次版本升级(v75→v76):淘汰最早的 v73→v74,只留最新 2 个版本(v74→v75 与 v75→v76)
            val b3 = SchemaInit.backupBeforeMigrate(ds, backupDir, "dqconfig", 75, 76)
            assertNotNull(b3)
        }

        val dqBackups = listZips(backupDir).filter { it.startsWith("dqconfig-") }
        assertEquals(2, dqBackups.size, "dqconfig 最多保留 2 个版本备份: $dqBackups")
        assertTrue(dqBackups.any { it.startsWith("dqconfig-v74-to-v75-") }, dqBackups.toString())
        assertTrue(dqBackups.any { it.startsWith("dqconfig-v75-to-v76-") }, dqBackups.toString())
        assertFalse(dqBackups.any { it.startsWith("dqconfig-v73-to-v74-") }, "最早版本备份应已被淘汰: $dqBackups")
        // 手工文件与另一个库的备份完好保留
        assertTrue(Files.exists(backupDir.resolve("manual-backup.zip")))
        assertTrue(Files.exists(backupDir.resolve("dqaiusage-v1-to-v2-20261201-000000.zip")))
    }

    @Test
    fun `无history表的迁移前存量老库升级也会先自动备份`(@TempDir tmp: Path) {
        val dbDir = tmp.resolve("legacy-data")
        val backupDir = dbDir.resolve("backups")
        fileDs(dbDir).use { ds ->
            val v1 = String(requireNotNull(javaClass.getResourceAsStream("/db/migration/V1__baseline.sql")).readBytes())
            ds.connection.use { conn ->
                conn.createStatement().use { st ->
                    v1.split(";")
                        .map { it.trim() }
                        .filter { chunk -> chunk.lines().any { l -> l.isNotBlank() && !l.trim().startsWith("--") } }
                        .forEach { st.execute(it) }
                }
            }

            assertTrue(SchemaInit.run(ds, "db/migration", backupDir, "dqconfig"))
        }
        val zips = listZips(backupDir)
        assertEquals(1, zips.size)
        assertTrue(zips[0].startsWith("dqconfig-vlegacy-to-v"), zips[0])
    }
}
