package com.example.dq.service

import com.example.dq.model.*
import java.util.regex.Pattern

/**
 * 字段命名规范确定性规则引擎(纯函数,Stage 2a):
 * - 内置 27 条标准规则定义(R01~R19 / T01~T03 / C01~C03 / A01~A05),支持用户通过 [FieldAuditProfileConfig] 覆盖启停/级别/参数/话术;
 * - 支持用户零代码新增的自定义规则(REGEX 正则型 / NAME_TYPE_LINK 命名×类型联动型);
 * - 支持「纯命名模式(PURE_NAMING)」与「命名+类型严格模式(STRICT)」双口径解耦;
 * - 提供单字段判定、跨表一致性聚合(C01~C03)、AI 推荐名闭环自检与在线试跑(dryRun)。
 */
object FieldAuditRuleEngine {

    /** 内置规则静态定义 */
    data class BuiltinRuleDef(
        val id: String,
        val name: String,
        val group: String,
        val stage: String, // RULE / CONSISTENCY / AI
        val dimension: FieldRuleDimension,
        val defaultEnabled: Boolean,
        val defaultSeverity: FieldRuleSeverity,
        val defaultParams: Map<String, Any?> = emptyMap(),
        val defaultSuggest: String,
        val defaultReason: String,
    )

    val DEFAULT_STRONG_RESERVED = listOf(
        "order", "group", "desc", "asc", "select", "from", "where", "table", "index", "key",
        "values", "check", "default", "match", "range", "limit", "offset", "union", "join",
        "trigger", "grant", "primary", "foreign", "distinct", "having", "exists", "between",
        "like", "case", "when", "then", "else", "end", "null", "true", "false", "return",
        "row", "rows", "rank", "system", "window", "function", "procedure",
    )

    val DEFAULT_SOFT_RESERVED = listOf(
        "status", "type", "state", "user", "date", "time", "level", "comment", "value",
        "data", "name", "code", "flag", "info", "result", "content", "number", "size",
        "count", "start", "end", "action", "mode",
    )

    val DEFAULT_RESERVED_REPLACEMENTS = mapOf(
        "order" to "sort_order",
        "group" to "group_name",
        "desc" to "description",
        "key" to "config_key",
        "values" to "field_values",
        "index" to "sort_index",
        "range" to "value_range",
        "check" to "check_flag",
        "default" to "default_value",
        "match" to "match_value",
        "limit" to "limit_value",
        "offset" to "offset_value",
        "rank" to "rank_no",
        "system" to "system_name",
    )

    val DEFAULT_ABBREVIATIONS = listOf(
        // 通用技术
        "id", "uid", "uuid", "guid", "url", "uri", "ip", "mac", "os", "cpu", "ram", "api", "sdk",
        "app", "web", "wap", "h5", "pc", "qr", "sms", "mms", "email", "http", "https", "ssl", "tls",
        "md5", "sha", "aes", "rsa", "jwt", "json", "xml", "html", "css", "sql", "ddl", "dml", "db",
        "env", "ver", "cfg", "conf", "log", "err", "msg", "req", "resp", "ack", "ttl", "qps", "tps",
        "lat", "lng", "geo", "utc", "gmt", "iso", "ts", "dt",
        // 通用业务
        "no", "sn", "seq", "idx", "cnt", "qty", "amt", "avg", "max", "min", "sum", "pct", "sku",
        "spu", "bom", "erp", "crm", "oms", "wms", "tms", "mes", "oa", "hr", "bi", "kpi", "sla",
        "org", "dept", "corp", "biz", "ops", "admin", "mgr", "emp", "vip", "pos", "atm", "tax",
        "vat", "cny", "usd", "rmb", "tel", "fax", "zip", "addr", "img", "pic", "doc", "pdf", "xls",
        "csv", "ext", "num", "ref", "src", "dst", "tgt", "rel", "cat", "sub", "pre", "cur", "prev",
        "next", "init", "auth", "perm", "role", "menu", "stat", "info", "desc", "cert", "proc",
    )

    val DEFAULT_SYNONYM_GROUPS = listOf(
        listOf("user", "usr", "u"),
        listOf("dept", "department", "dpt"),
        listOf("customer", "cust", "client"),
        listOf("organization", "org"),
        listOf("order", "ord"),
        listOf("product", "prod", "prd"),
        listOf("account", "acct", "acc"),
        listOf("number", "num", "no"),
        listOf("amount", "amt"),
        listOf("quantity", "qty"),
        listOf("description", "desc", "remark"),
        listOf("status", "state", "sts"),
    )

    val DEFAULT_IGNORED_TABLES = listOf(
        "flyway_schema_history",
        "databasechangelog",
        "databasechangeloglock",
        "qrtz_*",
        "act_*",
        "undo_log",
        "xxl_job_*",
    )

    private val COMMON_PINYIN_TOKENS = setOf(
        "yonghu", "kehu", "mingcheng", "mingzi", "xingming", "zhifu", "biaoshi", "leixing",
        "zhuangtai", "shijian", "riqi", "bianhao", "bianma", "jine", "jiage", "shuliang",
        "beizhu", "miaoshu", "dizhi", "dianhua", "shouji", "youxiang", "mima", "zhanghao",
        "bumen", "jigou", "danwei", "gongsi", "xiangmu", "hetong", "dingdan", "shangpin",
        "fujian", "tupian", "wenjian", "lujing", "shuju", "jilu", "rizhi", "caozuo", "chuangjian",
        "gengxin", "xiugai", "shanchu", "shenhe", "shenpi", "tijiao", "fabu", "qiyong", "jinyong",
        "shifou", "paixu", "quanzhong", "dengji", "jibie", "fenlei", "leibie", "quyu", "shengfen",
        "chengshi", "quxian", "jiedao", "liuyu", "hedao", "shuiku", "cezhan", "shuiwei", "liuliang",
        "jiangyu", "jiangshui", "yujing", "yubao", "diaodu", "qingqiu", "xiangying", "jieguo",
        "yuanyin", "neirong", "biaoti", "zhaiyao", "laiyuan", "mubiao", "kaishi", "jieshu",
        "youxiao", "shixiao", "guoqishijian", "zongji", "heji", "bili", "bilv", "shuilv",
    )

