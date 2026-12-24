package com.example.dq.service

import com.example.dq.dialect.DialectFactory
import com.example.dq.model.AutoTagMode
import com.example.dq.model.ScanColumnView
import com.example.dq.model.TagSource
import com.example.dq.repository.ScanRepository
import com.example.dq.repository.TableDocRepository
import com.example.dq.repository.TagRepository
import com.example.dq.scan.ScanAiTracker
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 扫描后 AI 自动打标:表 DONE 后由 ChunkRunner 提交,独立守护线程池(2 worker)异步执行,绝不阻塞扫描 worker。
 * 入队/完成经 ScanAiTracker 计数:全部表终态且 AI 后续清零前,扫描任务保持 RUNNING 不收尾(进度封顶 99%)。
 * 上下文:表注释 / 字段注释 / AI 表描述;三者全空且表非空时,抽样业务数据(前 20 列、100 行、
 * 单元格截断 100 字符)一并发给大模型 —— 注意这超出了「只发元数据」的口径,复选框默认勾选即授权。
 * 候选标记只取 AI 类型的 USER 标记(MANUAL 人工用途标记不发给大模型);
 * 备份/临时表(表名 `_copy/_bak/_backup/_tmp` + 序号结尾,见 BackupTableRule)不参与 AI 打标:直接跳过不调大模型
 * 并清掉陈旧 AI 来源标记,由扫描系统联动打「备份表」标记(TagService.syncBackupTag);
 * 对已有标记的表按任务 autoTagMode 分支:SKIP 跳过(默认)/ APPEND 幂等追加(旧标记全保留)/
 * OVERWRITE 先删该表 AI 来源旧标记(不碰 MANUAL/SYSTEM)再落新标记,模型返回 NONE 即覆盖为空;
 * 未配置大模型、无候选标记时静默跳过;同一 job 内首次 LLM 调用失败后熔断,该 job 剩余表不再调用(内存 Set,不持久化)。
 */
