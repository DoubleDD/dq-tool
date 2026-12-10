package com.example.dq.repository

import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.sql.SQLException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.jar.JarFile
import javax.sql.DataSource

/**
 * H2 库表迁移(Flyway):主库迁移脚本在 classpath:db/migration,AI 用量独立库在 classpath:db/migration-aiusage。
 * 存量老库(有表无 flyway_schema_history)baselineOnMigrate 自动基线到 V1,再执行 V2 补齐
 * license_info 与后加的列;新库从 V1 全量执行。
 * 规则:结构变更一律新增 V{n}__描述.sql,已发布的迁移文件禁止修改,不允许破坏性变更。
 *
 * 快速路径(2026-08,桌面应用启动优化):迁移脚本随软件版本固定,库已是最新时跳过 Flyway
 * —— 实测「已是最新」的 migrate 也要 ~0.8s(扫描迁移文件 + 校验 history + Flyway 自身初始化),
 * 而一条 history 查询只要几毫秒。判定失败(无 history 表/脚本扫描异常)一律回落执行 Flyway。
 *
 * 迁移前自动备份(2026-12):存量文件库每次即将执行新版本迁移前,通过 H2 原生在线热备 `BACKUP TO`
 * 原子写出 `<dataDir>/backups/<db>-v<旧>-to-v<新>-<时间>.zip`(先写 .tmp 再替换),
 * 每个库最多保留最近 [MAX_VERSION_BACKUPS] 个版本的备份,自动淘汰更早版本;
 * 同一次升级若迁移失败重试,复用已有同版本备份,绝不覆写干净的升级前快照、也不挤掉上一版本备份。
 */
object SchemaInit {

    private val log = LoggerFactory.getLogger(SchemaInit::class.java)

    private val scriptNameRegex = Regex("""V(\d+)__.*\.sql""")

    /** 每个 H2 库最多保留的迁移前版本备份数 */
    const val MAX_VERSION_BACKUPS = 2

    private val backupTsFmt = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /**
     * 执行库表迁移;库已是最新时跳过。
     * @param location 迁移脚本目录(classpath 下);主库默认 db/migration,AI 用量独立库用 db/migration-aiusage
     * @param backupDir 迁移前备份目录(通常为 `<dataDir>/backups`);为 null 或内存库时跳过备份
     * @param dbName 备份文件名前缀(如 `dqconfig` / `dqaiusage`);按库独立轮转保留最近 [MAX_VERSION_BACKUPS] 版
     * @param maxBackups 最多保留的版本备份数(默认 [MAX_VERSION_BACKUPS])
     * @return true = 实际执行了 Flyway migrate;false = 已是最新走了快速路径
     */
    fun run(
        ds: DataSource,
        location: String = "db/migration",
        backupDir: Path? = null,
        dbName: String? = null,
        maxBackups: Int = MAX_VERSION_BACKUPS,
    ): Boolean {
        val latest = latestScriptVersion(location)
        val current = currentVersion(ds)
        if (latest != null && current != null && current >= latest) {
            log.info("H2 库表已是最新版本 V{}({}),跳过 Flyway 迁移", current, location)
            return false
        }
        // 仅对已有数据的存量库在迁移前热备(全新空库无业务数据,跳过备份)
        if (backupDir != null && !dbName.isNullOrBlank() && (current != null || hasUserTables(ds))) {
            backupBeforeMigrate(ds, backupDir, dbName, current, latest, maxBackups)
        }
        val result = Flyway.configure()
            .dataSource(ds)
            .locations("classpath:$location")
            .baselineOnMigrate(true)
            .baselineVersion("1")
            .load()
            .migrate()
        log.info("H2 库表迁移完成({}):执行 {} 个迁移,当前版本 {}", location, result.migrationsExecuted, result.targetSchemaVersion)
        return true
    }

    /**
     * 迁移前执行 H2 在线一致热备(`BACKUP TO <zip>`),并按库独立裁剪到最多 [maxBackups] 个版本。
     * - 内存库(`jdbc:h2:mem:`)静默跳过;
     * - 同一 `<db>-v<旧>-to-v<新>-*.zip` 若已存在且非空(说明上次同版本迁移中断后重试),直接保留原干净快照不重复生成;
     * - 备份异常只记 error 日志不阻断启动,且绝不删除已有旧备份。
     */
    internal fun backupBeforeMigrate(
        ds: DataSource,
        backupDir: Path,
        dbName: String,
        fromVersion: Int?,
        toVersion: Int?,
        maxBackups: Int = MAX_VERSION_BACKUPS,
    ): Path? {
        val fromLabel = fromVersion?.toString() ?: "legacy"
        val toLabel = toVersion?.toString() ?: "latest"
        val transitionPrefix = "$dbName-v$fromLabel-to-v$toLabel-"
        var tmpFile: Path? = null
        try {
            ds.connection.use { conn ->
                val url = conn.metaData.url.orEmpty()
                if (url.startsWith("jdbc:h2:mem:", ignoreCase = true)) {
                    return null
                }
                Files.createDirectories(backupDir)
                // 同版本跃迁已有非空备份(如迁移中途失败后重试):保留首次干净快照,避免覆写或挤掉更早版本备份
                val existing = listManagedBackups(backupDir, dbName).firstOrNull {
                    it.fileName.toString().startsWith(transitionPrefix) && Files.size(it) > 0
                }
                if (existing != null) {
                    log.info("H2 库 {} 迁移前备份已存在({}),复用该快照", dbName, existing.fileName)
                    return existing
                }
                val ts = LocalDateTime.now().format(backupTsFmt)
                val target = backupDir.resolve("$transitionPrefix$ts.zip")
                val tmp = backupDir.resolve("$transitionPrefix$ts.zip.tmp")
                tmpFile = tmp
                Files.deleteIfExists(tmp)
                // H2 BACKUP TO 在 MVStore 内做事务一致快照,打开状态下的连接池也能安全热备;路径统一用正斜杠并转义单引号
                val escapedPath = tmp.toAbsolutePath().toString().replace('\\', '/').replace("'", "''")
                conn.createStatement().use { st ->
                    st.execute("BACKUP TO '$escapedPath'")
                }
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                tmpFile = null
                log.info("H2 库 {} 迁移前已自动备份至 {} ({} KB)", dbName, target.toAbsolutePath(), Files.size(target) / 1024)
                pruneOldBackups(backupDir, dbName, maxBackups)
                return target
            }
        } catch (e: Exception) {
            log.error("H2 库 {} 迁移前自动备份失败(不阻断启动,继续迁移): {}", dbName, e.message, e)
            tmpFile?.let { runCatching { Files.deleteIfExists(it) } }
            return null
        }
    }