    /** 全部内置规则定义清单 */
    val BUILTIN_RULES: List<BuiltinRuleDef> = listOf(
        // A 类:基础格式
        BuiltinRuleDef(
            id = "R01", name = "非法字符", group = "基础格式", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultSuggest = "移除非字母数字下划线字符并改为标准英文蛇形名",
            defaultReason = "字段名含非法字符(中文、空格、连字符或特殊符号),在 SQL、ORM 映射及跨库迁移中极易引发语法错误。",
        ),
        BuiltinRuleDef(
            id = "R02", name = "命名风格违规(驼峰/混写)", group = "基础格式", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultSuggest = "改为蛇形下划线命名(如 userName → user_name)",
            defaultReason = "驼峰或大小写混写在区分大小写环境及跨库迁移中极易导致字段不存在错误,企业规范统一采用蛇形命名。",
        ),
        BuiltinRuleDef(
            id = "R03", name = "数字开头", group = "基础格式", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultSuggest = "补充英文业务前缀,避免以数字开头",
            defaultReason = "SQL 标识符禁止以数字开头,否则查询必须转义且不符合主流 ORM 实体属性命名规范。",
        ),
        BuiltinRuleDef(
            id = "R04", name = "下划线位置异常", group = "基础格式", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultSuggest = "去除首尾下划线并合并连续下划线",
            defaultReason = "首尾下划线或连续双下划线易与系统内部字段混淆,手写 SQL 时极易漏打出错。",
        ),
        BuiltinRuleDef(
            id = "R05", name = "下划线间纯数字", group = "基础格式", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultSuggest = "替换为具备明确业务语义的英文词元",
            defaultReason = "两个下划线之间仅含数字缺乏业务语义,易与分表编号或临时字段混淆(参考阿里开发手册规约)。",
        ),
        BuiltinRuleDef(
            id = "R06", name = "字段名长度越界", group = "基础格式", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultParams = mapOf("minLength" to 2, "maxLength" to 30),
            defaultSuggest = "单字符补全完整英文名;超长字段精简核心业务词至上限内",
            defaultReason = "单字符字段丧失可读性;过长字段在老版 Oracle/达梦(30 字符上限)及别名拼接中易触发截断报错。",
        ),
        // B 类:保留字
        BuiltinRuleDef(
            id = "R07", name = "强保留字冲突", group = "SQL 保留字", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultParams = mapOf("words" to DEFAULT_STRONG_RESERVED),
            defaultSuggest = "补充业务前缀或改用非保留字(如 order → sort_order)",
            defaultReason = "命中 SQL 强保留字,查询与排序时必须转义,极易引发 SQL 语法报错及 ORM 生成异常。",
        ),
        BuiltinRuleDef(
            id = "R08", name = "软保留字/泛化词", group = "SQL 保留字", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultParams = mapOf("words" to DEFAULT_SOFT_RESERVED),
            defaultSuggest = "补充业务限定前缀(如 status → order_status)",
            defaultReason = "部分数据库将其视为关键字,且单独作列名语义宽泛,多表 JOIN 时极易产生同名冲突。",
        ),
        // C 类:命名 × 类型 × 注释联动
        BuiltinRuleDef(
            id = "R09a", name = "布尔命名字段类型异常", group = "命名×类型联动", stage = "RULE",
            dimension = FieldRuleDimension.TYPE, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultParams = mapOf(
                "prefixes" to listOf("is_", "has_", "can_"),
                "forbiddenTypes" to listOf("FLOAT", "DATE", "DATETIME", "TEXT", "BINARY"),
                "maxStringLen" to 1,
            ),
            defaultSuggest = "保持字段名不变,建议类型改为 TINYINT UNSIGNED(MySQL)或 BOOLEAN(PG)",
            defaultReason = "布尔命名字段使用长字符串或浮点/日期存储易引发值域混乱('true'/'是'/'1'混存)和判断歧义。",
        ),
        BuiltinRuleDef(
            id = "R09b", name = "布尔类型缺少 is_ 前缀", group = "命名×类型联动", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultParams = mapOf("prefixes" to listOf("is_", "has_", "can_"), "excludeNames" to listOf("del_flag")),
            defaultSuggest = "建议补充 is_ 前缀(如 deleted → is_deleted)",
            defaultReason = "布尔/是否类字段统一以 is_ 开头可直观区分真假开关与普通枚举状态。",
        ),
        BuiltinRuleDef(
            id = "R10", name = "日期时间存为字符串", group = "命名×类型联动", stage = "RULE",
            dimension = FieldRuleDimension.TYPE, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultParams = mapOf(
                "suffixes" to listOf("_time", "_at", "_date", "_dt"),
                "prefixes" to listOf("gmt_"),
                "excludeSuffixes" to listOf("_zone", "_format", "_str", "_desc", "_remark", "_unit", "_type", "_range", "_span", "_days", "_hours", "_seconds", "_ms", "_ts", "_timestamp"),
                "forbiddenTypes" to listOf("STRING", "TEXT"),
            ),
            defaultSuggest = "保持字段名不变,建议类型改为 DATE 或 DATETIME/TIMESTAMPTZ",
            defaultReason = "用字符串存储日期时间无法校验非法日期、占用更多空间,且无法高效利用日期函数与范围索引。",
        ),
        BuiltinRuleDef(
            id = "R11", name = "时间类型缺少时间后缀", group = "命名×类型联动", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultParams = mapOf(
                "suffixes" to listOf("_time", "_at", "_date", "_dt", "_day", "_month", "_year", "_tm"),
                "prefixes" to listOf("gmt_"),
                "excludeNames" to listOf("birthday", "deadline", "timestamp"),
            ),
            defaultSuggest = "按团队约定追加 _time / _at(时间)或 _date(日期)后缀",
            defaultReason = "时间类型字段带明确时间后缀能一眼区分状态与时间点,并明确精度是日期还是时间戳。",
        ),
        BuiltinRuleDef(
            id = "R12", name = "金额/比率使用浮点或字符串", group = "命名×类型联动", stage = "RULE",
            dimension = FieldRuleDimension.TYPE, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultParams = mapOf(
                "tokens" to listOf("amount", "amt", "price", "fee", "money", "balance", "cost", "tax", "rate", "ratio", "discount", "salary", "budget"),
                "excludeSuffixes" to listOf("_type", "_mode", "_status", "_way", "_method", "_currency", "_unit", "_desc", "_id", "_no", "_code", "_time", "_at", "_date", "_cent", "_fen"),
                "forbiddenTypes" to listOf("FLOAT", "STRING", "TEXT"),
            ),
            defaultSuggest = "保持字段名不变,强烈建议类型改为 DECIMAL(M, D)(或按分存 BIGINT 并注明 _cent)",
            defaultReason = "FLOAT/DOUBLE 存在二进制精度丢失,用于金额或比率计算会产生对账偏差;字符串则无法聚合计算。",
        ),
        BuiltinRuleDef(
            id = "R13", name = "ID/关联标识类型异常", group = "命名×类型联动", stage = "RULE",
            dimension = FieldRuleDimension.TYPE, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultParams = mapOf("forbiddenTypes" to listOf("FLOAT", "DATE", "DATETIME", "TEXT", "BINARY")),
            defaultSuggest = "若确为 ID 标识,建议改为 BIGINT 或限长 VARCHAR(32~64)",
            defaultReason = "ID 字段高频用于主键与 JOIN 关联,使用浮点、日期或大文本会导致索引失效或精度截断。",
        ),
        BuiltinRuleDef(
            id = "R14a", name = "数量/计数类型异常", group = "命名×类型联动", stage = "RULE",
            dimension = FieldRuleDimension.TYPE, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultParams = mapOf(
                "suffixes" to listOf("_count", "_cnt", "_qty", "_quantity", "_times", "_num"),
                "numExcludeTokens" to listOf("phone", "mobile", "tel", "card", "id", "order", "cert", "room", "seat", "plate", "serial", "batch", "account", "bank", "invoice", "contract", "doc", "file", "case"),
                "forbiddenTypes" to listOf("STRING", "TEXT", "FLOAT"),
            ),
            defaultSuggest = "若为数量建议改为 INT/BIGINT(_qty 可用 DECIMAL);若实为编号建议改名为 _no / _code",
            defaultReason = "数量字段存字符串无法直接统计且易脏数据,存浮点会产生精度误差;_num 易与编号混淆。",
        ),
        BuiltinRuleDef(
            id = "R14b", name = "前导零敏感编码存为数值", group = "命名×类型联动", stage = "RULE",
            dimension = FieldRuleDimension.TYPE, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultParams = mapOf(
                "suffixes" to listOf("_phone", "_mobile", "_id_card", "_idcard", "_zip", "_postal_code"),
                "forbiddenTypes" to listOf("INT", "FLOAT", "DECIMAL"),
            ),
            defaultSuggest = "建议类型改为定长或限长 VARCHAR",
            defaultReason = "手机号、身份证号、邮编等含前导零或超长位数,存数值易导致前导零丢失或整型溢出。",
        ),
        BuiltinRuleDef(
            id = "R15", name = "主键命名非标准", group = "命名×类型联动", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.INFO,
            defaultSuggest = "建议评估统一命名为 id 或 <实体>_id",
            defaultReason = "统一主键命名可降低联表查询和通用框架封装成本。",
        ),
        BuiltinRuleDef(
            id = "R16", name = "字段注释缺失或敷衍", group = "字段注释", stage = "RULE",
            dimension = FieldRuleDimension.COMMENT, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultSuggest = "补充清晰的中文业务注释",
            defaultReason = "字段缺少注释会显著增加后续研发、数据分析和 AI 检索理解表结构的成本。",
        ),
        BuiltinRuleDef(
            id = "R17", name = "枚举/状态注释缺码值", group = "字段注释", stage = "RULE",
            dimension = FieldRuleDimension.COMMENT, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.INFO,
            defaultParams = mapOf("suffixes" to listOf("_status", "_state", "_type", "_flag", "_mode", "_category", "_level")),
            defaultSuggest = "在注释中补全码值枚举(如 0-待支付 1-已支付)",
            defaultReason = "状态/类型字段若不在注释写明码值,极易导致前后端或跨团队理解偏差产生脏数据。",
        ),
        BuiltinRuleDef(
            id = "T01", name = "超长 VARCHAR", group = "纯类型健康度", stage = "RULE",
            dimension = FieldRuleDimension.TYPE, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.INFO,
            defaultParams = mapOf("maxLength" to 4000),
            defaultSuggest = "建议改为 TEXT 类型并评估垂直拆入扩展表",
            defaultReason = "超长 VARCHAR 易挤占单行长度上限并降低数据库缓冲池命中率。",
        ),
        BuiltinRuleDef(
            id = "T02", name = "超长定长 CHAR", group = "纯类型健康度", stage = "RULE",
            dimension = FieldRuleDimension.TYPE, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.INFO,
            defaultParams = mapOf("maxLength" to 64),
            defaultSuggest = "建议改为变长 VARCHAR",
            defaultReason = "大长度定长 CHAR 会以空格补齐存储,造成空间浪费与尾部空格比对隐患。",
        ),
        BuiltinRuleDef(
            id = "T03", name = "库内直接存储大二进制", group = "纯类型健康度", stage = "RULE",
            dimension = FieldRuleDimension.TYPE, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultSuggest = "建议文件改存对象存储(OSS/MinIO),表内仅存文件路径或 URL",
            defaultReason = "在关系型库内直接存图片/文件二进制会急剧膨胀体积并拖垮备份与主从同步。",
        ),
        // D 类:占位与启发式
        BuiltinRuleDef(
            id = "R18", name = "无意义/临时占位命名", group = "占位与启发式", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultParams = mapOf("pattern" to "^(col|column|field|fld|attr|ext|extend|extra|res|reserved|spare|backup|bak|tmp|temp|test|demo|udf|custom|param|val|value|str|num|int|flag|f|v|c|a|b)[_]?[0-9]*$"),
            defaultSuggest = "结合注释改为具备明确业务含义的英文蛇形名",
            defaultReason = "占位符和序号命名完全隐藏业务含义,长期演进中极易被多处误用造成数据污染。",
        ),
        BuiltinRuleDef(
            id = "R19", name = "疑似拼音词元初筛", group = "占位与启发式", stage = "RULE",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultSuggest = "将拼音词元替换为标准英文业务词",
            defaultReason = "拼音或中英混写破坏代码风格一致性,且拼法不统一导致协作维护成本极高。",
        ),
        // E 类:跨表一致性
        BuiltinRuleDef(
            id = "C01", name = "公共审计字段风格分裂", group = "跨表一致性", stage = "CONSISTENCY",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultSuggest = "统一对齐到团队预设公共审计字段模板",
            defaultReason = "同一系统内公共审计字段混用多套风格,会导致通用 ORM 自动填充与逻辑删除拦截器无法统一接管。",
        ),
        BuiltinRuleDef(
            id = "C02", name = "同义词/缩写混用", group = "跨表一致性", stage = "CONSISTENCY",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultSuggest = "统一使用同义词组中的主规范词",
            defaultReason = "同义异名会破坏数据资产血缘分析、ER 推导和跨表检索效率。",
        ),
        BuiltinRuleDef(
            id = "C03", name = "同名字段跨表类型冲突", group = "跨表一致性", stage = "CONSISTENCY",
            dimension = FieldRuleDimension.TYPE, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultSuggest = "以主实体表定义为基准,统一各表同名关联字段的类型与长度",
            defaultReason = "同名关联字段跨表类型不一致在 JOIN 时会触发隐式类型转换,导致索引彻底失效或数据截断。",
        ),
        // F 类:AI 语义规则
        BuiltinRuleDef(
            id = "A01", name = "拼音或中英混写", group = "AI 语义审查", stage = "AI",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultSuggest = "翻译为标准行业英文蛇形名",
            defaultReason = "字段名包含汉语拼音或中英混写,影响团队协作可读性与实体映射规范性。",
        ),
        BuiltinRuleDef(
            id = "A02", name = "不规范/生僻缩写", group = "AI 语义审查", stage = "AI",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultSuggest = "展开为完整英文或行业通用词",
            defaultReason = "自造生僻缩写脱离注释后难以理解,容易引发歧义并降低可检索性。",
        ),
        BuiltinRuleDef(
            id = "A03", name = "英文拼写错误", group = "AI 语义审查", stage = "AI",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultSuggest = "修正英文单词拼写",
            defaultReason = "英文拼写错误会导致研发频繁踩坑及代码层实体字段连锁错写。",
        ),
        BuiltinRuleDef(
            id = "A04", name = "字段名与注释语义不符", group = "AI 语义审查", stage = "AI",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.ERROR,
            defaultSuggest = "核对实际数据后按真实业务含义重命名",
            defaultReason = "字段名与注释语义冲突极易误导下游接口开发与报表统计,引发严重业务 Bug。",
        ),
        BuiltinRuleDef(
            id = "A05", name = "语义模糊/缺业务限定词", group = "AI 语义审查", stage = "AI",
            dimension = FieldRuleDimension.NAME, defaultEnabled = true, defaultSeverity = FieldRuleSeverity.WARN,
            defaultSuggest = "结合表上下文补齐业务限定词",
            defaultReason = "原命名过于宽泛或存在反直觉歧义,补充业务限定词后可显著提升可读性。",
        ),
    )

