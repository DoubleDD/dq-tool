package com.example.dq.model

/** 模型数据访问主机白名单回显(仅隐蔽入口/接口使用,不随普通 AI 配置回显) */
data class AiDataWhitelistView(val hosts: List<String>)

/** 模型数据访问主机白名单保存入参:整体替换;空列表=清空白名单 */
data class AiDataWhitelistRequest(val hosts: List<String>? = null)
