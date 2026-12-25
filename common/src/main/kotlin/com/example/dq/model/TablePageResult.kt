package com.example.dq.model

/**
 * 表列表服务端分页响应:后端完成筛选/排序/切片,前端只拿当前页。
 * 汇总字段基于整个 schema(不受筛选影响),与页面顶部汇总条一致。
 */
data class TablePageResult(
    val items: List<TableStat>,
    /** 应用筛选后的总数(分页器 total) */
    val total: Int,
    /** 未筛选的整库表数量 */
    val tableCount: Int,
    val totalEstRows: Long,
    val totalSizeBytes: Long,
    val emptyCount: Int,
    val page: Int,
    val pageSize: Int,
)