    val BUILTIN_BY_ID: Map<String, BuiltinRuleDef> = BUILTIN_RULES.associateBy { it.id }

    /** 构造内置默认规则方案配置 */
    fun defaultProfileConfig(): FieldAuditProfileConfig = FieldAuditProfileConfig(
        auditMode = FieldAuditMode.PURE_NAMING,
        typeRuleMode = FieldAuditSubMode.INFO_ONLY,
        commentRuleMode = FieldAuditSubMode.INFO_ONLY,
        pureTypeRulesEnabled = true,
        namingAiMode = FieldNamingAiMode.FULL,
        namingStyle = "AUTO",
        skipCategories = listOf("无价值"),
        builtinOverrides = emptyMap(),
        customRules = emptyList(),
        dicts = FieldAuditDicts(
            auditTemplate = "MODERN",
            auditCreateField = "created_at",
            auditUpdateField = "updated_at",
            auditDeleteField = "is_deleted",
            allowedAbbreviations = DEFAULT_ABBREVIATIONS,
            industryStandardFields = emptyList(),
            synonymGroups = DEFAULT_SYNONYM_GROUPS,
            ignoredTables = DEFAULT_IGNORED_TABLES,
            whitelistedFields = listOf("birthday"),
            whitelistedTableFields = emptyList(),
        ),
        prompts = FieldAuditPromptOverrides(),
    )

