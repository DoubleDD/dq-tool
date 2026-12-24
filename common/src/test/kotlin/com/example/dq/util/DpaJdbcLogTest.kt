package com.example.dq.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** DPA 连接日志的脱敏与调用方定位 */
class DpaJdbcLogTest {

    @Test
    fun `JDBC URL 日志只保留定位信息并脱敏内嵌口令与敏感参数`() {
        val plain = "jdbc:yunli://172.30.13.177:30095?engine=mpp&SSL=false"
        assertEquals(plain, DpaJdbcLog.maskJdbcUrl(plain))

        val masked = DpaJdbcLog.maskJdbcUrl(
            "jdbc:mysql://user:secret@db.example:3306/app?user=u&password=p%40ss&token=abc&SSL=true")
        assertEquals(
            "jdbc:mysql://***@db.example:3306/app?user=u&password=***&token=***&SSL=true",
            masked)
        assertFalse(masked.contains("secret") || masked.contains("p%40ss") || masked.contains("abc"))
        assertEquals("-", DpaJdbcLog.maskJdbcUrl(null))
        assertEquals("-", DpaJdbcLog.maskJdbcUrl("  "))
    }

    @Test
    fun `调用方定位跳过日志工具类自身`() {
        val caller = DpaJdbcLog.caller()
        assertTrue(caller.contains("DpaJdbcLogTest"), caller)
        assertFalse(caller.startsWith("DpaJdbcLog."), caller)
    }

    @Test
    fun `专用日志出口使用独立 logger 名称`() {
        assertEquals("com.example.dq.dpa.jdbc", DpaJdbcLog.LOGGER_NAME)
        assertEquals(DpaJdbcLog.LOGGER_NAME, DpaJdbcLog.logger.name)
    }
}
