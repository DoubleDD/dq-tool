package com.example.dq.service

import com.example.dq.repository.AiDataWhitelistRepository
import java.net.InetAddress
import java.net.URI

/**
 * 大模型接口地址的数据访问校验(仅用于可能携带行级业务数据的 3 个调用点:
 * 扫描后 AI 自动打标、数据比对残余对象归一化补配、同名对象二轮消歧)。
 *
 * 默认放行范围(视为内部安全地址):
 * - RFC1918 私网 IPv4:10.0.0.0/8(A 类)、172.16.0.0/12(B 类)、192.168.0.0/16(C 类)。
 * 本机回环(127.0.0.0/8、::1、localhost)不算默认安全:回环地址可能是本机代理,流量最终仍会出网;
 * 其余地址(公网 IP/域名、链路本地等)默认禁止读取业务数据;
 * 由技术支持在 AI 配置页的隐蔽入口登记白名单主机(主机名或 IP,忽略端口/路径)后放行。
 * 域名按全部解析结果判定:全部属于默认安全地址才默认放行,任一非安全地址即拦截;
 * 白名单按主机名匹配且优先于地址解析(已登记主机不依赖 DNS 结果)。
 */
class AiEndpointGuard(private val whitelistRepository: AiDataWhitelistRepository) {

    /** 校验结论:allowed=false 时 reason 可直接展示/落日志;via 仅作诊断说明 */
    data class Decision(val allowed: Boolean, val reason: String? = null, val via: String? = null)

    /** 校验 baseUrl 是否允许发起携带(或可能携带)行级业务数据的模型调用 */
    fun check(baseUrl: String?): Decision {
        val raw = baseUrl?.trim().orEmpty()
        if (raw.isEmpty()) return Decision(false, "模型接口地址为空,无法确认服务位置")
        val uri = try {
            URI(raw)
        } catch (e: Exception) {
            return Decision(false, "模型接口地址格式无效,已禁止发送业务数据")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return Decision(false, "模型接口地址仅支持 http/https,已禁止发送业务数据")
        }
        val host = canonicalHost(uri.host)
            ?: return Decision(false, "模型接口地址缺少有效主机名,已禁止发送业务数据")
        if (host in whitelistRepository.listHosts().map { it.lowercase() }.toSet()) {
            return Decision(true, via = "白名单")
        }
        val addresses = try {
            InetAddress.getAllByName(host).toList()
        } catch (e: Exception) {
            return Decision(false,
                "模型接口地址「$host」无法确认属于内网私网地址且未加入数据外发白名单,已禁止发送业务数据")
        }
        if (addresses.isEmpty() || !addresses.all { isDefaultAllowedAddress(it) }) {
            return Decision(false,
                "模型接口地址「$host」不是内网私网地址且未加入数据外发白名单,已禁止发送业务数据")
        }
        return Decision(true, via = "私网地址")
    }

    /** 校验不通过时抛 IllegalStateException(消息含拦截原因) */
    fun requireAllowed(baseUrl: String?): Decision {
        val decision = check(baseUrl)
        if (!decision.allowed) throw IllegalStateException(decision.reason ?: "模型接口地址不允许发送业务数据")
        return decision
    }

    /** 当前白名单主机列表(归一格式,按主机名排序) */
    fun listWhitelist(): List<String> = whitelistRepository.listHosts()

    /** 整体替换白名单:接受主机名/IP/host:port/完整 URL,只保留规范化主机名并去重 */
    fun replaceWhitelist(rawHosts: List<String>): List<String> {
        val normalized = LinkedHashSet<String>()
        for (raw in rawHosts) {
            val text = raw.trim()
            if (text.isEmpty()) continue
            normalized.add(normalizeEntry(text))
        }
        whitelistRepository.replaceAll(normalized.toList())
        return whitelistRepository.listHosts()
    }

    companion object {
        private const val MAX_HOST_LENGTH = 255

        /** 主机名归一:去首尾空白、方括号、末尾点,统一小写;空/含空白/超长返回 null */
        fun canonicalHost(host: String?): String? {
            val h = host?.trim()?.removeSurrounding("[", "]")?.trimEnd('.')?.lowercase()
            return h?.takeIf { it.isNotEmpty() && it.length <= MAX_HOST_LENGTH && it.none { c -> c.isWhitespace() } }
        }

        /**
         * 白名单条目归一:接受主机名、IP、host:port 或完整 URL(如 https://api.deepseek.com/v1),
         * 只保留主机名/IP(小写,忽略端口与路径);不支持通配符。
         */
        fun normalizeEntry(raw: String): String {
            val text = raw.trim()
            require(text.isNotEmpty()) { "白名单主机不能为空" }
            require(!text.contains('*')) { "白名单不支持通配符: $text" }
            val uri = try {
                URI(if (text.contains("://")) text else "http://$text")
            } catch (e: Exception) {
                throw IllegalArgumentException("白名单地址无效: $text")
            }
            return canonicalHost(uri.host) ?: throw IllegalArgumentException("白名单地址无效: $text")
        }

        /**
         * 默认放行地址:仅 RFC1918 私网 IPv4
         * (10.0.0.0/8、172.16.0.0/12、192.168.0.0/16;兼容 IPv4 映射 IPv6)。
         * 回环/链路本地/公网等一律不放行(回环可能是转发到公网的本地代理)。
         */
        fun isDefaultAllowedAddress(address: InetAddress): Boolean {
            val bytes = address.address
            val v4: ByteArray? = when {
                bytes.size == 4 -> bytes
                bytes.size == 16 &&
                    (0 until 10).all { bytes[it] == 0.toByte() } &&
                    bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte() ->
                    bytes.copyOfRange(12, 16)
                else -> null
            }
            if (v4 == null) return false
            val b0 = v4[0].toInt() and 0xff
            val b1 = v4[1].toInt() and 0xff
            return when (b0) {
                10 -> true
                172 -> b1 in 16..31
                192 -> b1 == 168
                else -> false
            }
        }
    }
}