    /** 合并内置定义与用户覆盖,生成前端规则中心展示/执行视图 */
    fun effectiveRules(config: FieldAuditProfileConfig): List<BuiltinRuleEffectiveView> {
        return BUILTIN_RULES.map { def ->
            val ov = config.builtinOverrides[def.id]
            val enabled = ov?.enabled ?: def.defaultEnabled
            val severity = ov?.severity?.let { runCatching { FieldRuleSeverity.valueOf(it) }.getOrNull() }
                ?: def.defaultSeverity
            val mergedParams = LinkedHashMap<String, Any?>(def.defaultParams)
            if (ov != null && ov.params.isNotEmpty()) {
                mergedParams.putAll(ov.params)
            }
            val suggest = ov?.suggestTemplate?.takeIf { it.isNotBlank() } ?: def.defaultSuggest
            val reason = ov?.reasonTemplate?.takeIf { it.isNotBlank() } ?: def.defaultReason
            val customized = ov != null && (
                ov.enabled != null || ov.severity != null || ov.params.isNotEmpty() ||
                    !ov.suggestTemplate.isNullOrBlank() || !ov.reasonTemplate.isNullOrBlank()
                )
            BuiltinRuleEffectiveView(
                id = def.id,
                name = def.name,
                group = def.group,
                stage = def.stage,
                dimension = def.dimension,
                enabled = enabled,
                defaultEnabled = def.defaultEnabled,
                severity = severity,
                defaultSeverity = def.defaultSeverity,
                params = mergedParams,
                defaultParams = def.defaultParams,
                suggestTemplate = suggest,
                defaultSuggestTemplate = def.defaultSuggest,
                reasonTemplate = reason,
                defaultReasonTemplate = def.defaultReason,
                customized = customized,
            )
        }
    }

    /** 单字段确定性规则评估输出 */
    data class ColumnRuleEval(
        val columnName: String,
        val rawDataType: String?,
        val parsedType: FieldAuditTypeParser.ParsedType,
        val isPrimaryKey: Boolean,
        val columnComment: String?,
        val exempted: Boolean,
        val exemptReason: String?,
        val hitRules: List<FieldHitRule>,
        val suggestedName: String?,
        val changeAdvices: List<String>,
        val reasons: List<String>,
        /** 疑似需要 AI 介入精修的标记(用于 SUSPECT 省 Token 模式) */
        val needsAiReview: Boolean,
    )

    /** 判断某表是否命中忽略系统表 */
    fun isIgnoredTable(tableName: String, config: FieldAuditProfileConfig): Boolean {
        val lower = tableName.trim().lowercase()
        return config.dicts.ignoredTables.any { raw ->
            val pat = raw.trim().lowercase()
            when {
                pat.isEmpty() -> false
                pat.endsWith("*") -> lower.startsWith(pat.removeSuffix("*"))
                else -> lower == pat
            }
        }
    }

    /** 按口径模式计算一条规则命中的实际生效级别(null 表示不生效/跳过) */
    fun resolveEffectiveSeverity(
        dimension: FieldRuleDimension,
        ruleSeverity: FieldRuleSeverity,
        config: FieldAuditProfileConfig,
    ): FieldRuleSeverity? {
        if (config.auditMode == FieldAuditMode.STRICT) return ruleSeverity
        return when (dimension) {
            FieldRuleDimension.NAME -> ruleSeverity
            FieldRuleDimension.TYPE -> when (config.typeRuleMode) {
                FieldAuditSubMode.OFF -> null
                FieldAuditSubMode.INFO_ONLY -> FieldRuleSeverity.INFO
                FieldAuditSubMode.ENFORCE -> ruleSeverity
            }
            FieldRuleDimension.COMMENT -> when (config.commentRuleMode) {
                FieldAuditSubMode.OFF -> null
                FieldAuditSubMode.INFO_ONLY -> FieldRuleSeverity.INFO
                FieldAuditSubMode.ENFORCE -> ruleSeverity
            }
        }
    }

    /** 计算最终 complianceStatus 与最高 severity */
    fun summarizeStatus(
        exempted: Boolean,
        hitRules: List<FieldHitRule>,
    ): Pair<String, FieldRuleSeverity> {
        if (exempted) return "EXEMPT" to FieldRuleSeverity.EXEMPT
        var maxSev = FieldRuleSeverity.OK
        for (h in hitRules) {
            val sev = runCatching { FieldRuleSeverity.valueOf(h.effectiveSeverity) }.getOrDefault(FieldRuleSeverity.INFO)
            if (sev.rank > maxSev.rank) maxSev = sev
        }
        val status = if (maxSev == FieldRuleSeverity.ERROR || maxSev == FieldRuleSeverity.WARN) {
            "NON_COMPLIANT"
        } else {
            "COMPLIANT"
        }
        return status to maxSev
    }

    /** 目标方言默认允许大写蛇形还是小写蛇形 */
    fun allowsUpperSnake(dbType: DbType?, namingStyle: String): Boolean {
        return when (namingStyle.uppercase()) {
            "LOWER_SNAKE" -> false
            "UPPER_SNAKE" -> true
            else -> dbType == DbType.ORACLE || dbType == DbType.DM
        }
    }

    /** 期望改名输出是否全大写 */
    fun preferUpperOutput(dbType: DbType?, namingStyle: String, originalName: String): Boolean {
        return when (namingStyle.uppercase()) {
            "LOWER_SNAKE" -> false
            "UPPER_SNAKE" -> true
            else -> (dbType == DbType.ORACLE || dbType == DbType.DM) && originalName == originalName.uppercase()
        }
    }

    /** 确定性驼峰/非法分隔转蛇形命名 */
    fun toSnakeCase(raw: String, upper: Boolean = false): String {
        var s = raw.trim()
            .replace(Regex("""[\s\-./]+"""), "_")
            .replace(Regex("""[^A-Za-z0-9_]"""), "")
        // 拆分驼峰: userName -> user_Name, orderID -> order_ID, XMLParser -> XML_Parser
        s = s.replace(Regex("""([a-z0-9])([A-Z])"""), "$1_$2")
            .replace(Regex("""([A-Z]+)([A-Z][a-z])"""), "$1_$2")
        s = s.replace(Regex("""_+"""), "_").trim('_')
        return if (upper) s.uppercase() else s.lowercase()
    }

