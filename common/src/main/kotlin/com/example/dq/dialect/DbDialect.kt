package com.example.dq.dialect

import com.example.dq.model.ColumnMeta
import com.example.dq.model.DbType
import com.example.dq.model.IndexMeta
import com.example.dq.model.NullRule
import com.example.dq.model.Range
import com.example.dq.model.SchemaColumn
import com.example.dq.model.TableStat

import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement

/** 数据库方言:各库元数据查询与统计 SQL 的差异抽象 */
interface DbDialect {

    fun type(): DbType

    /** JDBC 驱动类名 */
    fun driverClassName(): String

    /** 连接测试展示的数据库产品名(默认读 JDBC DatabaseMetaData;个别驱动返回不具代表性时覆盖) */
    fun databaseProductName(conn: Connection): String? = conn.metaData.databaseProductName

    /** 连接测试展示的数据库产品版本(默认读 JDBC DatabaseMetaData;个别驱动会额外执行 SQL,可覆盖) */
    fun databaseProductVersion(conn: Connection): String? = conn.metaData.databaseProductVersion

    /** 新建物理连接的初始化 SQL(Hikari connectionInitSql);默认无 */
    fun connectionInitSql(): String? = null

    /**
     * 连接级驱动属性(JDBC 驱动属性名 → 值),由 DataSourceService 透传给驱动,以超时为主:
     * 慢库/半死库在建连或挂死查询上不再无限等待(实测无超时时 Oracle 建连可卡 80s+)。
     * 键名各驱动不同(MySQL connectTimeout/socketTimeout、PG connectTimeout/socketTimeout、
     * SQL Server loginTimeout/socketTimeout、Oracle oracle.net.CONNECT_TIMEOUT/oracle.jdbc.ReadTimeout),
     * 因此按方言收敛;默认空表示不干预(驱动默认值)。
     * 方言也可附带其它必须连接级生效的驱动属性(如 Oracle 的 remarksReporting)。
     *
     * @param connectTimeoutMs 建连超时(毫秒);<=0 表示不限制
     * @param readTimeoutMs 单次网络读取/查询超时(毫秒);<=0 表示不限制
     */
    fun connectionTimeoutProperties(connectTimeoutMs: Int, readTimeoutMs: Int): Map<String, String> = emptyMap()

    /** 异常是否为「会话打开游标超限」(ORA-01000 类);默认 false,仅有此概念的方言覆盖 */
    fun isOpenCursorsExceeded(e: Throwable): Boolean = false

    /** 标识符引号 */
    fun quote(identifier: String): String

    /** 探测数据库兼容模式(如 Kingbase 的 database_mode);无此概念的方言返回 null */
    @Throws(SQLException::class)
    fun detectDbMode(conn: Connection): String? = null

    /** 数据库列表;不支持多库选择的方言返回空 */
    @Throws(SQLException::class)
    fun listDatabases(conn: Connection): List<String> = emptyList()

    /**
     * 用户眼中的「库」清单统一口径:多库方言取 [listDatabases];单库方言库就是 schema(MySQL 的 schema 即库),
     * [listDatabases] 未实现返回空,回落 [listSchemas]。
     *
     * 多库方言绝不能在 [listDatabases] 返回空时回落 [listSchemas]——否则会把 schema 名(dbo 等)当库名
     * 写进数据源级库清单缓存,后续按库建池/切 catalog 报「数据库不存在」。
     */
    @Throws(SQLException::class)
    fun listDatabasesOrSchemas(conn: Connection): List<String> {
        if (supportsMultiDatabase()) return listDatabases(conn)
        val databases = listDatabases(conn)
        return if (databases.isNotEmpty()) databases else listSchemas(conn)
    }

    /** 是否多库方言(如 SQL Server/Kingbase 先选库再选 schema);false 时 listSchemas 的 schema 即用户眼中的「库」 */
    fun supportsMultiDatabase(): Boolean = false

    /** schema 即 catalog 的方言(MySQL 系,含 OceanBase MySQL 模式):schema 与「库」同义,不存在独立模式层 */
    fun schemaIsCatalog(): Boolean = false

    /** 切换连接的目标数据库;不支持多库选择的方言忽略 */
    @Throws(SQLException::class)
    fun useDatabase(conn: Connection, database: String?) {
    }

    /** 当前会话默认 schema(SQL 控制台选库后恢复用);默认 JDBC getSchema,方言按实际查询语法覆盖 */
    @Throws(SQLException::class)
    fun currentSchema(conn: Connection): String? = conn.schema