    /** 裁剪某库的自动备份:仅管理符合命名规则的 `.zip`,按目标版本→源版本→时间戳倒序保留最新 [maxBackups] 份 */
    private fun pruneOldBackups(backupDir: Path, dbName: String, maxBackups: Int) {
        if (maxBackups <= 0) return
        val regex = managedBackupRegex(dbName)
        val sorted = listManagedBackups(backupDir, dbName)
            .sortedWith(compareByDescending<Path> { p ->
                val m = regex.matchEntire(p.fileName.toString())
                val toV = m?.groupValues?.get(2)?.toIntOrNull() ?: Int.MAX_VALUE
                toV
            }.thenByDescending { p ->
                val m = regex.matchEntire(p.fileName.toString())
                m?.groupValues?.get(1)?.toIntOrNull() ?: -1
            }.thenByDescending { p ->
                val m = regex.matchEntire(p.fileName.toString())
                m?.groupValues?.get(3) ?: ""
            })
        if (sorted.size <= maxBackups) return
        for (old in sorted.drop(maxBackups)) {
            if (runCatching { Files.deleteIfExists(old) }.getOrDefault(false)) {
                log.info("H2 库 {} 已清理超出 {} 个版本保留上限的旧备份: {}", dbName, maxBackups, old.fileName)
            }
        }
    }

    private fun managedBackupRegex(dbName: String): Regex =
        Regex("""^${Regex.escape(dbName)}-v(legacy|\d+)-to-v(\d+|latest)-(\d{8}-\d{6})\.zip$""")

    private fun listManagedBackups(backupDir: Path, dbName: String): List<Path> {
        if (!Files.isDirectory(backupDir)) return emptyList()
        val regex = managedBackupRegex(dbName)
        Files.list(backupDir).use { stream ->
            return stream.filter { Files.isRegularFile(it) && regex.matches(it.fileName.toString()) }.toList()
        }
    }

    /** 库里是否已有除 flyway_schema_history 外的业务表(用于区分全新空库与迁移前存量老库) */
    private fun hasUserTables(ds: DataSource): Boolean = try {
        ds.connection.use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(
                    "SELECT 1 FROM INFORMATION_SCHEMA.TABLES " +
                        "WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_TYPE = 'BASE TABLE' " +
                        "AND LOWER(TABLE_NAME) <> 'flyway_schema_history' LIMIT 1"
                ).use { it.next() }
            }
        }
    } catch (e: SQLException) {
        false
    }

    /** history 表中最新成功迁移的版本号;表不存在(新库/老库)或查询失败返回 null(回落执行 Flyway) */
    private fun currentVersion(ds: DataSource): Int? = try {
        ds.connection.use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(
                    """SELECT "version" FROM "flyway_schema_history" WHERE "success" = TRUE ORDER BY "installed_rank" DESC LIMIT 1"""
                ).use { rs ->
                    if (rs.next()) rs.getString(1)?.toIntOrNull() else null
                }
            }
        }
    } catch (e: SQLException) {
        null
    }

    /**
     * 扫描 classpath `db/migration` 下 V{n}__*.sql 的最大版本号(只读 jar 中央目录/目录列表,毫秒级);
     * 同时兼容 fat jar(jar: 协议)与 exploded classpath(gradle run/测试,file: 协议);
     * 扫描失败返回 null(回落执行 Flyway,宁慢勿错)
     */
    private fun latestScriptVersion(location: String): Int? = try {
        val versions = sortedSetOf<Int>()
        val urls = SchemaInit::class.java.classLoader.getResources(location)
        while (urls.hasMoreElements()) {
            val url = urls.nextElement()
            when (url.protocol) {
                "file" -> File(url.toURI()).listFiles()?.forEach { f ->
                    parseVersion(f.name)?.let(versions::add)
                }
                "jar" -> {
                    // jar:file:/path/app.jar!/db/migration
                    val jarPath = URLDecoder.decode(
                        url.path.substringAfter("file:").substringBefore("!"), StandardCharsets.UTF_8
                    )
                    JarFile(File(jarPath)).use { jar ->
                        jar.entries().asSequence()
                            .map { it.name }
                            .filter { it.startsWith("$location/") }
                            .forEach { parseVersion(it.substringAfterLast('/'))?.let(versions::add) }
                    }
                }
            }
        }
        versions.maxOrNull().also {
            if (it == null) log.warn("未扫描到迁移脚本,回落为执行 Flyway")
        }
    } catch (e: Exception) {
        log.warn("扫描迁移脚本版本失败,回落为执行 Flyway: {}", e.message)
        null
    }

    private fun parseVersion(fileName: String): Int? =
        scriptNameRegex.matchEntire(fileName)?.groupValues?.get(1)?.toIntOrNull()
}