    /** 评估单个字段(Stage 2a 确定性规则 + 用户自定义规则) */
    fun evaluateColumn(
        tableName: String,
        columnName: String,
        rawDataType: String?,
        columnComment: String?,
        isPrimaryKey: Boolean,
        singlePkTable: Boolean,
        dbType: DbType?,
        config: FieldAuditProfileConfig,
    ): ColumnRuleEval {
        val parsedType = FieldAuditTypeParser.parse(rawDataType, dbType)
        val colLower = columnName.trim().lowercase()
        val tblColLower = "${tableName.trim().lowercase()}.$colLower"

        // 白名单/行业标准豁免检查
        val globalWhite = config.dicts.whitelistedFields.map { it.trim().lowercase() }.toSet()
        val tableWhite = config.dicts.whitelistedTableFields.map { it.trim().lowercase() }.toSet()
        val industryWhite = config.dicts.industryStandardFields.map { it.trim().lowercase() }.toSet()
        if (colLower in industryWhite) {
            return ColumnRuleEval(
                columnName, rawDataType, parsedType, isPrimaryKey, columnComment,
                exempted = true, exemptReason = "命中行业标准字段白名单,豁免校验",
                hitRules = emptyList(), suggestedName = null, changeAdvices = emptyList(),
                reasons = listOf("命中行业标准字段白名单,豁免校验。"), needsAiReview = false,
            )
        }
        if (colLower in globalWhite || tblColLower in tableWhite) {
            return ColumnRuleEval(
                columnName, rawDataType, parsedType, isPrimaryKey, columnComment,
                exempted = true, exemptReason = "命中自定义白名单,豁免校验",
                hitRules = emptyList(), suggestedName = null, changeAdvices = emptyList(),
                reasons = listOf("命中自定义白名单,豁免校验。"), needsAiReview = false,
            )
        }

        val rules = effectiveRules(config).associateBy { it.id }
        val hits = ArrayList<FieldHitRule>()
        val advices = ArrayList<String>()
        val reasons = ArrayList<String>()
        var suggestedName: String? = null
        var needsAi = false

        val upperOut = preferUpperOutput(dbType, config.namingStyle, columnName)
        val allowUpper = allowsUpperSnake(dbType, config.namingStyle)

        fun addHit(rule: BuiltinRuleEffectiveView, advice: String? = null, reason: String? = null) {
            if (!rule.enabled) return
            val eff = resolveEffectiveSeverity(rule.dimension, rule.severity, config) ?: return
            hits.add(
                FieldHitRule(
                    id = rule.id,
                    name = rule.name,
                    dimension = rule.dimension.name,
                    severity = rule.severity.name,
                    effectiveSeverity = eff.name,
                    source = "RULE",
                )
            )
            val a = advice ?: rule.suggestTemplate
            if (a.isNotBlank() && a !in advices) advices.add(a)
            val r = reason ?: rule.reasonTemplate
            if (r.isNotBlank() && r !in reasons) reasons.add(r)
        }

        // ---- R01: 非法字符 ----
        val hasIllegalChar = Regex("""[^A-Za-z0-9_]""").containsMatchIn(columnName)
        if (hasIllegalChar) {
            val cleaned = toSnakeCase(columnName, upperOut)
            val hasChinese = Regex("""[\u4e00-\u9fa5]""").containsMatchIn(columnName)
            if (!hasChinese && cleaned.length >= 2 && !cleaned[0].isDigit()) {
                suggestedName = cleaned
                addHit(rules["R01"]!!, "改名为 $cleaned")
            } else {
                needsAi = true
                addHit(rules["R01"]!!)
            }
        }

        // ---- R02: 命名风格(驼峰/混写) ----
        val hasUpper = columnName.any { it in 'A'..'Z' }
        val hasLower = columnName.any { it in 'a'..'z' }
        val styleViolated = when {
            hasIllegalChar -> false // R01 已覆盖
            allowUpper -> hasUpper && hasLower // Oracle/DM 仅拦混写
            else -> hasUpper // MySQL/PG 等拦任何大写
        }
        if (styleViolated) {
            val snake = toSnakeCase(columnName, upperOut)
            if (snake.isNotEmpty() && !snake[0].isDigit()) {
                suggestedName = snake
                addHit(rules["R02"]!!, "改名为 $snake")
            } else {
                addHit(rules["R02"]!!)
            }
        }

        // ---- R03: 数字开头 ----
        if (columnName.isNotEmpty() && columnName[0].isDigit()) {
            needsAi = true
            addHit(rules["R03"]!!)
        }

        // ---- R04: 首尾下划线/连续下划线 ----
        if (columnName.startsWith("_") || columnName.endsWith("_") || columnName.contains("__")) {
            val fixed = toSnakeCase(suggestedName ?: columnName, upperOut)
            if (fixed.isNotEmpty() && !fixed[0].isDigit()) {
                suggestedName = fixed
                addHit(rules["R04"]!!, "改名为 $fixed")
            } else {
                addHit(rules["R04"]!!)
            }
        }

        // ---- R05: 下划线间纯数字 ----
        if (Regex("""_[0-9]+_""").containsMatchIn(columnName)) {
            needsAi = true
            addHit(rules["R05"]!!)
        }

        // ---- R06: 长度越界 ----
        val r06 = rules["R06"]!!
        val minLen = intParam(r06.params, "minLength", 2)
        val maxLen = intParam(r06.params, "maxLength", 30)
        if (columnName.length < minLen) {
            needsAi = true
            addHit(r06, "长度仅 ${columnName.length} 字符,请结合业务语义补全完整英文名")
        } else if (columnName.length > maxLen) {
            needsAi = true
            addHit(r06, "长度 ${columnName.length} 超过上限 $maxLen 字符,建议精简核心业务词")
        }

        // ---- R07 / R08: 强/软保留字 ----
        val normalizedForWord = (suggestedName ?: columnName).lowercase()
        val r07 = rules["R07"]!!
        val strongWords = strListParam(r07.params, "words", DEFAULT_STRONG_RESERVED).map { it.lowercase() }.toSet()
        if (normalizedForWord in strongWords) {
            val fallback = DEFAULT_RESERVED_REPLACEMENTS[normalizedForWord]?.let { if (upperOut) it.uppercase() else it }
            if (fallback != null && suggestedName == null) suggestedName = fallback
            needsAi = true
            addHit(r07, fallback?.let { "改名为 $it(或结合表语义补充前缀)" } ?: r07.suggestTemplate)
        } else {
            val r08 = rules["R08"]!!
            val softWords = strListParam(r08.params, "words", DEFAULT_SOFT_RESERVED).map { it.lowercase() }.toSet()
            if (normalizedForWord in softWords) {
                needsAi = true
                addHit(r08, "建议补充表业务限定前缀(避免单独使用 $columnName)")
            }
        }

        // ---- R09a / R09b: 布尔命名与类型 ----
        val r09a = rules["R09a"]!!
        val boolPrefixes = strListParam(r09a.params, "prefixes", listOf("is_", "has_", "can_"))
        val hasBoolPrefix = boolPrefixes.any { colLower.startsWith(it.lowercase()) }
        if (hasBoolPrefix) {
            val forbid = strListParam(r09a.params, "forbiddenTypes", listOf("FLOAT", "DATE", "DATETIME", "TEXT", "BINARY")).toSet()
            val maxStrLen = intParam(r09a.params, "maxStringLen", 1)
            val strTooLong = parsedType.logicalType == FieldAuditTypeParser.STRING && (parsedType.length ?: 0) > maxStrLen
            if (parsedType.logicalType in forbid || strTooLong) {
                addHit(r09a)
            }
        } else {
            val r09b = rules["R09b"]!!
            val excludeNames = strListParam(r09b.params, "excludeNames", listOf("del_flag")).map { it.lowercase() }.toSet()
            val commentLooksBool = columnComment?.trim()?.startsWith("是否") == true
            if (colLower !in excludeNames && (parsedType.logicalType == FieldAuditTypeParser.BOOL || commentLooksBool)) {
                val cand = if (upperOut) "IS_${colLower.uppercase()}" else "is_$colLower"
                if (suggestedName == null) suggestedName = cand
                addHit(r09b, "建议改名为 $cand")
            }
        }

        // ---- R10: 日期时间存为字符串 ----
        val r10 = rules["R10"]!!
        val timeSuffixes = strListParam(r10.params, "suffixes", listOf("_time", "_at", "_date", "_dt"))
        val timePrefixes = strListParam(r10.params, "prefixes", listOf("gmt_"))
        val timeExcludes = strListParam(r10.params, "excludeSuffixes", emptyList())
        val timeForbid = strListParam(r10.params, "forbiddenTypes", listOf("STRING", "TEXT")).toSet()
        val looksTimeByName = (timeSuffixes.any { colLower.endsWith(it) } || timePrefixes.any { colLower.startsWith(it) }) &&
            timeExcludes.none { colLower.endsWith(it) }
        if (looksTimeByName && parsedType.logicalType in timeForbid) {
            addHit(r10)
        }

        // ---- R11: 时间类型缺少时间后缀 ----
        val r11 = rules["R11"]!!
        if (parsedType.logicalType == FieldAuditTypeParser.DATE || parsedType.logicalType == FieldAuditTypeParser.DATETIME) {
            val okSuffixes = strListParam(r11.params, "suffixes", listOf("_time", "_at", "_date", "_dt", "_day", "_month", "_year", "_tm"))
            val okPrefixes = strListParam(r11.params, "prefixes", listOf("gmt_"))
            val exNames = strListParam(r11.params, "excludeNames", listOf("birthday", "deadline", "timestamp")).map { it.lowercase() }.toSet()
            if (colLower !in exNames && okSuffixes.none { colLower.endsWith(it) } && okPrefixes.none { colLower.startsWith(it) }) {
                val suffix = if (parsedType.logicalType == FieldAuditTypeParser.DATE) "_date" else "_time"
                val cand = (suggestedName ?: toSnakeCase(columnName, false)) + suffix
                val finalCand = if (upperOut) cand.uppercase() else cand
                if (suggestedName == null) suggestedName = finalCand
                addHit(r11, "建议改名为 $finalCand")
            }
        }

        // ---- R12: 金额/比率使用浮点或字符串 ----
        val r12 = rules["R12"]!!
        val tokens = colLower.split("_").filter { it.isNotEmpty() }
        val moneyTokens = strListParam(r12.params, "tokens", emptyList()).map { it.lowercase() }.toSet()
        val moneyExcludes = strListParam(r12.params, "excludeSuffixes", emptyList())
        val moneyForbid = strListParam(r12.params, "forbiddenTypes", listOf("FLOAT", "STRING", "TEXT")).toSet()
        if (tokens.any { it in moneyTokens } && moneyExcludes.none { colLower.endsWith(it) } && parsedType.logicalType in moneyForbid) {
            addHit(r12)
        }

        // ---- R13: ID 类型异常 ----
        val r13 = rules["R13"]!!
        if (colLower == "id" || colLower.endsWith("_id")) {
            val forbid = strListParam(r13.params, "forbiddenTypes", listOf("FLOAT", "DATE", "DATETIME", "TEXT", "BINARY")).toSet()
            if (parsedType.logicalType in forbid) addHit(r13)
        }

        // ---- R14a: 数量/计数类型异常 ----
        val r14a = rules["R14a"]!!
        val cntSuffixes = strListParam(r14a.params, "suffixes", listOf("_count", "_cnt", "_qty", "_quantity", "_times", "_num"))
        val numExclude = strListParam(r14a.params, "numExcludeTokens", emptyList()).map { it.lowercase() }.toSet()
        val cntForbid = strListParam(r14a.params, "forbiddenTypes", listOf("STRING", "TEXT", "FLOAT")).toSet()
        val matchedCnt = cntSuffixes.any { suf ->
            if (!colLower.endsWith(suf)) false
            else if (suf == "_num") tokens.none { it in numExclude }
            else true
        }
        if (matchedCnt && parsedType.logicalType in cntForbid) addHit(r14a)

        // ---- R14b: 前导零敏感编码存数值 ----
        val r14b = rules["R14b"]!!
        val codeSuffixes = strListParam(r14b.params, "suffixes", listOf("_phone", "_mobile", "_id_card", "_idcard", "_zip", "_postal_code"))
        val codeForbid = strListParam(r14b.params, "forbiddenTypes", listOf("INT", "FLOAT", "DECIMAL")).toSet()
        if (codeSuffixes.any { colLower.endsWith(it) } && parsedType.logicalType in codeForbid) {
            addHit(r14b)
        }

        // ---- R15: 主键命名 ----
        if (isPrimaryKey && singlePkTable) {
            val tableCore = tableName.trim().lowercase().removePrefix("t_").removePrefix("tb_").removePrefix("tbl_")
            if (colLower != "id" && colLower != "${tableCore}_id" && !colLower.endsWith("_id")) {
                addHit(rules["R15"]!!)
            }
        }

        // ---- R16 / R17: 字段注释 ----
        val commentTrim = columnComment?.trim().orEmpty()
        if (commentTrim.isEmpty() || commentTrim.equals(columnName.trim(), ignoreCase = true)) {
            addHit(rules["R16"]!!)
        } else {
            val r17 = rules["R17"]!!
            val enumSuf = strListParam(r17.params, "suffixes", listOf("_status", "_state", "_type", "_flag", "_mode", "_category", "_level"))
            if (enumSuf.any { colLower.endsWith(it) }) {
                val hasCodeDesc = Regex("""([0-9]+\s*[-:：=、]|[/、；;])""").containsMatchIn(commentTrim)
                if (!hasCodeDesc) addHit(r17)
            }
        }

        // ---- T01 / T02 / T03: 纯类型健康度 ----
        if (config.pureTypeRulesEnabled) {
            val t01 = rules["T01"]!!
            val maxVarchar = intParam(t01.params, "maxLength", 4000)
            if (parsedType.logicalType == FieldAuditTypeParser.STRING && !parsedType.isCharFixed && (parsedType.length ?: 0) > maxVarchar) {
                addHit(t01)
            }
            val t02 = rules["T02"]!!
            val maxChar = intParam(t02.params, "maxLength", 64)
            if (parsedType.logicalType == FieldAuditTypeParser.STRING && parsedType.isCharFixed && (parsedType.length ?: 0) > maxChar) {
                addHit(t02)
            }
            if (parsedType.logicalType == FieldAuditTypeParser.BINARY) {
                addHit(rules["T03"]!!)
            }
        }

        // ---- R18: 占位/临时命名 ----
        val r18 = rules["R18"]!!
        val placeholderPat = r18.params["pattern"]?.toString()
            ?: "^(col|column|field|fld|attr|ext|extend|extra|res|reserved|spare|backup|bak|tmp|temp|test|demo|udf|custom|param|val|value|str|num|int|flag|f|v|c|a|b)[_]?[0-9]*$"
        if (safeRegexMatch(placeholderPat, colLower)) {
            needsAi = true
            addHit(r18)
        }

        // ---- R19: 疑似拼音初筛 ----
        val r19 = rules["R19"]!!
        val allowedAbbr = config.dicts.allowedAbbreviations.map { it.lowercase() }.toSet()
        val pinyinHits = tokens.filter { tok -> tok !in allowedAbbr && tok in COMMON_PINYIN_TOKENS }
        if (pinyinHits.isNotEmpty()) {
            needsAi = true
            addHit(r19, "建议将拼音词元(${pinyinHits.joinToString("/")})替换为标准英文词")
        }

        // ---- 用户自定义确定性规则(REGEX / NAME_TYPE_LINK) ----
        for (custom in config.customRules) {
            if (!custom.enabled || custom.type == CustomRuleType.AI_TEXT) continue
            val eff = resolveEffectiveSeverity(custom.dimension, custom.severity, config) ?: continue
            when (custom.type) {
                CustomRuleType.REGEX -> {
                    val pat = custom.pattern?.takeIf { it.isNotBlank() } ?: continue
                    val targetVal = if (custom.target == "COLUMN_COMMENT") commentTrim else columnName
                    val matched = safeRegexMatch(pat, targetVal)
                    val violated = if (custom.matchMeansViolation) matched else !matched
                    if (violated) {
                        hits.add(FieldHitRule(custom.id, custom.name, custom.dimension.name, custom.severity.name, eff.name, "CUSTOM"))
                        var adv = custom.suggestTemplate
                        if (custom.target != "COLUMN_COMMENT" && custom.matchMeansViolation && custom.replacement != null) {
                            val replaced = runCatching { Regex(pat).replace(columnName, custom.replacement) }.getOrNull()
                            if (!replaced.isNullOrBlank() && replaced != columnName) {
                                suggestedName = replaced
                                if (adv.isBlank()) adv = "改名为 $replaced"
                            }
                        }
                        if (adv.isNotBlank()) advices.add(adv)
                        if (custom.reasonTemplate.isNotBlank()) reasons.add(custom.reasonTemplate)
                    }
                }
                CustomRuleType.NAME_TYPE_LINK -> {
                    val prefHit = custom.matchPrefix.any { colLower.startsWith(it.lowercase()) }
                    val sufHit = custom.matchSuffix.any { colLower.endsWith(it.lowercase()) }
                    val tokHit = custom.matchTokens.any { t -> tokens.any { it == t.lowercase() } }
                    val excluded = custom.excludeSuffix.any { colLower.endsWith(it.lowercase()) }
                    val forbid = custom.forbiddenTypes.map { it.uppercase() }.toSet()
                    if ((prefHit || sufHit || tokHit) && !excluded && parsedType.logicalType in forbid) {
                        hits.add(FieldHitRule(custom.id, custom.name, custom.dimension.name, custom.severity.name, eff.name, "CUSTOM"))
                        if (custom.suggestTemplate.isNotBlank()) advices.add(custom.suggestTemplate)
                        if (custom.reasonTemplate.isNotBlank()) reasons.add(custom.reasonTemplate)
                    }
                }
                CustomRuleType.AI_TEXT -> Unit
            }
        }

        return ColumnRuleEval(
            columnName = columnName,
            rawDataType = rawDataType,
            parsedType = parsedType,
            isPrimaryKey = isPrimaryKey,
            columnComment = columnComment,
            exempted = false,
            exemptReason = null,
            hitRules = hits,
            suggestedName = suggestedName,
            changeAdvices = advices,
            reasons = reasons,
            needsAiReview = needsAi,
        )
    }

