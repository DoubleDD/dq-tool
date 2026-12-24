package com.example.dq.util

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.sql.SQLException

/** DPA SQL 执行通道 WebSocket 预检:URL 口径与握手失败的可诊断错误 */
class DpaWebSocketProbeTest {

    @Test
    fun `HTTP 基址转成驱动同款 ws 或 wss SQL 端点`() {
        assertEquals(
            URI.create("ws://172.30.13.177:30095/x-bigdata-os-service/engines/sql"),
            DpaWebSocketProbe.sqlWebSocketUri("http://172.30.13.177:30095/"))
        assertEquals(
            URI.create("wss://dpa.example.com:443/x-bigdata-os-service/engines/sql"),
            DpaWebSocketProbe.sqlWebSocketUri("https://dpa.example.com:443"))
    }

    @Test
    fun `非 101 握手失败抛带防火墙排查提示的 SQLException`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/x-bigdata-os-service/engines/sql") { exchange ->
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
        }
        server.start()
        try {
            val port = server.address.port
            val ex = assertThrows(SQLException::class.java) {
                DpaWebSocketProbe.probe(
                    DpaWebSocketProbe.sqlWebSocketUri("http://127.0.0.1:$port"))
            }
            val message = ex.message.orEmpty()
            assertTrue(message.contains("WebSocket") && message.contains("握手失败"), message)
            assertTrue(message.contains("防火墙"), message)
            assertTrue(message.contains("/x-bigdata-os-service/engines/sql"), message)
        } finally {
            server.stop(0)
        }
    }
}