class AutoTagService(
    private val aiConfigService: AiConfigService,
    aiService: AiService,
    private val tagService: TagService,
    private val tagRepo: TagRepository,
    private val scanRepo: ScanRepository,
    private val tableDocRepo: TableDocRepository,
    private val dataSourceService: DataSourceService,
    private val dialectFactory: DialectFactory,
    private val aiTracker: ScanAiTracker,
    /** 行级业务数据外发前的模型接口地址/白名单校验(仅生产装配注入;单测默认不启用) */
    private val endpointGuard: AiEndpointGuard? = null,
    /** LLM 调用点(AiService 是 final class,测试经此注入 fake);场景固定为自动打标,末参为扫描任务 id(用量统计关联) */
    private val chat: (AiConfigService.Config, String, String, Long?) -> String =
        { c, s, u, jobId -> aiService.chat(c, s, u, com.example.dq.model.AiScene.AUTO_TAG, jobId) },
) {

    private val executor = Executors.newFixedThreadPool(TAG_WORKERS) { r ->
        Thread(r, "dq-ai-tag-worker").apply { isDaemon = true }
    }

    /** 已熔断的任务(LLM 首次调用失败后,该 job 剩余表直接跳过) */
    private val disabledJobs = ConcurrentHashMap.newKeySet<Long>()

    /** 表 DONE 后由 ChunkRunner 调用;开关关闭或本 job 已熔断时直接忽略(不计数) */
    fun submit(jobId: Long, scanTableId: Long) {
        val job = scanRepo.findJob(jobId) ?: return
        if (!job.autoTag || disabledJobs.contains(jobId)) {
            return
        }
        aiTracker.taskSubmitted(jobId, ScanAiTracker.AiKind.TAG)
        executor.execute {
            try {
                runSafely(job, scanTableId)
            } finally {
                aiTracker.taskDone(jobId, ScanAiTracker.AiKind.TAG)
            }
        }
    }

    /** 队列任务体;internal 以便单测绕过队列同步驱动 */
    internal fun runSafely(job: ScanRepository.JobRow, scanTableId: Long) {
        if (disabledJobs.contains(job.id)) {
            return
        }
        try {
            autoTag(job, scanTableId)
        } catch (e: Exception) {
            log.warn("AI 自动打标失败 jobId={} scanTableId={}: {}", job.id, scanTableId, e.message)
        }
    }

    private fun autoTag(job: ScanRepository.JobRow, scanTableId: Long) {
        val table = scanRepo.findScanTable(scanTableId) ?: return
        val tableName = table.tableName ?: return
        // table_tag 的 db_name 空串兜底口径与空表标记联动一致
        val dbName = job.dbName ?: ""
        // 备份/临时表(表名 _copy/_bak/_backup/_tmp + 序号结尾,见 BackupTableRule):由扫描系统联动直接打
        // 「备份表」标记,不调大模型;顺手清掉历史扫描留下的 AI 来源标记(系统标记与人工标记不动)。
        // 判定不依赖大模型配置,故先于配置/候选检查,未配置大模型时同样清理陈旧 AI 标记
        if (BackupTableRule.isBackupTable(tableName)) {
            tagRepo.deleteAiTableTags(job.datasourceId, dbName, job.schemaName, tableName)
            log.debug("AI 自动打标跳过:备份表由系统联动打标 jobId={} table={}", job.id, tableName)
            return
        }
        val config = aiConfigService.findConfig()
        if (config == null) {
            log.debug("AI 自动打标跳过:未配置大模型 jobId={}", job.id)
            return
        }
        val guardDecision = endpointGuard?.check(config.baseUrl)
        if (guardDecision != null && !guardDecision.allowed) {
            // 接口地址不在默认允许范围且未登记白名单:整任务熔断,不调用模型、不读取抽样业务数据
            disabledJobs.add(job.id)
            log.warn("AI 自动打标跳过:{} jobId={} table={}", guardDecision.reason, job.id, tableName)
            return
        }
        val candidates = tagService.aiCandidates()
        if (candidates.isEmpty()) {
            log.debug("AI 自动打标跳过:无候选 AI 类型标记 jobId={}", job.id)
            return
        }
        // 不覆盖用户标记(SKIP 模式,默认):已有任一 USER 标记的表跳过(也避免重复扫描累积陈旧标记);
        // APPEND/OVERWRITE 模式不跳过,按任务 autoTagMode 分支处理旧标记
        if (job.autoTagMode == AutoTagMode.SKIP &&
            tagRepo.hasUserTag(job.datasourceId, dbName, job.schemaName, tableName)) {
            log.debug("AI 自动打标跳过:表已有 USER 标记 jobId={} table={}", job.id, tableName)
            return
        }
        val columns = scanRepo.listScanColumns(scanTableId)
        val doc = tableDocRepo.findBySchema(job.datasourceId, dbName, job.schemaName)[tableName]

        // 无文本基础(表注释/字段注释/AI 描述全空)且表非空时,抽样业务数据作分类上下文;
        // 抽样失败退化为仅表名/字段名,不影响打标流程
        var sampleRows = emptyList<List<String>>()
        val noText = table.comment.isNullOrBlank() && doc.isNullOrBlank() &&
                columns.all { it.columnComment.isNullOrBlank() }
        if (noText && (table.totalRows ?: 0L) > 0) {
            try {
                sampleRows = sampleRows(job, tableName, columns.mapNotNull { it.columnName })
            } catch (e: Exception) {
                log.warn("AI 自动打标抽样失败,退化为仅表名/字段名 jobId={} table={}: {}", job.id, tableName, e.message)
            }
        }

        val answer: String
        try {
            answer = chat(config, SYSTEM_PROMPT, buildClassifyPrompt(
                candidates.map { it.name to it.description }, tableName, table.comment, doc, columns, sampleRows), job.id)
        } catch (e: Exception) {
            disabledJobs.add(job.id)
            log.warn("AI 自动打标调用大模型失败,本任务剩余表跳过 jobId={} table={}: {}", job.id, tableName, e.message)
            return
        }
        // OVERWRITE:先清掉该表全部 AI 来源旧标记(不碰 MANUAL/SYSTEM),再按模型回答落新标记;
        // 模型返回 NONE/无匹配时即「覆盖为空」
        if (job.autoTagMode == AutoTagMode.OVERWRITE) {
            tagRepo.deleteAiTableTags(job.datasourceId, dbName, job.schemaName, tableName)
        }
        val tagName = parseTag(answer, candidates.map { it.name }) ?: return
        val tag = candidates.first { it.name == tagName }
        // 表已有同一标记(任意来源)时不重复打:MERGE 会把既有关系来源改写,保留原关系不动
        val currentTags = tagRepo.tableTagsBySchema(job.datasourceId, dbName, job.schemaName)[tableName].orEmpty()
        if (currentTags.any { it.id == tag.id }) {
            log.info("AI 自动打标 jobId={} table={} -> {}(表已有同标记,保留原关系)", job.id, tableName, tagName)
            return
        }
        tagRepo.ensureTableTag(tag.id, job.datasourceId, dbName, job.schemaName, tableName, TagSource.AI)
        log.info("AI 自动打标 jobId={} table={} -> {}", job.id, tableName, tagName)
    }

    /** 借连接抽样前 20 列、最多 100 行;单元格 toString 后截断 100 字符 */
    private fun sampleRows(job: ScanRepository.JobRow, tableName: String, columnNames: List<String>): List<List<String>> {
        val ds = dataSourceService.get(job.datasourceId)
        val dialect = dialectFactory.get(ds.dbType!!)
        val rows = ArrayList<List<String>>()
        dataSourceService.getConnection(job.datasourceId, job.dbName).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery(
                    dialect.sampleRowsSql(job.schemaName, tableName,
                        columnNames.take(MAX_SAMPLE_COLUMNS), SAMPLE_ROWS)
                ).use { rs ->
                    val colCount = rs.metaData.columnCount
                    while (rs.next()) {
                        val row = ArrayList<String>(colCount)
                        for (i in 1..colCount) {
                            row.add(truncate(rs.getObject(i)?.toString(), MAX_CELL_CHARS))
                        }
                        rows.add(row)
                    }
                }
            }
        }
        return rows
    }

    companion object {
        private val log = LoggerFactory.getLogger(AutoTagService::class.java)

        /** 打标 worker 数:与扫描并行推进,LLM 调用为长阻塞请求,2 并发与前端批量生成描述同口径 */
        const val TAG_WORKERS = 2

        /** 抽样口径:前 20 列、100 行、单元格截断 100 字符 */
        const val MAX_SAMPLE_COLUMNS = 20
        const val SAMPLE_ROWS = 100
        const val MAX_CELL_CHARS = 100

        /** 发给模型的字段数上限,与 AiService.MAX_PROMPT_COLUMNS 同口径 */
        const val MAX_PROMPT_COLUMNS = 100

        const val SYSTEM_PROMPT = "从给定标记列表中选择最合适的一个,只输出标记名本身;没有合适的输出 NONE。"

        /** 拼分类 prompt:候选标记清单(名字 + 可选描述)+ 表名/注释/AI 描述/字段 + 抽样数据 Markdown;纯函数便于单测 */
        @JvmStatic
        fun buildClassifyPrompt(
            candidateTags: List<Pair<String, String?>>,
            tableName: String,
            tableComment: String?,
            tableDoc: String?,
            columns: List<ScanColumnView>,
            sampleRows: List<List<String>>,
        ): String {
            val sb = StringBuilder()
            sb.append("候选标记(冒号后为标记描述,用于解释该标记的含义;无描述时只列名字):\n")
            for ((name, description) in candidateTags) {
                sb.append("- ").append(name)
                if (!description.isNullOrBlank()) {
                    sb.append(":").append(description)
                }
                sb.append('\n')
            }
            sb.append("\n表名:").append(tableName).append('\n')
            if (!tableComment.isNullOrBlank()) {
                sb.append("表注释:").append(tableComment).append('\n')
            }
            if (!tableDoc.isNullOrBlank()) {
                sb.append("表描述:").append(tableDoc).append('\n')
            }
            sb.append("字段(共 ").append(columns.size).append(" 个):\n")
            val limit = minOf(columns.size, MAX_PROMPT_COLUMNS)
            for (i in 0 until limit) {
                val c = columns[i]
                sb.append("- ").append(c.columnName)
                if (!c.columnType.isNullOrBlank()) {
                    sb.append(' ').append(c.columnType)
                }
                if (!c.columnComment.isNullOrBlank()) {
                    sb.append(" — ").append(c.columnComment)
                }
                sb.append('\n')
            }
            if (columns.size > limit) {
                sb.append("...(其余 ").append(columns.size - limit).append(" 个字段省略)\n")
            }
            if (sampleRows.isNotEmpty()) {
                val colCount = sampleRows[0].size
                val names = columns.take(MAX_SAMPLE_COLUMNS).mapNotNull { it.columnName }
                val header = if (names.size == colCount) names else (1..colCount).map { "col$it" }
                sb.append("抽样数据(前 ").append(sampleRows.size).append(" 行):\n")
                sb.append("| ").append(header.joinToString(" | ")).append(" |\n")
                sb.append("|").append(" --- |".repeat(colCount)).append('\n')
                for (row in sampleRows) {
                    sb.append("| ").append(row.joinToString(" | ") { cell(it) }).append(" |\n")
                }
            }
            sb.append("\n请从候选标记中选择最合适的一个,只输出标记名本身,不要输出描述或其他内容。")
            return sb.toString()
        }

        /** 解析模型回答:trim + 去引号后精确匹配候选标记;NONE 或无匹配返回 null(不打标) */
        @JvmStatic
        fun parseTag(answer: String, candidateTags: List<String>): String? {
            val a = answer.trim().trim('"', '\'', '“', '”').trim()
            if (a.equals("NONE", ignoreCase = true)) {
                return null
            }
            return candidateTags.firstOrNull { it == a }
        }

        /** Markdown 单元格转义:竖线与换行会破坏表格结构 */
        private fun cell(value: String): String =
            value.replace("|", "\\|").replace("\n", " ").replace("\r", " ")

        private fun truncate(s: String?, max: Int): String =
            if (s == null) "" else if (s.length <= max) s else s.substring(0, max)
    }
}