    /** 闭环自检:校验 AI 推荐字段名本身是否合规(通过 R01~R04、R07 且不与同表既有/其他推荐重名) */
    fun isSuggestedNameValid(
        candidate: String?,
        originalName: String,
        dbType: DbType?,
        config: FieldAuditProfileConfig,
        existingLowerNames: Set<String>,
    ): Boolean {
        val name = candidate?.trim().orEmpty()
        if (name.length < 2) return false
        if (Regex("""[^A-Za-z0-9_]""").containsMatchIn(name)) return false
        if (name[0].isDigit() || name.startsWith("_") || name.endsWith("_") || name.contains("__")) return false
        val allowUpper = allowsUpperSnake(dbType, config.namingStyle)
        val hasU = name.any { it in 'A'..'Z' }
        val hasL = name.any { it in 'a'..'z' }
        if (allowUpper && hasU && hasL) return false
        if (!allowUpper && hasU) return false
        val lower = name.lowercase()
        val r07Words = (config.builtinOverrides["R07"]?.params?.get("words") as? Collection<*>)
            ?.mapNotNull { it?.toString()?.lowercase() }?.toSet()
            ?: DEFAULT_STRONG_RESERVED.toSet()
        if (lower in r07Words) return false
        // 不得与本表其他既有字段重名(自身除外)
        if (lower != originalName.lowercase() && lower in existingLowerNames) return false
        return true
    }

