package com.example.dq.repository

/** 模型数据访问主机白名单仓储(单表 ai_data_whitelist,host 为主键) */
class AiDataWhitelistRepository(private val jdbc: Jdbc) {

    /** 全部白名单主机(按 host 排序;存库前已归一为小写主机名/IP) */
    fun listHosts(): List<String> =
        jdbc.query("SELECT host FROM ai_data_whitelist ORDER BY host") { it.getString(1) }

    /** 整体替换白名单(同事务删旧插新;hosts 已由调用方归一/去重) */
    fun replaceAll(hosts: List<String>) {
        jdbc.tx { conn ->
            conn.createStatement().use { it.executeUpdate("DELETE FROM ai_data_whitelist") }
            if (hosts.isNotEmpty()) {
                conn.prepareStatement("INSERT INTO ai_data_whitelist(host) VALUES (?)").use { ps ->
                    for (host in hosts) {
                        ps.setString(1, host)
                        ps.addBatch()
                    }
                    ps.executeBatch()
                }
            }
        }
    }
}
