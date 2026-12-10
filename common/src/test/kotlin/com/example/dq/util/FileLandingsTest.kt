package com.example.dq.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class FileLandingsTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `文件名清洗非法字符与Windows尾随空格句点`() {
        assertEquals("表列表-a_b_c.xlsx", FileLandings.sanitizeFileName("foo/bar\\表列表-a:b*c.xlsx"))
        assertEquals("report_name", FileLandings.sanitizeFileName(" report?name. . "))
        assertEquals("download", FileLandings.sanitizeFileName("..."))
        assertEquals("download", FileLandings.sanitizeFileName(null))
    }

    @Test
    fun `顺延编号后缀剥离还原原文件名`() {
        assertEquals("表列表-hyd-ln.sh_hyd.xlsx", FileLandings.stripNumberedSuffix("表列表-hyd-ln.sh_hyd (1).xlsx"))
        assertEquals("dq-scan-latest-sh_hyd.xlsx", FileLandings.stripNumberedSuffix("dq-scan-latest-sh_hyd (12).xlsx"))
        assertEquals("download", FileLandings.stripNumberedSuffix("download (2)"))
        assertNull(FileLandings.stripNumberedSuffix("表列表-hyd-ln.sh_hyd.xlsx"))
    }

    @Test
    fun `目标未存在但杀软瞬时占用临时文件时短暂重试成功`() {
        val tmp = dir.resolve("a.xlsx.part")
        Files.writeString(tmp, "new-data")
        var attempts = 0
        val landed = FileLandings.moveWithFallback(tmp, dir, "a.xlsx") { src, dst ->
            attempts++
            if (attempts < 3) {
                throw AccessDeniedException(src.toString(), dst.toString(), "拒绝访问。 (os error 5)")
            }
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
        }
        assertEquals(dir.resolve("a.xlsx"), landed)
        assertEquals("new-data", Files.readString(landed))
        assertEquals(3, attempts)
        assertFalse(Files.exists(tmp))
    }

    @Test
    fun `同名目标被Excel占用时自动顺延编号且不覆盖被锁文件`() {
        val locked = dir.resolve("表列表-sh_hyd.xlsx")
        val locked1 = dir.resolve("表列表-sh_hyd (1).xlsx")
        Files.writeString(locked, "old-0")
        Files.writeString(locked1, "old-1")

        val tmp = dir.resolve("表列表-sh_hyd.xlsx.1234.part")
        Files.writeString(tmp, "fresh")

        // 模拟原文件与 (1) 均正被 Excel 独占打开,move 到这两个路径抛 AccessDeniedException
        val landed = FileLandings.moveWithFallback(tmp, dir, "表列表-sh_hyd.xlsx") { src, dst ->
            if (dst == locked || dst == locked1) {
                throw AccessDeniedException(src.toString(), dst.toString(), "拒绝访问。 (os error 5)")
            }
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
        }
        assertEquals(dir.resolve("表列表-sh_hyd (2).xlsx"), landed)
        assertEquals("fresh", Files.readString(landed))
        assertEquals("old-0", Files.readString(locked))
        assertEquals("old-1", Files.readString(locked1))
        assertFalse(Files.exists(tmp))
    }

    @Test
    fun `不可恢复失败时清理part半成品`() {
        val tmp = dir.resolve("fail.xlsx.part")
        Files.writeString(tmp, "partial")
        assertThrows(FileSystemException::class.java) {
            FileLandings.moveWithFallback(tmp, dir, "fail.xlsx") { src, dst ->
                throw AccessDeniedException(src.toString(), dst.toString(), "disk denied")
            }
        }
        assertFalse(Files.exists(tmp))
        assertTrue(Files.exists(dir))
    }
}
