package com.example.dq.service

import com.example.dq.dialect.DialectFactory
import com.example.dq.model.CandidateDatasource
import com.example.dq.model.DataSourceConfig
import com.example.dq.model.DbType

/**
 * 按「数据库IP」匹配现有数据源 + 按数据源方言解析「数据库模式」(纯函数,便于单测):
 * - 先在已有数据源中按 host(忽略大小写)查找;
 * - 找不到 → DS_MISSING(前端提示用户先添加数据源,建好后一键重检);
 * - 找到唯一数据源 → 自动绑定,拿到 dbType 与方言是否支持多库/模式;
 * - 同 IP 找到多个数据源 → 先尝试用「数据库模式」前缀库名与数据源 jdbcUrl 库名消歧;仍多个 → DS_AMBIGUOUS(前端下拉选择)。
 */
object FieldAuditMatcher {

    data class MatchOutcome(
        val status: String, // MATCHED / DS_MISSING / DS_AMBIGUOUS
        val datasource: DataSourceConfig? = null,
        val resolvedDb: String? = null,
        val resolvedSchema: String? = null,
        val error: String? = null,
        val candidates: List<CandidateDatasource> = emptyList(),
    )

    /** 解析单个数据源对应的 (resolvedDb, resolvedSchema),按方言能力分流 */
    fun resolveDbAndSchema(
        dbType: DbType,
        dsDefaultDatabase: String?,
        dbSchemaRaw: String,
    ): Pair<String?, String> {
        val raw = dbSchemaRaw.trim()
        val dialect = DialectFactory.get(dbType)
        val dotIdx = raw.indexOf('.')

        // 1. 支持「库 + 模式」两层结构(SQL Server / KingbaseES 等多库方言,以及 PG / HighGo)
        if (dialect.supportsMultiDatabase() || dbType == DbType.POSTGRESQL || dbType == DbType.HIGHGO) {
            return if (dotIdx > 0 && dotIdx < raw.length - 1) {
                val db = raw.substring(0, dotIdx).trim()
                val schema = raw.substring(dotIdx + 1).trim()
                db to schema
            } else {
                val defaultDb = dsDefaultDatabase?.takeIf { it.isNotBlank() }
                defaultDb to raw
            }
        }

        // 2. MySQL / OceanBase(MySQL): schema 即 catalog,单层结构
        if (dialect.schemaIsCatalog()) {
            val catalog = if (dotIdx > 0) raw.substring(0, dotIdx).trim() else raw
            return null to catalog
        }

        // 3. Oracle / 达梦 DM8: 用户即模式;若写两段「实例.模式」取末段作为 schema
        val schema = if (dotIdx > 0 && dotIdx < raw.length - 1) raw.substring(dotIdx + 1).trim() else raw
        return null to schema
    }

    /** 在全部已有数据源中按 IP + 模式匹配 */
    fun matchDatasource(
        dbIp: String,
        dbSchemaRaw: String,
        allDatasources: List<DataSourceConfig>,
    ): MatchOutcome {
        val targetIp = dbIp.trim().lowercase()
        val indexed = allDatasources.mapNotNull { ds ->
            val addr = DatasourceKeyMatcher.addressOf(ds) ?: return@mapNotNull null
            ds to addr
        }
        val byHost = indexed.filter { (_, addr) -> addr.host.trim().lowercase() == targetIp }
        if (byHost.isEmpty()) {
            return MatchOutcome(
                status = "DS_MISSING",
                error = "未在现有数据源中找到 IP=$dbIp,请先添加该数据源后再重新匹配",
            )
        }
        if (byHost.size == 1) {
            val (ds, addr) = byHost[0]
            val (db, schema) = resolveDbAndSchema(ds.dbType!!, addr.database, dbSchemaRaw)
            return MatchOutcome("MATCHED", ds, db, schema)
        }

        // 同 IP 多个数据源:尝试用「数据库模式」左段(库名)或整段与 jdbcUrl 库名精确/忽略大小写消歧
        val raw = dbSchemaRaw.trim()
        val leftPart = raw.substringBefore('.').trim()
        val byDb = byHost.filter { (_, addr) ->
            addr.database.isNotBlank() &&
                (addr.database.equals(leftPart, ignoreCase = true) || addr.database.equals(raw, ignoreCase = true))
        }
        if (byDb.size == 1) {
            val (ds, addr) = byDb[0]
            val (db, schema) = resolveDbAndSchema(ds.dbType!!, addr.database, dbSchemaRaw)
            return MatchOutcome("MATCHED", ds, db, schema)
        }

        // 仍存在多个候选:返回给前端由用户下拉选择
        val cands = (if (byDb.isNotEmpty()) byDb else byHost).map { (ds, addr) ->
            CandidateDatasource(
                id = ds.id ?: 0L,
                name = ds.name ?: "",
                dbType = (ds.dbType ?: addr.dbType).name,
                host = addr.host,
                port = addr.port,
                database = addr.database,
            )
        }
        return MatchOutcome(
            status = "DS_AMBIGUOUS",
            error = "IP=$dbIp 匹配到 ${cands.size} 个数据源,请在页面下拉确认绑定",
            candidates = cands,
        )
    }
}
