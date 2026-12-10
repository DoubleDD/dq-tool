package com.example.dq.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** 估算行数缺失时按体积反推,避免大表被当小表整表一条 SQL */
class ScanEstRowsFallbackTest {

    @Test
    fun `有估算行数时原样返回`() {
        assertEquals(500L, ScanService.effectiveEstRows(500L, 10L * 1024 * 1024 * 1024))
    }

    @Test
    fun `估算为0或空且体积够大时按体积反推`() {
        val size = 1024L * 1024 * 1024
        assertEquals(size / 100, ScanService.effectiveEstRows(0L, size))
        assertEquals(size / 100, ScanService.effectiveEstRows(null, size))
    }

    @Test
    fun `体积小或未知时保持0不分段`() {
        assertEquals(0L, ScanService.effectiveEstRows(0L, 1024L))
        assertEquals(0L, ScanService.effectiveEstRows(null, null))
    }
}
