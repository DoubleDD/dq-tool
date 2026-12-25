package com.example.dq.service

import com.example.dq.model.TableStat
import com.example.dq.model.Tag
import com.example.dq.model.TagKind
import com.example.dq.repository.ScanRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDateTime

class TablePageAssemblerTest {
    private val tags = mapOf(
        "t1" to listOf(Tag(1, "管辖", "#000", TagKind.USER)),
        "t2" to listOf(Tag(2, "重点", "#111", TagKind.USER), Tag(1, "管辖", "#000", TagKind.USER)),
        "t3" to listOf(Tag(2, "重点", "#111", TagKind.USER)),
    )
    private val latest = mapOf(
        "t1" to ScanRepository.LatestScan(1, LocalDateTime.of(2026, 1, 1, 0, 0), 200, 5000, false),
        "t2" to ScanRepository.LatestScan(2, LocalDateTime.of(2026, 1, 2, 0, 0), 999, 100, true),
    )
    private val all = listOf(
        TableStat("t2", 0, 50, "及时 备注", ""),
        TableStat("t1", 100, 1000, "甲", ""),
        TableStat("t3", null, null, null, ""),
    )

    @Test
    fun `关键词匹配表名或注释且分页总数是筛选后数量`() {
        val r = TablePageAssembler.assemble(all, latest, emptyMap(), 1, 1, "备注", null, null, null, null, emptyList())
        assertEquals(1, r.total)
        assertEquals(listOf("t2"), r.items.map { it.name })
        val byName = TablePageAssembler.assemble(all, latest, emptyMap(), 1, 10, "T3", null, null, null, null, emptyList())
        assertEquals(listOf("t3"), byName.items.map { it.name })
    }

    @Test
    fun `数据筛选按有效行数：全量扫描优先，采样扫描仍用估算`() {
        val data = TablePageAssembler.assemble(all, latest, emptyMap(), 1, 10, null, null, null, "hasData", null, emptyList())
        assertEquals(listOf("t1"), data.items.map { it.name })
        val empty = TablePageAssembler.assemble(all, latest, emptyMap(), 1, 10, null, null, null, "noData", null, emptyList())
        assertEquals(listOf("t2", "t3"), empty.items.map { it.name })
    }

    @Test
    fun `按有效行数排序后切页且汇总不受筛选影响`() {
        val r = TablePageAssembler.assemble(all, latest, emptyMap(), 2, 2, null, "rows", "desc", null, null, emptyList())
        // t1=200(全量扫描覆盖), t2 是采样扫描仍用估算 0, t3 未知=-1
        assertEquals(listOf("t3"), r.items.map { it.name })
        assertEquals(3, r.total)
        assertEquals(3, r.tableCount)
        assertEquals(200, r.totalEstRows)
        assertEquals(5100, r.totalSizeBytes)
        assertEquals(2, r.emptyCount)
    }

    @Test
    fun `标记多选 OR 与单项 AND，allItems 返回筛选排序后的全部`() {
        val or = TablePageAssembler.assemble(all, latest, tags, 1, 10, null, null, null, null, null, listOf(1, 2))
        assertEquals(setOf("t1", "t2", "t3"), or.items.map { it.name }.toSet())
        val and = TablePageAssembler.assemble(all, latest, tags, 1, 10, null, null, null, null, 1, listOf(2))
        assertEquals(listOf("t2"), and.items.map { it.name })
        val allItems = TablePageAssembler.assemble(all, latest, emptyMap(), 9, 1, null, "name", "asc", null, null, emptyList(), true)
        assertEquals(listOf("t1", "t2", "t3"), allItems.items.map { it.name })
    }
}
