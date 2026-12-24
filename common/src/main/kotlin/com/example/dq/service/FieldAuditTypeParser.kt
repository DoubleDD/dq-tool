package com.example.dq.service

import com.example.dq.model.DbType

/**
 * 跨数据库字段原始类型归一化解析器(纯函数):
 * 将 8 种数据库(MySQL/PG/SQL Server/Oracle/达梦/人大金仓/OceanBase/瀚高)的原始类型字符串
 * 统一解析为 logicalType + length/precision/scale + isCharFixed,供类型联动与纯类型规则消费。
 */
object FieldAuditTypeParser {

    /** 归一化逻辑类型常量 */
    const val INT = "INT"
    const val DECIMAL = "DECIMAL"
    const val FLOAT = "FLOAT"
    const val BOOL = "BOOL"
    const val STRING = "STRING"
    const val TEXT = "TEXT"
    const val DATE = "DATE"
    const val DATETIME = "DATETIME"
    const val BINARY = "BINARY"
    const val JSON = "JSON"
    const val OTHER = "OTHER"

    data class ParsedType(
        val logicalType: String,
        val length: Int? = null,
        val precision: Int? = null,
        val scale: Int? = null,
        val isCharFixed: Boolean = false,
    )

    private val PAREN_ARGS = Regex("""\(([^)]+)\)""")

    /** 解析原始类型字符串(如 varchar(64)、NUMBER(12,2)、tinyint(1) unsigned、character varying(128)) */
    fun parse(rawType: String?, dbType: DbType? = null): ParsedType {
        if (rawType.isNullOrBlank()) return ParsedType(OTHER)
        val cleaned = rawType.trim().lowercase()
            .replace(Regex("""\s+unsigned\b"""), "")
            .replace(Regex("""\s+zerofill\b"""), "")
            .replace(Regex("""\s+without\s+time\s+zone\b"""), "")
            .replace(Regex("""\s+with\s+time\s+zone\b"""), "tz")
            .replace(Regex("""\s+byte\b"""), "")
            .replace(Regex("""\s+char\b"""), "")
            .trim()

        val argsMatch = PAREN_ARGS.find(cleaned)
        val nums = argsMatch?.groupValues?.get(1)
            ?.split(",")
            ?.mapNotNull { it.trim().replace(Regex("""[^0-9]"""), "").toIntOrNull() }
            ?: emptyList()
        val base = cleaned.substringBefore("(").trim()

        val p0 = nums.getOrNull(0)
        val p1 = nums.getOrNull(1)

        // 1. 布尔
        if (base == "boolean" || base == "bool") return ParsedType(BOOL)
        if (base == "bit" && (p0 == null || p0 == 1)) return ParsedType(BOOL, length = p0)
        if (base == "tinyint" && p0 == 1) return ParsedType(BOOL, precision = 1, scale = 0)

        // 2. Oracle/达梦 NUMBER 特殊细化
        if (base == "number") {
            return when {
                p0 == 1 && (p1 == null || p1 == 0) -> ParsedType(BOOL, precision = 1, scale = 0)
                p0 != null && (p1 == null || p1 == 0) -> ParsedType(INT, precision = p0, scale = 0)
                else -> ParsedType(DECIMAL, precision = p0, scale = p1)
            }
        }

        // 3. 精确小数
        if (base in setOf("decimal", "numeric", "dec", "money", "smallmoney", "fixed")) {
            return ParsedType(DECIMAL, precision = p0, scale = p1)
        }

        // 4. 浮点数
        if (base in setOf("float", "double", "double precision", "real", "float4", "float8", "binary_float", "binary_double")) {
            return ParsedType(FLOAT, precision = p0, scale = p1)
        }

        // 5. 整数
        if (base in setOf("tinyint", "smallint", "mediumint", "int", "integer", "bigint", "int2", "int4", "int8", "serial", "bigserial", "smallserial", "byteint")) {
            return ParsedType(INT, precision = p0, scale = 0)
        }

        // 6. 日期时间(注意 Oracle DATE 包含时分秒,归入 DATETIME)
        if (base == "date") {
            val logical = if (dbType == DbType.ORACLE) DATETIME else DATE
            return ParsedType(logical)
        }
        if (base.startsWith("datetime") || base.startsWith("timestamp") || base == "smalldatetime" || base == "timestamptz") {
            return ParsedType(DATETIME)
        }

        // 7. JSON
        if (base == "json" || base == "jsonb") return ParsedType(JSON)

        // 8. 大文本
        if (base in setOf("text", "tinytext", "mediumtext", "longtext", "clob", "nclob", "ntext", "long", "xml")) {
            return ParsedType(TEXT)
        }

        // 9. 二进制/大对象
        if (base in setOf("blob", "tinyblob", "mediumblob", "longblob", "bytea", "binary", "varbinary", "image", "raw", "long raw", "bfile")) {
            return ParsedType(BINARY, length = p0)
        }

        // 10. 定长字符串
        if (base in setOf("char", "nchar", "character", "bpchar")) {
            return ParsedType(STRING, length = p0, isCharFixed = true)
        }

        // 11. 变长字符串(SQL Server nvarchar(max)/varchar(max) 归 TEXT)
        if (base in setOf("varchar", "varchar2", "nvarchar", "nvarchar2", "character varying", "varying character", "string")) {
            if (argsMatch != null && argsMatch.groupValues[1].trim().equals("max", ignoreCase = true)) {
                return ParsedType(TEXT)
            }
            return ParsedType(STRING, length = p0, isCharFixed = false)
        }

        return ParsedType(OTHER, length = p0, precision = p0, scale = p1)
    }
}