    /** 跨表一致性检查(C01 审计字段分裂 / C02 同义缩写混用 / C03 同名字段跨表类型冲突) */
    data class TableColumnBrief(
        val systemName: String,
        val dbIp: String,
        val dbSchemaRaw: String,
        val tableEnName: String,
        val columnName: String,
        val rawDataType: String,
        val logicalType: String,
        val colLength: Int?,
    )

    data class ConsistencyFinding(
        val systemName: String,
        val dbIp: String,
        val dbSchemaRaw: String,
        val ruleId: String,
        val ruleName: String,
        val severity: String,
        val conceptOrColumn: String,
        val tables: List<String>,
        val detailText: String,
        val suggestion: String,
        val reason: String,
    )

    fun evaluateConsistency(
        allCols: List<TableColumnBrief>,
        config: FieldAuditProfileConfig,
    ): List<ConsistencyFinding> {
        val rules = effectiveRules(config).associateBy { it.id }
        val findings = ArrayList<ConsistencyFinding>()
        val grouped = allCols.groupBy { Triple(it.systemName, it.dbIp, it.dbSchemaRaw) }

        val createAliases = setOf("created_at", "create_time", "gmt_create", "crt_time", "add_time", "create_date")
        val updateAliases = setOf("updated_at", "update_time", "gmt_modified", "modify_time", "mod_time", "update_date")
        val deleteAliases = setOf("is_deleted", "del_flag", "deleted", "deleted_at", "is_del")

        val genericSkipC03 = setOf("id", "status", "type", "state", "remark", "name", "code", "value", "data", "content", "sort", "level")

        for ((groupKey, cols) in grouped) {
            val (sys, ip, schema) = groupKey
            val tableSet = cols.map { it.tableEnName }.toSet()
            if (tableSet.size < 2) continue

            // ---- C01: 公共审计字段风格分裂 ----
            val c01 = rules["C01"]!!
            val c01Sev = if (c01.enabled) resolveEffectiveSeverity(c01.dimension, c01.severity, config) else null
            if (c01Sev != null) {
                fun checkAuditGroup(label: String, aliasSet: Set<String>, preferred: String) {
                    val found = cols.filter { it.columnName.lowercase() in aliasSet }
                        .groupBy { it.columnName.lowercase() }
                    if (found.size >= 2) {
                        val tables = found.values.flatten().map { it.tableEnName }.distinct().sorted()
                        val detail = found.entries.joinToString("; ") { (k, v) -> "$k(${v.map { it.tableEnName }.distinct().size}张表)" }
                        findings.add(
                            ConsistencyFinding(
                                sys, ip, schema, "C01", c01.name, c01Sev.name, label, tables,
                                detail, "建议统一为 $preferred", c01.reasonTemplate,
                            )
                        )
                    }
                }
                checkAuditGroup("创建时间字段", createAliases, config.dicts.auditCreateField)
                checkAuditGroup("更新时间字段", updateAliases, config.dicts.auditUpdateField)
                checkAuditGroup("逻辑删除字段", deleteAliases, config.dicts.auditDeleteField)
            }

            // ---- C02: 同义词/缩写混用 ----
            val c02 = rules["C02"]!!
            val c02Sev = if (c02.enabled) resolveEffectiveSeverity(c02.dimension, c02.severity, config) else null
            if (c02Sev != null) {
                for (synGroup in config.dicts.synonymGroups) {
                    if (synGroup.size < 2) continue
                    val normGroup = synGroup.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                    val tokenMap = LinkedHashMap<String, MutableSet<String>>()
                    for (c in cols) {
                        val toks = c.columnName.lowercase().split("_")
                        for (w in normGroup) {
                            if (w in toks) tokenMap.computeIfAbsent(w) { LinkedHashSet() }.add("${c.tableEnName}.${c.columnName}")
                        }
                    }
                    if (tokenMap.size >= 2) {
                        val tables = tokenMap.values.flatten().map { it.substringBefore(".") }.distinct().sorted()
                        val detail = tokenMap.entries.joinToString("; ") { (k, v) -> "$k: ${v.take(3).joinToString(",")}${if (v.size > 3) " 等${v.size}处" else ""}" }
                        findings.add(
                            ConsistencyFinding(
                                sys, ip, schema, "C02", c02.name, c02Sev.name, normGroup.joinToString(" / "), tables,
                                detail, "建议统一使用规范词 ${normGroup.first()}", c02.reasonTemplate,
                            )
                        )
                    }
                }
            }

            // ---- C03: 同名字段跨表类型冲突 ----
            val c03 = rules["C03"]!!
            val c03Sev = if (c03.enabled) resolveEffectiveSeverity(c03.dimension, c03.severity, config) else null
            if (c03Sev != null) {
                val byCol = cols.groupBy { it.columnName.lowercase() }
                for ((colLower, list) in byCol) {
                    if (colLower in genericSkipC03) continue
                    val distinctTables = list.map { it.tableEnName }.distinct()
                    if (distinctTables.size < 2) continue
                    val logicals = list.map { it.logicalType }.toSet()
                    val rawByTable = list.groupBy { it.logicalType to it.colLength }
                    if (logicals.size >= 2) {
                        val detail = list.take(8).joinToString("; ") { "${it.tableEnName}: ${it.rawDataType}" }
                        findings.add(
                            ConsistencyFinding(
                                sys, ip, schema, "C03", c03.name, c03Sev.name, colLower, distinctTables.sorted(),
                                detail, "逻辑大类冲突(${logicals.joinToString(" vs ")}),建议以主表定义为基准统一类型", c03.reasonTemplate,
                            )
                        )
                    } else if (logicals.first() == FieldAuditTypeParser.STRING && rawByTable.size >= 2) {
                        val lens = list.mapNotNull { it.colLength }.toSet()
                        if (lens.size >= 2) {
                            val warnSev = if (c03Sev == FieldRuleSeverity.ERROR) FieldRuleSeverity.WARN else c03Sev
                            val detail = list.take(8).joinToString("; ") { "${it.tableEnName}: ${it.rawDataType}" }
                            findings.add(
                                ConsistencyFinding(
                                    sys, ip, schema, "C03", c03.name, warnSev.name, colLower, distinctTables.sorted(),
                                    detail, "同名字符字段长度不一致(${lens.sorted().joinToString("/")}),建议对齐最大合理长度", c03.reasonTemplate,
                                )
                            )
                        }
                    }
                }
            }
        }
        return findings
    }

