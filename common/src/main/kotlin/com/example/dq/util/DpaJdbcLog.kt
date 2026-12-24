package com.example.dq.util

import org.slf4j.LoggerFactory

/**
 * 数据中台(dpa-jdbc)专用日志出口。
 *
 * dpa-jdbc 的建连/元数据读取走专用协议,失败时不一定经过业务库 SQL 日志(SqlLogConnection),
 * 所以连接建立、连接池创建、一次性试连、元数据 REST 请求的「开始/成功/失败」都必须单独落日志,
 * 保证从「运行日志」能还原每一次现场连接尝试。
 *
 * 日志只记录账号、URL 与耗时,不记录密码/RSA 私钥/x-token;URL 的内嵌口令与敏感 query 参数先脱敏。
 */
object DpaJdbcLog {

    const val LOGGER_NAME = "com.example.dq.dpa.jdbc"
    val logger = LoggerFactory.getLogger(LOGGER_NAME)

    private val SENSITIVE_QUERY = Regex("(?i)(password|passwd|pwd|secret|token|private[_-]?key)=([^&;]*)")
    private val USER_INFO = Regex("(?i)(jdbc:[a-z0-9:]+://)([^/@?;]+)@")

    /** 日志用 JDBC URL:保留主机/库/非敏感参数便于定位,脱敏 userinfo 与口令类 query 参数 */
    fun maskJdbcUrl(url: String?): String {
        if (url.isNullOrBlank()) return "-"
        return url
            .replace(USER_INFO) { "${it.groupValues[1]}***@" }
            .replace(SENSITIVE_QUERY) { "${it.groupValues[1]}=***" }
    }

    /** 调用方(类名.方法:行号):跳过本工具类、DataSourceService 自身及线程栈帧 */
    fun caller(): String {
        val frame = Thread.currentThread().stackTrace.firstOrNull {
            it.className != DpaJdbcLog::class.java.name &&
                !it.className.startsWith("java.lang.Thread") &&
                !it.className.startsWith("java.util.") &&
                !it.className.startsWith("com.example.dq.service.DataSourceService")
        } ?: return "-"
        return "${frame.className.substringAfterLast('.')}.${frame.methodName}:${frame.lineNumber}"
    }
}
