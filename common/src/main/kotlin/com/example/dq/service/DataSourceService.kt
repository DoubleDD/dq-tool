package com.example.dq.service

import com.example.dq.config.AppConfig
import com.example.dq.dialect.DbDialect
import com.example.dq.dialect.DialectFactory
import com.example.dq.dialect.MetaReadContext
import com.example.dq.model.DataSourceConfig
import com.example.dq.model.DataSourceRequest
import com.example.dq.model.DbType
import com.example.dq.model.TestConnectionRequest
import com.example.dq.model.TestConnectionResult
import com.example.dq.repository.DataSourceRepository
import com.example.dq.repository.MetaCacheRepository
import com.example.dq.repository.SchemaStatRepository
import com.example.dq.util.CryptoUtil
import com.example.dq.util.DpaJdbcLog
import com.example.dq.util.DpaWebSocketProbe
import com.example.dq.util.JdbcUrlRewriter
import com.example.dq.util.SqlLogConnection
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap

/** 数据源配置管理 + 动态连接池;启用 SSH 隧道的数据源经 SshTunnelService 本地端口转发连接 */
class DataSourceService(
    private val repo: DataSourceRepository,
    private val crypto: CryptoUtil,
    private val dialectFactory: DialectFactory,
    private val config: AppConfig,
    private val schemaStatRepo: SchemaStatRepository,
    private val metaCacheRepo: MetaCacheRepository,
    private val sshTunnelService: SshTunnelService = SshTunnelService(),
) {

    /**
     * 连接池:key 为 "数据源id|库名"。多库方言(SQL Server/Kingbase)按库分池——
     * 同一物理连接固定一个库,绝不跨库复用:mssql-jdbc 的 DatabaseMetaData 缓存语句
     * 持有服务端句柄,USE 切库后句柄失效且不可恢复(错误 586/8179,默认不重试);
     * Kingbase 走 PG 协议,连接绑定建连时的库,分池 URL 由方言改写路径段指向目标库
     */
    private val pools = ConcurrentHashMap<String, HikariDataSource>()

    /** 各数据源的默认库(建池时首个连接的 catalog);多库方言在 database 为空时回落到这里 */
    private val defaultCatalogs = ConcurrentHashMap<Long, String>()

    fun list(): List<DataSourceConfig> {
        val all = repo.findAll()
        all.forEach {
            // 置空前先按密文判空:无密码只可能来自导入(新建密码必填、编辑留空沿用旧值)
            it.hasPassword = !it.password.isNullOrEmpty()
            it.password = null // 不出库秘密字段
            it.sshPassword = null
            it.sshPrivateKey = null
            it.sshPassphrase = null
        }
        return all
    }

    fun get(id: Long): DataSourceConfig {
        val c = repo.findById(id)
            ?: throw IllegalArgumentException("数据源不存在: $id")
        c.password = crypto.decrypt(c.password)
        c.sshPassword = crypto.decrypt(c.sshPassword)
        c.sshPrivateKey = crypto.decrypt(c.sshPrivateKey)
        c.sshPassphrase = crypto.decrypt(c.sshPassphrase)
        return c
    }

    fun create(req: DataSourceRequest): Long {
        val c = DataSourceConfig()
        apply(c, req)
        // 保存不做连通性探测(db_mode 仅存档位,不探测;连通性由「测试连接」显式触发)
        c.password = crypto.encrypt(req.password)
        c.sshPassword = crypto.encrypt(req.sshPassword)
        c.sshPrivateKey = crypto.encrypt(req.sshPrivateKey)
        c.sshPassphrase = crypto.encrypt(req.sshPassphrase)
        return repo.insert(c)
    }

    fun update(id: Long, req: DataSourceRequest) {
        val c = repo.findById(id)
            ?: throw IllegalArgumentException("数据源不存在: $id")
        // SSH 三个秘密字段同样「留空沿用旧值」,各自独立的条件位
        val updateSshPassword = !req.sshPassword.isNullOrEmpty()
        val updateSshPrivateKey = !req.sshPrivateKey.isNullOrEmpty()
        val updateSshPassphrase = !req.sshPassphrase.isNullOrEmpty()
        apply(c, req)
        // 保存不做连通性探测(db_mode 仅存档位,不探测;连通性由「测试连接」显式触发)
        c.id = id
        val updatePassword = !req.password.isNullOrEmpty()
        if (updatePassword) {
            c.password = crypto.encrypt(req.password)
        }
        if (updateSshPassword) {
            c.sshPassword = crypto.encrypt(req.sshPassword)
        }
        if (updateSshPrivateKey) {
            c.sshPrivateKey = crypto.encrypt(req.sshPrivateKey)
        }
        if (updateSshPassphrase) {
            c.sshPassphrase = crypto.encrypt(req.sshPassphrase)
        }
        repo.update(c, updatePassword, updateSshPassword, updateSshPrivateKey, updateSshPassphrase)
        evictPool(id)
        // 连接信息被编辑后,连接状态标记即过时:四列清零回到「未检测」,
        // 下次检测/浏览回源前会重新实测(conn_status 由抽样导出与元数据浏览降级路径写入,其他 CRUD 路径不动)
        repo.clearConnStatus(id)
    }

    /**
     * 元数据浏览/刷新回源失败时写连接状态标记(由 MetadataService→CacheFallback 调用)。
     * kind 见 ConnectionFailureClassifier:UNREACHABLE/AUTH/OTHER
     */
    fun markConnFailure(id: Long, error: String, kind: String) {
        repo.updateConnStatus(id, "ERROR", error.take(2048), kind)
    }

    /**
     * 元数据回源成功:此前被标记为连接失败则恢复 OK(旧错误文案原样保留作历史,与抽样导出口径一致);
     * 未标记或已 OK 时不写库,避免每次回源都产生一次 UPDATE
     */
    fun markConnRecovered(id: Long) {
        val c = repo.findById(id) ?: return
        if (c.connStatus == "ERROR") {
            repo.updateConnStatus(id, "OK", c.connError, null)
        }
    }

    fun delete(id: Long) {
        repo.delete(id)
        schemaStatRepo.deleteByDatasource(id)
        metaCacheRepo.deleteByDatasource(id)
        evictPool(id)
    }

    /** 单独更新库过滤白名单(库列表页弹窗);null/空列表表示不过滤。只动这一列,不影响其他配置 */
    fun updateSchemaFilter(id: Long, filter: List<String>?) {
        val c = repo.findById(id)
            ?: throw IllegalArgumentException("数据源不存在: $id")
        c.schemaFilter = filter
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?.takeIf { it.isNotEmpty() }
        repo.update(c, updatePassword = false)
    }

    /** 单独更新分组名(数据源管理页卡片拖拽);空白归一为 null(未分组),只动这一列,不影响连接配置 */
    fun updateGroup(id: Long, groupName: String?) {
        repo.findById(id)
            ?: throw IllegalArgumentException("数据源不存在: $id")
        repo.updateGroup(id, groupName?.trim()?.takeIf { it.isNotEmpty() })
    }

    /**
     * 测试连接(不落库,直接用请求参数);返回连接详情(DBMS/驱动名称与版本、连接耗时、SSL、兼容模式)。
     * 耗时只计首个连通候选的 DriverManager.getConnection 成功耗时(不含驱动加载/SSH 建隧)
     */
    @Throws(SQLException::class)
    fun testConnection(req: TestConnectionRequest): TestConnectionResult {
        val type = DbType.fromJdbcUrl(req.jdbcUrl)
        val dialect = dialectFactory.get(type)
        try {
            Class.forName(dialect.driverClassName())
        } catch (e: ClassNotFoundException) {
            throw SQLException("JDBC 驱动未加载: " + dialect.driverClassName(), e)
        }
        var connectMs = 0L
        return withOptionalTunnel(req) { url ->
            val ssl = detectSsl(url)
            withFirstConnectable(dialect, url, req.username, req.password,
                onConnectMs = { connectMs = it }, purpose = "测试连接", datasourceId = req.id) { conn ->
                // dpa-jdbc 的 SQL 走独立 WebSocket 通道;HTTP 登录成功不代表能查数,测连阶段先验证握手
                if (type == DbType.DPA) DpaWebSocketProbe.probe(conn, req.id)
                val meta = conn.metaData
                TestConnectionResult(
                    // 个别驱动(如 dpa-jdbc)的 databaseProductVersion 会额外执行 SQL,失败时只缺展示字段,不影响测连
                    dbmsName = runCatching { dialect.databaseProductName(conn) }.getOrNull()?.takeIf { it.isNotBlank() },
                    dbmsVersion = runCatching { dialect.databaseProductVersion(conn) }.getOrNull()?.takeIf { it.isNotBlank() },
                    driverName = runCatching { meta.driverName }.getOrNull(),
                    driverVersion = runCatching { meta.driverVersion }.getOrNull(),
                    pingMs = connectMs,
                    ssl = ssl,
                    dbMode = dialect.detectDbMode(conn),
                )
            }
        }
    }

    /** SSL 启发式判断:各驱动无统一运行时 API,仅看 JDBC URL 参数;判不出按未启用展示 */
    private fun detectSsl(jdbcUrl: String): Boolean {
        val u = jdbcUrl.lowercase()
        return u.contains("usessl=true") || u.contains("ssl=true")
            || Regex("sslmode=(require|verify-ca|verify-full)").containsMatchIn(u)
            || u.contains("encrypt=true")
    }

    /** 编辑对话框「库过滤」页签:用请求中的连接参数(可经 SSH 一次性隧道)拉取目标库的库名列表,不落库 */
    @Throws(SQLException::class)
    fun previewDatabases(req: TestConnectionRequest): List<String> {
        val type = DbType.fromJdbcUrl(req.jdbcUrl)
        val dialect = dialectFactory.get(type)
        try {
            Class.forName(dialect.driverClassName())
        } catch (e: ClassNotFoundException) {
            throw SQLException("JDBC 驱动未加载: " + dialect.driverClassName(), e)
        }
        return withOptionalTunnel(req) { url ->
            withFirstConnectable(dialect, url, req.username, req.password,
                purpose = "库列表预览", datasourceId = req.id) { conn ->
                // 单库方言的「库」就是 schema 列表(MySQL 的 schema 即库),口径与 MetadataService.listDatabases 共用
                dialect.listDatabasesOrSchemas(conn)
            }
        }
    }

    /** 各类型数据库的系统库/schema 名(库过滤默认不勾选);纯静态方言信息,不连业务库 */
    fun systemSchemas(dbType: DbType): Set<String> {
        return dialectFactory.get(dbType).systemSchemas()
    }

    /**
     * 按方言候选 URL 序列依次尝试连接(URL 未指定库时的维护库回落,见 DbDialect.connectionUrlCandidates),
     * 首个连通者执行 block;全部失败抛最后一个异常(比第一个更接近真实可用路径,如权限不足)。
     * onConnectMs 回传首个连通候选的建连耗时(毫秒),供连接测试展示 Ping
     */
    @Throws(SQLException::class)
    private fun <T> withFirstConnectable(
        dialect: DbDialect, url: String, username: String?, password: String?,
        onConnectMs: (Long) -> Unit = {}, purpose: String = "一次性连接", datasourceId: Long? = null,
        block: (Connection) -> T,
    ): T {
        var lastError: SQLException? = null
        val candidates = dialect.connectionUrlCandidates(url)
        val dpa = dialect.type() == DbType.DPA
        for ((index, candidate) in candidates.withIndex()) {
            val started = System.nanoTime()
            var connected = false
            if (dpa) DpaJdbcLog.logger.info(
                "DPA JDBC {} 开始: datasourceId={} 候选={}/{} jdbcUrl={} user={} caller={}",
                purpose, datasourceId?.toString() ?: "未保存/临时", index + 1, candidates.size,
                DpaJdbcLog.maskJdbcUrl(candidate), username, DpaJdbcLog.caller())
            try {
                val raw = DriverManager.getConnection(candidate, connectionProps(dialect, username, password))
                connected = true
                if (dpa) DpaJdbcLog.logger.info(
                    "DPA JDBC {} 已建连: datasourceId={} 候选={}/{} 耗时={}ms",
                    purpose, datasourceId?.toString() ?: "未保存/临时", index + 1, candidates.size,
                    (System.nanoTime() - started) / 1_000_000)
                SqlLogConnection.wrap(raw).use { conn ->
                    onConnectMs((System.nanoTime() - started) / 1_000_000)
                    return block(conn)
                }
            } catch (e: SQLException) {
                if (dpa) DpaJdbcLog.logger.warn(
                    "DPA JDBC {} {}: datasourceId={} 候选={}/{} 耗时={}ms: {}",
                    purpose, if (connected) "连接使用失败" else "连接失败",
                    datasourceId?.toString() ?: "未保存/临时", index + 1, candidates.size,
                    (System.nanoTime() - started) / 1_000_000, e.message ?: e.javaClass.simpleName, e)
                lastError = e
            }
        }
        throw lastError ?: SQLException("无法连接: $url")
    }

    /** 启用 SSH 隧道时建一次性隧道并把 JDBC URL 改写为本地转发端口;未启用直接透传原 URL */
    private fun <T> withOptionalTunnel(req: TestConnectionRequest, block: (String) -> T): T {
        val jdbcUrl = req.jdbcUrl!!
        if (req.sshEnabled != true) {
            return block(jdbcUrl)
        }
        return sshTunnelService.openOneShot(
            sshHost = req.sshHost, sshPort = req.sshPort, sshUsername = req.sshUsername,
            sshAuthMethod = req.sshAuthMethod, sshPassword = req.sshPassword,
            sshPrivateKey = req.sshPrivateKey, sshPassphrase = req.sshPassphrase,
            jdbcUrl = jdbcUrl,
        ).use { tunnel ->
            block(JdbcUrlRewriter.rewrite(jdbcUrl, tunnel.localPort))
        }
    }

    /**
     * 借出业务库连接。多库方言(SQL Server/Kingbase)按解析后的目标库分池并在借出时切好 catalog,
     * 调用方无需再自行 useDatabase;非多库方言 database 参数忽略
     */
    @Throws(SQLException::class)
    fun getConnection(datasourceId: Long, database: String? = null): Connection {
        val dsConfig = get(datasourceId)
        val dialect = dialectFactory.get(dsConfig.dbType!!)
        val dpa = dialect.type() == DbType.DPA
        val db = if (dialect.supportsMultiDatabase()) resolveDatabase(datasourceId, database) else null
        val poolKey = "$datasourceId|${db ?: ""}"
        val started = System.nanoTime()
        if (dpa) DpaJdbcLog.logger.info(
            "DPA JDBC 获取连接 开始: datasourceId={} name={} jdbcUrl={} user={} database={} pool={} caller={}",
            datasourceId, dsConfig.name, DpaJdbcLog.maskJdbcUrl(dsConfig.jdbcUrl), dsConfig.username,
            db ?: "-", poolKey, DpaJdbcLog.caller())
        val raw = try {
            pools.computeIfAbsent(poolKey) { createPool(datasourceId, db) }.connection
        } catch (e: Throwable) {
            if (dpa) DpaJdbcLog.logger.warn(
                "DPA JDBC 获取连接 失败: datasourceId={} pool={} 耗时={}ms: {}",
                datasourceId, poolKey, (System.nanoTime() - started) / 1_000_000,
                e.message ?: e.javaClass.simpleName, e)
            throw e
        }
        if (dpa) DpaJdbcLog.logger.info(
            "DPA JDBC 获取连接 成功: datasourceId={} pool={} 耗时={}ms",
            datasourceId, poolKey, (System.nanoTime() - started) / 1_000_000)
        // 建默认池后 defaultCatalogs 才就绪,重取目标库写入 MetaReadContext,避免首次建池时 dbName 落空("")
        // 触发 MetaReadCachingDialect.listSchemas 把 schema 名写进多库方言的库清单槽位(meta_database db_name='')
        val resolvedDb = if (dialect.supportsMultiDatabase()) resolveDatabase(datasourceId, database) else null
        // 出口统一包 SQL 日志代理:业务库全部 execute 打日志(独立 logger com.example.dq.sql);
        // 同时随连接携带元数据读上下文,方言层拦截器(MetaReadCachingDialect)据此把读到的
        // 库/schema/表/字段/索引等元数据兜底回填 meta_* 缓存(粒度未缓存才写,火忘异步)
        val conn = SqlLogConnection.wrap(raw, MetaReadContext(datasourceId, resolvedDb ?: "", metaCacheRepo))
        if (db != null) {
            dialect.useDatabase(conn, db)
        }
        return conn
    }

    private fun createPool(datasourceId: Long, database: String?): HikariDataSource {
        val c = get(datasourceId)
        val dialect = dialectFactory.get(c.dbType!!)
        val dpa = dialect.type() == DbType.DPA
        val hc = HikariConfig()
        hc.poolName = if (database.isNullOrBlank()) "ds-$datasourceId" else "ds-$datasourceId-$database"
        // 启用 SSH 隧道时经长驻隧道连接:URL 改写为本地转发端口,隧道随 evictPool 关闭
        val baseUrl = if (c.sshEnabled == true) {
            val localPort = sshTunnelService.ensureTunnel(datasourceId, c)
            JdbcUrlRewriter.rewrite(c.jdbcUrl!!, localPort)
        } else {
            c.jdbcUrl!!
        }
        hc.jdbcUrl = if (!database.isNullOrBlank()) {
            // 多库方言按库分池:SQL Server 原样(借出时切 catalog),Kingbase 改写路径段指向目标库
            dialect.jdbcUrlForDatabase(baseUrl, database)
        } else {
            firstConnectableUrl(dialect, baseUrl, c)
        }
        hc.username = c.username
        hc.password = c.password
        hc.driverClassName = dialect.driverClassName()
        // 连接级超时:慢库/半死库在建连或挂死查询上快速失败,不再由驱动默认值拖到分钟级(方言给出驱动属性名)
        val connectTimeoutMs = config.scan.dbConnectTimeoutSeconds * 1000
        val readTimeoutMs = config.scan.dbReadTimeoutSeconds * 1000
        dialect.connectionTimeoutProperties(connectTimeoutMs, readTimeoutMs)
            .forEach { (k, v) -> hc.addDataSourceProperty(k, v) }
        // 方言级连接初始化(如 Oracle 关闭会话游标缓存防 ORA-01000);初始化 SQL 失败会中止连接创建
        dialect.connectionInitSql()?.let { hc.connectionInitSql = it }
        hc.maximumPoolSize = config.scan.workers + 2 // worker 占满时给元数据查询留余量
        hc.minimumIdle = 1
        hc.connectionTimeout = 30_000
        hc.idleTimeout = 300_000
        hc.maxLifetime = 1_800_000
        val started = System.nanoTime()
        if (dpa) DpaJdbcLog.logger.info(
            "DPA JDBC 建池 开始: datasourceId={} name={} pool={} jdbcUrl={} user={} maxPoolSize={} connectionTimeoutMs={} caller={}",
            datasourceId, c.name, hc.poolName, DpaJdbcLog.maskJdbcUrl(hc.jdbcUrl), c.username,
            hc.maximumPoolSize, hc.connectionTimeout, DpaJdbcLog.caller())
        var ds: HikariDataSource? = null
        try {
            ds = HikariDataSource(hc)
            // 连接池归还连接不重置 catalog,记录默认库供 useDatabase 回落,避免串库。
            // 只给默认池(database 为空)记录:显式库分池(Kingbase 改写 URL 指向目标库)的 catalog 是目标库,
            // 记入会让 resolveDatabase 的「默认库」随建池顺序漂移
            ds.connection.use { conn ->
                // 部分驱动(如 Oracle)没有 catalog 概念,getCatalog() 返回 null/空白,不写入 defaultCatalogs
                val catalog = if (database.isNullOrBlank()) conn.catalog else null
                if (!catalog.isNullOrBlank()) {
                    defaultCatalogs[datasourceId] = catalog
                }
            }
        } catch (e: SQLException) {
            runCatching { ds?.close() }
            if (dpa) DpaJdbcLog.logger.warn(
                "DPA JDBC 建池 失败: datasourceId={} pool={} 耗时={}ms: {}",
                datasourceId, hc.poolName, (System.nanoTime() - started) / 1_000_000,
                e.message ?: e.javaClass.simpleName, e)
            throw IllegalStateException("数据源连接失败: $datasourceId", e)
        } catch (e: Throwable) {
            runCatching { ds?.close() }
            if (dpa) DpaJdbcLog.logger.warn(
                "DPA JDBC 建池 失败: datasourceId={} pool={} 耗时={}ms: {}",
                datasourceId, hc.poolName, (System.nanoTime() - started) / 1_000_000,
                e.message ?: e.javaClass.simpleName, e)
            throw e
        }
        if (dpa) DpaJdbcLog.logger.info(
            "DPA JDBC 建池 成功: datasourceId={} pool={} 耗时={}ms",
            datasourceId, hc.poolName, (System.nanoTime() - started) / 1_000_000)
        return ds
    }

    /**
     * 默认池(database 为空)的 URL:方言给出多个候选时(Kingbase 未指定库,驱动按用户名当库名)
     * 逐一试连取首个连通者;单候选直接返回,避免多余的一次性连接
     */
    @Throws(SQLException::class)
    private fun firstConnectableUrl(dialect: DbDialect, url: String, c: DataSourceConfig): String {
        val candidates = dialect.connectionUrlCandidates(url)
        if (candidates.size == 1) {
            return candidates[0]
        }
        Class.forName(dialect.driverClassName())
        // 试连同样受连接超时约束(DriverManager 的 loginTimeout 是进程级上限;再次调用覆盖即可)
        val props = connectionProps(dialect, c.username, c.password)
        var lastError: SQLException? = null
        for (candidate in candidates) {
            try {
                DriverManager.getConnection(candidate, props).use { return candidate }
            } catch (e: SQLException) {
                lastError = e
            }
        }
        throw lastError ?: SQLException("无法连接: $url")
    }

    /**
     * 业务库连接的驱动属性:账号口令 + 方言连接级超时(建连/读取)。
     * 统一入口,保证连接池与一次性试连(连接测试/维护库探测)都受同一套超时约束。
     */
    private fun connectionProps(dialect: DbDialect, username: String?, password: String?): java.util.Properties =
        java.util.Properties().apply {
            if (username != null) setProperty("user", username)
            if (password != null) setProperty("password", password)
            dialect.connectionTimeoutProperties(
                config.scan.dbConnectTimeoutSeconds * 1000,
                config.scan.dbReadTimeoutSeconds * 1000
            ).forEach { (k, v) -> setProperty(k, v) }
        }

    /** 解析目标库:显式指定优先,否则回落到数据源默认库 */
    fun resolveDatabase(datasourceId: Long, database: String?): String? =
        if (!database.isNullOrBlank()) database else defaultCatalogs[datasourceId]

    /** 回收数据源的全部连接池(多库方言按库分池,一个数据源可能对应多个池) */
    private fun evictPool(id: Long) {
        val prefix = "$id|"
        pools.keys.filter { it.startsWith(prefix) }.forEach { pools.remove(it)?.close() }
        defaultCatalogs.remove(id)
        sshTunnelService.close(id)
    }

    /**
     * 会话级故障自愈(如 ORA-01000 游标耗尽):回收该数据源全部连接池,
     * 后续 getConnection 经 computeIfAbsent 重建全新会话;在建连接上的分段失败由 ChunkRunner 重试兜底
     */
    fun recyclePool(datasourceId: Long) {
        evictPool(datasourceId)
    }

    /** 复制非秘密字段(秘密字段由 create/update 按「留空不改」规则单独处理) */
    private fun apply(c: DataSourceConfig, req: DataSourceRequest) {
        c.name = req.name
        c.jdbcUrl = req.jdbcUrl
        c.dbType = DbType.fromJdbcUrl(req.jdbcUrl)
        c.username = req.username
        c.rowThreshold = req.rowThreshold
        c.sizeThresholdBytes = req.sizeThresholdBytes
        // 库过滤白名单:去空白去重,空列表归一为 null(不过滤)
        c.schemaFilter = req.schemaFilter
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?.takeIf { it.isNotEmpty() }
        // 分组名:去首尾空白,空串归一为 null(未分组)
        c.groupName = req.groupName?.trim()?.takeIf { it.isNotEmpty() }
        c.sshEnabled = req.sshEnabled
        c.sshHost = req.sshHost
        c.sshPort = req.sshPort
        c.sshUsername = req.sshUsername
        c.sshAuthMethod = req.sshAuthMethod
    }
}
