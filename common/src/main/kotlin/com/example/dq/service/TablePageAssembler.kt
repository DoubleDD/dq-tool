package com.example.dq.service

import com.example.dq.model.TablePageResult
import com.example.dq.model.TableStat
import com.example.dq.model.Tag
import com.example.dq.repository.ScanRepository

/**
 * 表列表的服务端筛选/排序/分页(与前端旧口径逐项对齐):
 * - 搜索:trim + 小写,匹配表名或注释的 includes
 * - 数据筛选:有效行数(已全量扫描的 totalRows 优先,否则 estRows) > 0 / <= 0
 * - 标记筛选:filterTagId 单项 AND selectedTagIds 多选 OR;两者同时存在时都要命中
 * - 排序:name / rows / size / scanTime,排序针对「筛选后全量」再做切片
 */
internal object TablePageAssembler {
    fun assemble(
        allTables: List<TableStat>,
        latest: Map<String, ScanRepository.LatestScan>,
        tagsByTable: Map<String, List<Tag>>,
        page: Int,
        pageSize: Int,
        keyword: String?,
        sortField: String?,
        sortOrder: String?,
        dataFilter: String?,
        filterTagId: Long?,
        tagIds: List<Long>,
        allItems: Boolean = false,
    ): TablePageResult {
        fun rowsOf(t: TableStat): Long? {
            val s = latest[t.name]
            return if (s != null && !s.sampled && s.totalRows != null) s.totalRows else t.estRows
        }
        fun sizeOf(t: TableStat): Long? = latest[t.name]?.sizeBytes ?: t.sizeBytes

        var filtered = allTables
        when (dataFilter) {
            "hasData" -> filtered = filtered.filter { (rowsOf(it) ?: 0L) > 0L }
            "noData" -> filtered = filtered.filter { (rowsOf(it) ?: 0L) <= 0L }
        }
        if (filterTagId != null) {
            filtered = filtered.filter { t ->
                tagsByTable[t.name].orEmpty().any { it.id == filterTagId }
            }
        }
        if (tagIds.isNotEmpty()) {
            val ids = tagIds.toSet()
            filtered = filtered.filter { t ->
                tagsByTable[t.name].orEmpty().any { it.id in ids }
            }
        }
        val kw = keyword?.trim()?.lowercase().orEmpty()
        if (kw.isNotEmpty()) {
            filtered = filtered.filter { t ->
                (t.name ?: "").lowercase().contains(kw) || (t.comment ?: "").lowercase().contains(kw)
            }
        }

        val comparator = when (sortField) {
            "rows" -> compareBy<TableStat> { rowsOf(it) ?: -1L }
            "size" -> compareBy<TableStat> { sizeOf(it) ?: -1L }
            "scanTime" -> Comparator<TableStat> { a, b ->
                val fa = latest[a.name]?.finishedAt
                val fb = latest[b.name]?.finishedAt
                when {
                    fa == null && fb == null -> 0
                    fa == null -> -1
                    fb == null -> 1
                    else -> fa.compareTo(fb)
                }
            }
            else -> Comparator { a, b -> (a.name ?: "").compareTo(b.name ?: "", ignoreCase = true) }
        }
        val sorted = if (sortOrder.equals("desc", ignoreCase = true) || sortOrder.equals("descending", ignoreCase = true)) {
            filtered.sortedWith(comparator.reversed())
        } else {
            filtered.sortedWith(comparator)
        }

        val total = sorted.size
        val safePageSize = pageSize.coerceIn(1, 500)
        val lastPage = if (total == 0) 1 else (total + safePageSize - 1) / safePageSize
        val safePage = page.coerceAtLeast(1).coerceAtMost(lastPage)
        val items = if (allItems) {
            sorted
        } else {
            val from = (safePage - 1) * safePageSize
            if (from >= total) emptyList() else sorted.subList(from, minOf(from + safePageSize, total)).toList()
        }

        return TablePageResult(
            items = items,
            total = total,
            tableCount = allTables.size,
            totalEstRows = allTables.sumOf { rowsOf(it) ?: 0L },
            totalSizeBytes = allTables.sumOf { sizeOf(it) ?: 0L },
            emptyCount = allTables.count { (rowsOf(it) ?: 0L) <= 0L },
            page = safePage,
            pageSize = if (allItems) items.size else safePageSize,
        )
    }
}