    /** 切换会话默认 schema(SQL 控制台选库后,未限定表名解析到该库);默认 JDBC setSchema,方言按实际语法覆盖 */
    @Throws(SQLException::class)
    fun useSchema(conn: Connection, schema: String) {
        conn.schema = schema
    }

    /**
     * 按库分池时目标库的 JDBC URL;默认原样返回(靠 useDatabase 在借出时切 catalog)。
     * PG 协议系(Kingbase)连接绑定建连时的库、无法切换,覆盖为改写 URL 路径段
     */
    fun jdbcUrlForDatabase(baseUrl: String, database: String): String = baseUrl

    /**
     * 连接候选 URL 序列:URL 未指定库时按序回落尝试(首个连通者胜)。
     * 默认只有自身;PG 协议系驱动在 URL 无库名时按用户名当库名,无同名库即失败,需要维护库候选
     */
    fun connectionUrlCandidates(url: String): List<String> = listOf(url)

    /** 库/schema 列表 */
    @Throws(SQLException::class)
    fun listSchemas(conn: Connection): List<String>

    /**
     * 系统库/schema 名(小写,比对时大小写不敏感):库过滤界面默认不勾选,
     * 业务扫描一般不应包含;多库方言(SQL Server)作用于数据库层级,其余作用于 schema 层级
     */
    fun systemSchemas(): Set<String> = emptySet()

    /** 各库/schema 的表数量(schema 名 → 表数);用于库列表页展示,单条聚合 SQL */
    @Throws(SQLException::class)
    fun countTablesBySchema(conn: Connection): Map<String, Int> = emptyMap()

    /** 各库/schema 的数据+索引总字节(schema 名 → 字节数);用于库列表页展示,单条聚合 SQL */
    @Throws(SQLException::class)
    fun sumSizeBySchema(conn: Connection): Map<String, Long> = emptyMap()

    /** 表列表:表名 + 估算行数 + 数据索引总字节 */
    @Throws(SQLException::class)
    fun listTables(conn: Connection, schema: String): List<TableStat>

    /**
     * 表列表(仅指定表名):语义同上,但只回这些表。
     * 默认实现回落到全量再内存过滤;各方言应覆盖为带 `IN (...)` 的字典查询,
     * 避免「只扫一张表却把整库表清单拉一遍」——Oracle/DM 的表清单 SQL 带逐表体积子查询,整库拉取代价很高。
     * 表名按库中原样大小写匹配(Oracle/DM 为大写),调用方直接用 [listTables] 返回的 name 即可。
     */
    @Throws(SQLException::class)
    fun listTables(conn: Connection, schema: String, tableNames: Collection<String>): List<TableStat> =
        listTables(conn, schema).filter { it.name != null && it.name in tableNames }

    /** 指定库/schema 下所有基表的字段总数;用于表列表页汇总展示 */
    @Throws(SQLException::class)
    fun countColumns(conn: Connection, schema: String): Long

    /** 字段元数据 */
    @Throws(SQLException::class)
    fun listColumns(conn: Connection, schema: String, table: String): List<ColumnMeta>

    /** 整库字段清单(表名+字段名+展示类型;SQL 控制台智能提示用,一次查整个 schema 避免逐表请求) */
    @Throws(SQLException::class)
    fun listSchemaColumns(conn: Connection, schema: String): List<SchemaColumn>

    /** 单表字段清单(lite:表名+字段名+展示类型+注释;SQL 控制台字段分批拉取用) */
    @Throws(SQLException::class)
    fun listSchemaColumns(conn: Connection, schema: String, table: String): List<SchemaColumn>

    /** 表索引结构(索引名/是否唯一/索引列);主键索引通常也包含在内;方言不支持时为默认空实现 */
    @Throws(SQLException::class)
    fun listIndexes(conn: Connection, schema: String, table: String): List<IndexMeta> = emptyList()

    /**
     * 表结构 DDL(含索引),未扫描的表也可查看;
     * 方言有原生取数语句的覆盖(MySQL 系 SHOW CREATE TABLE,Oracle/达梦 DBMS_METADATA),
     * 默认实现按 listColumns/listIndexes 元数据拼接(仅字段/主键/索引,不含注释与表选项)
     */
    @Throws(SQLException::class)
    fun tableDdl(conn: Connection, schema: String, table: String): String

    /** 选分段键:单列可比主键 > 主键首列 > 唯一索引首列;无则 null */
    fun pickChunkKey(cols: List<ColumnMeta>): ColumnMeta?

    /** 计算分段边界;无分段键时返回单段 Range.whole() */
    @Throws(SQLException::class)
    fun planChunks(conn: Connection, schema: String, table: String,
                   chunkKey: ColumnMeta?, estRows: Long, chunksPerTable: Int): List<Range>

