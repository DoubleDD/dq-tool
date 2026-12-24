package com.example.dq.util

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.sql.Driver
import java.util.ServiceLoader

/**
 * 数据中台 dpa-jdbc 驱动经 dpa-jdbc-shaded 子工程 Shadow 重定位后可用，
 * 且不与 dq-tool 自带的 Jackson 2.20 冲突。
 */
class DpaJdbcShadedJarTest {

    @Test
    fun `驱动经 ServiceLoader 注册并识别 jdbc yunli URL`() {
        val drivers = ServiceLoader.load(Driver::class.java).map { it.javaClass.name }
        assertThat(drivers).contains("com.yunli.dpa.jdbc.Driver", "com.yunli.jdbc.Driver")

        val driver = ServiceLoader.load(Driver::class.java)
            .first { it.javaClass.name == "com.yunli.dpa.jdbc.Driver" }
        assertThat(driver.acceptsURL("jdbc:yunli://localhost:1234")).isTrue()
    }

    @Test
    fun `驱动内嵌 Jackson 已重定位且内核 Jackson 2_20 不受影响`() {
        val hostVersion = ObjectMapper().version()
        assertThat(hostVersion.majorVersion).isEqualTo(2)
        assertThat(hostVersion.minorVersion).isEqualTo(20)
        assertThat(ObjectMapper::class.java.protectionDomain.codeSource.location.toString())
            .contains("jackson-databind")
            .doesNotContain("dpa-jdbc")

        assertThat(Class.forName("com.yunli.dpa.shaded.jackson.databind.ObjectMapper")).isNotNull()

        val mapperField = Class.forName("com.yunli.jdbc.util.JsonUtil").getDeclaredField("MAPPER")
        assertThat(mapperField.type.name).isEqualTo("com.yunli.dpa.shaded.jackson.databind.ObjectMapper")

        val jsonUtil = Class.forName("com.yunli.jdbc.util.JsonUtil")
        val json = jsonUtil.getMethod("writeValueAsString", Any::class.java)
            .invoke(null, mapOf("a" to 1, "b" to "x")) as String
        assertThat(json).isEqualTo("{\"a\":1,\"b\":\"x\"}")
    }
}
