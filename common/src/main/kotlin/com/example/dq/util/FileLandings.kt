package com.example.dq.util

import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 导出文件原子落盘工具(Windows 兼容加固):
 * 1. 文件名清洗各平台非法字符(`\/:*?"<>|`、控制字符、Windows 尾随空格/句点);
 * 2. `.part` 写完并关闭句柄后再 move 到正式文件:
 *    - 目标不存在却报 FileSystemException/AccessDeniedException(常见于 Windows 杀软/EDR 在关闭句柄瞬间扫描 `.part`):短暂退避重试;
 *    - 目标已存在且报 FileSystemException/AccessDeniedException(常见于上次导出的同名 Excel/Word 正被 Excel/WPS 打开独占锁定,
 *      Windows `MoveFileExW(MOVEFILE_REPLACE_EXISTING)` 会返回 `ERROR_ACCESS_DENIED (os error 5)`):
 *      短暂重试一次后自动顺延为 `文件名 (1).xlsx`、`文件名 (2).xlsx` 落盘,不阻断本次导出;
 * 3. 任何不可恢复异常均兜底清理 `.part` 半成品。
 */
object FileLandings {

    private val log = LoggerFactory.getLogger(javaClass)
    private val ILLEGAL_CHARS = Regex("[\\\\/:*?\"<>|\\x00-\\x1F]")
    private val NUMBERED_SUFFIX = Regex("^(.*) \\((\\d+)\\)(\\.[^.]+)?$")
    private val RETRY_DELAYS_MS = longArrayOf(50L, 100L, 150L, 200L)

    /** 清洗文件名:剥离路径分隔符、替换非法字符为 `_`、去掉 Windows 不允许的尾随空格/句点 */
    fun sanitizeFileName(raw: String?, fallback: String = "download"): String {
        val base = (raw ?: "")
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(ILLEGAL_CHARS, "_")
            .trim()
            .trimEnd('.', ' ')
        return base.ifEmpty { fallback }
    }

    /**
     * 把已写完并关闭的临时文件 [tmp] 移入目录 [dir] 下的期望文件名 [desiredName],返回最终落盘路径。
     * [mover] 默认 `Files.move(..., REPLACE_EXISTING)`,暴露参数供单测在非 Windows 平台模拟文件占用异常。
     */
    @JvmOverloads
    fun moveWithFallback(
        tmp: Path,
        dir: Path,
        desiredName: String,
        mover: (Path, Path) -> Unit = { src, dst -> Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING) },
    ): Path {
        val cleanName = sanitizeFileName(desiredName)
        val target = dir.resolve(cleanName)
        try {
            if (!Files.exists(target)) {
                return moveNewWithRetry(tmp, target, mover)
            }
            // 目标已存在:优先尝试原地覆盖;撞上杀软瞬时占用先等一次,仍被占用(如 Excel/WPS 正打开该文件)则顺延编号
            try {
                mover(tmp, target)
                return target
            } catch (first: FileSystemException) {
                sleepQuietly(80L)
                try {
                    mover(tmp, target)
                    return target
                } catch (second: FileSystemException) {
                    val alt = moveToNumbered(tmp, dir, cleanName, mover)
                    log.info("导出目标文件被占用({}),已自动改存为: {} -> {}",
                        second.javaClass.simpleName, target.fileName, alt.fileName)
                    return alt
                }
            }
        } catch (e: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw e
        }
    }

    /** 若文件名形如 `xxx (1).xlsx`,还原出原始名 `xxx.xlsx`(供导出中心 landed 关联点击时登记的原文件名);否则返回 null */
    fun stripNumberedSuffix(fileName: String): String? {
        val m = NUMBERED_SUFFIX.matchEntire(fileName) ?: return null
        val stem = m.groupValues[1]
        val ext = m.groupValues[3]
        return if (stem.isEmpty()) null else "$stem$ext"
    }

    /** 拆分为 (主文件名, 含点的扩展名):`.env` 视为主文件名 `.env` + 空扩展名,`a.tar.gz` 按最后一个点切 `.gz` */
    internal fun splitNameAndExt(fileName: String): Pair<String, String> {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0 && dot < fileName.length - 1) {
            fileName.substring(0, dot) to fileName.substring(dot)
        } else {
            fileName to ""
        }
    }

    private fun moveNewWithRetry(tmp: Path, target: Path, mover: (Path, Path) -> Unit): Path {
        var last: FileSystemException? = null
        for (attempt in 0..RETRY_DELAYS_MS.size) {
            try {
                mover(tmp, target)
                return target
            } catch (e: FileSystemException) {
                last = e
                if (attempt < RETRY_DELAYS_MS.size) {
                    sleepQuietly(RETRY_DELAYS_MS[attempt])
                }
            }
        }
        throw last!!
    }

    private fun moveToNumbered(tmp: Path, dir: Path, cleanName: String, mover: (Path, Path) -> Unit): Path {
        val (stem, ext) = splitNameAndExt(cleanName)
        var lastError: IOException? = null
        for (i in 1..999) {
            val candidate = dir.resolve("$stem ($i)$ext")
            // 优先选尚未占用的新名字;若该编号文件也存在但未被锁,也可覆盖;仍被锁则继续试下一个编号
            if (Files.exists(candidate)) {
                try {
                    mover(tmp, candidate)
                    return candidate
                } catch (e: FileSystemException) {
                    lastError = e
                    continue
                }
            }
            return moveNewWithRetry(tmp, candidate, mover)
        }
        throw AccessDeniedException(dir.resolve(cleanName).toString(), null,
            lastError?.message ?: "同名导出文件均被占用,请先关闭已打开的导出文件后重试")
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