    /**
     * 生成单条聚合统计 SQL。
     * 结果集第一列为 total,之后按 cols 顺序每列至多三列:null 数、(字符列)空串数、(命中规则列)规则命中数。
     * 列顺序与 [selectorLayout] 一致。
     *
     * @param range      分段,null 或 Range.whole() 表示全表
     * @param chunkKey   分段键(range 非空时非空)
     * @param sampled    是否采样
     * @param sampleRows 采样行数
     * @param estRows    估算行数(采样比例用,可空)
     */
    fun buildColumnStatsSql(schema: String, table: String, cols: List<ColumnMeta>,
                            range: Range?, chunkKey: ColumnMeta?, rules: List<NullRule>?,
                            sampled: Boolean, sampleRows: Long, estRows: Long?): String

    /**
     * 带连接的统计 SQL 生成重载:默认委托无连接纯函数版本。
     * 部分方言在采样等场景需按目标表字典属性选择语法(如 PG/金仓 分区主表不支持 TABLESAMPLE,需退化为子查询 LIMIT)。
     */
    @Throws(SQLException::class)
    fun buildColumnStatsSql(conn: Connection, schema: String, table: String, cols: List<ColumnMeta>,
                            range: Range?, chunkKey: ColumnMeta?, rules: List<NullRule>?,
                            sampled: Boolean, sampleRows: Long, estRows: Long?): String =
        buildColumnStatsSql(schema, table, cols, range, chunkKey, rules, sampled, sampleRows, estRows)

    /** 统计 SQL 的选择项布局:每列依次包含哪些度量(null/empty/rule) */
    fun selectorLayout(cols: List<ColumnMeta>, rules: List<NullRule>?): List<BooleanArray>

    /** 抽样数据 SQL:取前 limit 行的指定列(空则全部列);不加 ORDER BY,任意 N 行即可(AI 自动打标的上下文用) */
    fun sampleRowsSql(schema: String, table: String, columns: List<String>, limit: Int): String

    /** 表总行数查询 SQL(数据预览分页的总数用);where 为用户输入的过滤条件原文(不含 WHERE 关键字),可空 */
    fun countRowsSql(schema: String, table: String, where: String?): String

    /**
     * 分页数据 SQL:取第 offset 行起的 limit 行(数据预览翻页);
     * where/orderBy 为用户输入原文(不含关键字),可空;无 orderBy 时页间顺序不保证稳定
     */
    @Throws(SQLException::class)
    fun pageRowsSql(conn: Connection, schema: String, table: String, columns: List<String>,
                    where: String?, orderBy: String?, offset: Long, limit: Int): String

    /** 去重采样 SQL:取某字段最多 limit 个 DISTINCT 非 NULL 值(ER 关系推导值交集验证用);标识符必须经 quote() */
    fun distinctSampleSql(schema: String, table: String, column: String, limit: Int): String

    /** 判重 SQL:某字段(排除 NULL)是否存在重复值,有首行返回即有重复(ER 关系推导基数验证用);标识符必须经 quote() */
    fun hasDuplicateSql(schema: String, table: String, column: String): String

    /** 取单列最大值 SQL(数据比对导出「数据最新更新时间」取数用);标识符必须经 quote() */
    fun maxValueSql(schema: String, table: String, column: String): String

    /**
     * 全表流式读 SQL(数据比对取数用):无 ORDER BY、无分页,一次顺序全扫;
     * 行集无序不影响比对(行进内存 map 按身份值分桶,与到达顺序无关)。标识符必须经 quote()
     */
    fun streamAllSql(schema: String, table: String, columns: List<String>): String

    /**
     * 流式读前配置连接/语句(数据比对取数用):各驱动的流式开关不同
     * (MySQL 系 fetchSize=Int.MIN_VALUE 逐行流;PG 系需 conn.autoCommit=false + fetchSize 走服务端游标;
     * Oracle/达梦默认按 fetchSize 分批即可)。默认实现只设 fetchSize;
     * 改动 conn 状态(如 autoCommit)的方言由调用方负责读完后恢复
     */
    fun configureStreamingRead(conn: Connection, stmt: Statement)

    /**
     * 探测并尝试放宽服务端语句执行上限(比对流式读前调用;流式是单条长语句,
     * 被服务端语句上限命中必然失败):返回仍生效的上限秒数(>0),null = 无限制/探测失败按无限制走。
     * PG 系 SET/SHOW statement_timeout;MySQL 系 @@max_execution_time;其余方言默认不探测
     */
    fun probeServerStatementLimitSeconds(conn: Connection): Int? = null
}