    /** 校验自定义规则合法性(正则语法与基本复杂度保护) */
    fun validateCustomRule(rule: CustomFieldRule) {
        if (rule.name.isBlank()) throw IllegalArgumentException("自定义规则名称不能为空")
        when (rule.type) {
            CustomRuleType.REGEX -> {
                val pat = rule.pattern?.trim().orEmpty()
                if (pat.isEmpty()) throw IllegalArgumentException("正则规则「${rule.name}」必须填写正则表达式")
                if (pat.length > 500) throw IllegalArgumentException("正则表达式长度不能超过 500 字符")
                if (Regex("""\([^)]*[+*][^)]*\)[+*]""").containsMatchIn(pat)) {
                    throw IllegalArgumentException("正则表达式「${rule.name}」包含嵌套量词,存在回溯超时风险,请简化")
                }
                try {
                    Pattern.compile(pat)
                } catch (e: Exception) {
                    throw IllegalArgumentException("正则表达式语法错误(${rule.name}): ${e.message}")
                }
            }
            CustomRuleType.NAME_TYPE_LINK -> {
                if (rule.matchPrefix.isEmpty() && rule.matchSuffix.isEmpty() && rule.matchTokens.isEmpty()) {
                    throw IllegalArgumentException("类型联动规则「${rule.name}」至少填写一个前缀/后缀/词元")
                }
                if (rule.forbiddenTypes.isEmpty()) {
                    throw IllegalArgumentException("类型联动规则「${rule.name}」至少选择一个禁止逻辑类型")
                }
            }
            CustomRuleType.AI_TEXT -> {
                if (rule.aiInstruction.isNullOrBlank()) {
                    throw IllegalArgumentException("AI 自然语言规则「${rule.name}」必须填写规范条文")
                }
            }
        }
    }

    /** 规则中心在线试跑(沙箱) */
    fun dryRun(config: FieldAuditProfileConfig, req: FieldAuditDryRunRequest): FieldAuditDryRunResult {
        if (req.columnName.isBlank()) throw IllegalArgumentException("请输入测试字段名")
        val dbType = runCatching { DbType.valueOf(req.dbType.uppercase()) }.getOrDefault(DbType.MYSQL)
        val eval = evaluateColumn(
            tableName = req.tableName.ifBlank { "demo_table" },
            columnName = req.columnName.trim(),
            rawDataType = req.rawDataType,
            columnComment = req.columnComment,
            isPrimaryKey = req.isPrimaryKey,
            singlePkTable = req.isPrimaryKey,
            dbType = dbType,
            config = config,
        )
        val (status, sev) = summarizeStatus(eval.exempted, eval.hitRules)
        val changeText = formatChangeAdvice(eval.suggestedName, eval.changeAdvices, status)
        val reasonText = formatReasons(eval.reasons)
        return FieldAuditDryRunResult(
            complianceStatus = status,
            severity = sev.name,
            logicalType = eval.parsedType.logicalType,
            hitRules = eval.hitRules,
            suggestedName = eval.suggestedName,
            changeAdvice = changeText,
            reason = reasonText,
        )
    }

    /** 格式化最终「怎么改」文案 */
    fun formatChangeAdvice(suggestedName: String?, advices: List<String>, complianceStatus: String): String {
        if (advices.isEmpty() && suggestedName.isNullOrBlank()) {
            return if (complianceStatus == "COMPLIANT" || complianceStatus == "EXEMPT") "无需修改" else "请人工复核"
        }
        val list = ArrayList<String>()
        if (!suggestedName.isNullOrBlank()) {
            list.add("改名为 $suggestedName")
        }
        for (a in advices) {
            val trimmed = a.trim()
            if (trimmed.isEmpty()) continue
            // 避免重复出现两句「改名为 xxx」
            if (!suggestedName.isNullOrBlank() && trimmed.startsWith("改名为 ")) continue
            if (trimmed !in list) list.add(trimmed)
        }
        return if (list.size == 1) list[0] else list.mapIndexed { i, s -> "${i + 1}) $s" }.joinToString("；")
    }

    /** 格式化最终「为什么这么改」文案 */
    fun formatReasons(reasons: List<String>): String {
        val cleaned = reasons.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return when {
            cleaned.isEmpty() -> "-"
            cleaned.size == 1 -> cleaned[0]
            else -> cleaned.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
        }
    }

    private fun safeRegexMatch(pattern: String, text: String): Boolean =
        runCatching { Pattern.compile(pattern, Pattern.CASE_INSENSITIVE).matcher(text).find() }.getOrDefault(false)

    private fun intParam(params: Map<String, Any?>, key: String, defaultVal: Int): Int =
        when (val v = params[key]) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: defaultVal
            else -> defaultVal
        }

    private fun strListParam(params: Map<String, Any?>, key: String, defaultVal: List<String>): List<String> {
        val v = params[key] ?: return defaultVal
        return when (v) {
            is Collection<*> -> v.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
            is String -> v.split(",", "\n").map { it.trim() }.filter { it.isNotEmpty() }
            else -> defaultVal
        }
    }
}
