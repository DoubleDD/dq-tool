package com.example.dq.util

import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 数据中台 SQL 执行通道(WebSocket)连通性预检。
 *
 * dpa-jdbc 的 HTTP 登录/元数据 REST 与 SQL WebSocket 是两条独立链路:现场防火墙只放行 HTTP(S)、
 * 拦住 ws(s) 时,JDBC 连接测试仍会成功,但第一次真正执行 SQL(扫描/预览/SQL 控制台/比对)会卡在
 * WebSocket 握手。这里按驱动同样的方式向 `/x-bigdata-os-service/engines/sql` 发一次短超时握手,
 * 失败直接抛带排查提示的 SQLException,避免「测试连接成功、读取时超时」的误导。
 */
object DpaWebSocketProbe {

    private const val SQL_WS_PATH = "/x-bigdata-os-service/engines/sql"
    private const val TIMEOUT_SECONDS = 5L

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
        .build()

    /** 测试连接成功后调用;连接服务端 WebSocket 握手(101)即成功,随后主动断开 */
    fun probe(conn: Connection, datasourceId: Long? = null) {
        probe(sqlWebSocketUri(conn), datasourceId)
    }

    internal fun probe(uri: URI, datasourceId: Long? = null) {
        val started = System.nanoTime()
        DpaJdbcLog.logger.info(
            "DPA JDBC WebSocket 握手开始: datasourceId={} endpoint={}",
            datasourceId?.toString() ?: "-", uri)
        val future = client.newWebSocketBuilder()
            .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .buildAsync(uri, object : WebSocket.Listener {})
        val socket = try {
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            future.cancel(true)
            if (e is InterruptedException) Thread.currentThread().interrupt()
            val cause = rootCause(e)
            val detail = if (e is TimeoutException) {
                "${TIMEOUT_SECONDS}s 内未完成握手"
            } else {
                cause.message ?: cause.javaClass.simpleName
            }
            val message = "数据中台 SQL 执行通道(WebSocket)不可用: $uri 握手失败($detail)。" +
                "请确认现场防火墙/代理放行了该 host:port 的 ws(s) 协议(HTTP Upgrade: websocket);" +
                "HTTP 登录和元数据 REST 可用不代表 SQL 可以执行。"
            DpaJdbcLog.logger.warn(
                "DPA JDBC WebSocket 握手失败: datasourceId={} endpoint={} 耗时={}ms: {}",
                datasourceId?.toString() ?: "-", uri,
                (System.nanoTime() - started) / 1_000_000, detail, e)
            throw SQLException(message, e)
        }
        runCatching { socket.abort() }
        DpaJdbcLog.logger.info(
            "DPA JDBC WebSocket 握手成功: datasourceId={} endpoint={} 耗时={}ms",
            datasourceId?.toString() ?: "-", uri,
            (System.nanoTime() - started) / 1_000_000)
    }

    /** 从已建立的 dpa-jdbc 连接取 getHttpUri(),再按驱动相同端点拼 ws:// 或 wss:// */
    internal fun sqlWebSocketUri(conn: Connection): URI {
        val cls = try {
            Class.forName("com.yunli.jdbc.YunliConnection")
        } catch (e: Exception) {
            throw SQLException("无法加载 dpa-jdbc 连接类: ${e.message}", e)
        }
        val uri = try {
            cls.getMethod("getHttpUri").invoke(conn.unwrap(cls)) as URI
        } catch (e: Exception) {
            throw SQLException("读取数据中台 HTTP 地址失败: ${e.message}", e)
        }
        return sqlWebSocketUri(uri.toString())
    }

    internal fun sqlWebSocketUri(httpBase: String): URI {
        val base = httpBase.trimEnd('/')
        val wsBase = when {
            base.startsWith("https://", ignoreCase = true) -> "wss://" + base.substring("https://".length)
            base.startsWith("http://", ignoreCase = true) -> "ws://" + base.substring("http://".length)
            else -> throw IllegalArgumentException("数据中台地址不是 http(s): $httpBase")
        }
        return URI.create(wsBase + SQL_WS_PATH)
    }

    private fun rootCause(e: Throwable): Throwable {
        var cur = e
        var guard = 0
        while ((cur is ExecutionException || cur is CompletionException) &&
            cur.cause != null && guard++ < 8) {
            cur = cur.cause!!
        }
        return cur
    }
}
