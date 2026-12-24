package com.example.dq.service

import com.example.dq.repository.AiDataWhitelistRepository
import com.example.dq.repository.Jdbc
import com.example.dq.repository.SchemaInit
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetAddress

/** 模型接口地址数据访问校验:默认仅 RFC1918 私网放行、其他地址(含回环)拦截、白名单归一与放行 */
class AiEndpointGuardTest {

    private lateinit var guard: AiEndpointGuard

    @BeforeEach
    fun setUp() {
        val ds = JdbcDataSource()
        ds.setURL("jdbc:h2:mem:ai-endpoint-guard-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1")
        ds.user = "sa"
        SchemaInit.run(ds)
        guard = AiEndpointGuard(AiDataWhitelistRepository(Jdbc(ds)))
    }

    @Test
    fun `私网地址默认放行`() {
        for (url in listOf(
            "http://10.0.0.8:8000/v1",
            "http://10.255.255.254:8000/v1",
            "http://172.16.0.1:8000/v1",
            "http://172.31.255.254:8000/v1",
            "http://192.168.100.11:30001/v1",
            "http://192.168.0.1",
            "https://192.168.255.254/v1",
        )) {
            val decision = guard.check(url)
            assertTrue(decision.allowed, "$url 应默认放行: ${decision.reason}")
        }
    }

    @Test
    fun `非私网地址默认拦截`() {
        for (url in listOf(
            "http://203.0.113.10:8000/v1",
            "http://172.15.255.254:8000/v1",
            "http://172.32.0.1:8000/v1",
            "http://192.169.1.1:8000/v1",
            "http://169.254.1.1/v1",
            // 回环可能是本机代理(最终转发公网),不算默认安全
            "http://127.0.0.1:11434/v1",
            "http://localhost:11434/v1",
            "http://[::1]:11434/v1",
        )) {
            val decision = guard.check(url)
            assertFalse(decision.allowed, "$url 不应默认放行")
            assertTrue(decision.reason!!.contains("内网私网地址且未加入数据外发白名单"), decision.reason)
        }
    }

    @Test
    fun `格式非法或非http地址拦截`() {
        assertFalse(guard.check("").allowed)
        assertFalse(guard.check("not a url").allowed)
        assertFalse(guard.check("ftp://192.168.1.1/v1").allowed)
        assertFalse(guard.check("http:///no-host").allowed)
    }

    @Test
    fun `白名单条目归一为小写主机并支持URL端口与IPv6`() {
        val saved = guard.replaceWhitelist(listOf(
            "https://api.deepseek.com/v1",
            " 203.0.113.10:8000 ",
            "API.DEEPSEEK.COM",
            "[::1]",
            "https://api.deepseek.com/other",
            " ",
        ))
        assertEquals(setOf("api.deepseek.com", "203.0.113.10", "::1"), saved.toSet())
        assertEquals(3, saved.size)
        // 白名单主机优先于 DNS 解析:无需真实公网 DNS 即可放行
        val publicDomain = guard.check("https://api.deepseek.com/v1")
        assertTrue(publicDomain.allowed, publicDomain.reason)
        assertEquals("白名单", publicDomain.via)
        val publicIp = guard.check("http://203.0.113.10:8000/v1")
        assertTrue(publicIp.allowed, publicIp.reason)
        assertEquals("白名单", publicIp.via)
        // 回环同样需显式登记白名单后才放行
        val loopback = guard.check("http://[::1]:11434/v1")
        assertTrue(loopback.allowed, loopback.reason)
        assertEquals("白名单", loopback.via)
        assertFalse(guard.check("http://203.0.113.11:8000/v1").allowed)
        // 清空白名单后恢复默认拦截
        assertTrue(guard.replaceWhitelist(emptyList()).isEmpty())
        assertFalse(guard.check("http://203.0.113.10:8000/v1").allowed)
    }

    @Test
    fun `白名单拒绝通配符和非法条目`() {
        assertThrows(IllegalArgumentException::class.java) { guard.replaceWhitelist(listOf("*")) }
        assertThrows(IllegalArgumentException::class.java) { guard.replaceWhitelist(listOf("*.deepseek.com")) }
        assertThrows(IllegalArgumentException::class.java) { guard.replaceWhitelist(listOf("http://")) }
        assertTrue(guard.listWhitelist().isEmpty())
    }

    @Test
    fun `IPv4映射IPv6按IPv4判断`() {
        assertTrue(AiEndpointGuard.isDefaultAllowedAddress(InetAddress.getByName("::ffff:10.1.2.3")))
        assertTrue(AiEndpointGuard.isDefaultAllowedAddress(InetAddress.getByName("::ffff:172.20.1.2")))
        assertTrue(AiEndpointGuard.isDefaultAllowedAddress(InetAddress.getByName("::ffff:192.168.1.5")))
        assertFalse(AiEndpointGuard.isDefaultAllowedAddress(InetAddress.getByName("::ffff:203.0.113.10")))
        assertFalse(AiEndpointGuard.isDefaultAllowedAddress(InetAddress.getByName("::ffff:127.0.0.1")))
        assertFalse(AiEndpointGuard.isDefaultAllowedAddress(InetAddress.getByName("::ffff:172.32.1.1")))
        assertFalse(AiEndpointGuard.isDefaultAllowedAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(AiEndpointGuard.isDefaultAllowedAddress(InetAddress.getByName("::1")))
    }
}
