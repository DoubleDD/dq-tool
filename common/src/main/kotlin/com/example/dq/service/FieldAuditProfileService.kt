package com.example.dq.service

import com.example.dq.model.*
import com.example.dq.repository.FieldAuditProfileRepository
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.slf4j.LoggerFactory

/**
 * 字段规范检查规则方案(Profile)管理服务:
 * - 启动确保内置默认方案存在(幂等);
 * - 支持用户自定义多套规则方案、编辑内置规则覆盖、增删自定义规则(REGEX/NAME_TYPE_LINK/AI_TEXT)、
 *   一键单条/整体恢复默认、在线沙箱试跑、JSON 导入导出。
 */
class FieldAuditProfileService(private val repo: FieldAuditProfileRepository) {

    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    companion object {
        const val DEFAULT_PROFILE_NAME = "默认企业通用规范"
    }

    /** 启动初始化:若尚无规则方案,插入内置默认方案 */
    fun ensureDefaultProfile() {
        if (repo.findAll().isNotEmpty()) return
        try {
            repo.insert(
                name = DEFAULT_PROFILE_NAME,
                description = "融合阿里开发手册与企业级关系型数据库建表规范,默认纯命名模式(类型/注释作为优化建议),可随时按项目口径调整或新增自定义规则。",
                isBuiltin = true,
                isDefault = true,
                config = FieldAuditRuleEngine.defaultProfileConfig(),
            )
            log.info("初始化字段规范检查内置默认规则方案: {}", DEFAULT_PROFILE_NAME)
        } catch (e: Exception) {
            log.warn("初始化默认规则方案跳过: {}", e.message)
        }
    }

    fun list(): List<FieldAuditProfile> {
        ensureDefaultProfile()
        return repo.findAll()
    }

    fun get(id: Long): FieldAuditProfile =
        repo.findById(id) ?: throw IllegalArgumentException("规则方案不存在: $id")

    fun getDefault(): FieldAuditProfile {
        ensureDefaultProfile()
        return repo.findDefault() ?: throw IllegalStateException("未找到默认规则方案")
    }

    fun detail(id: Long): FieldAuditProfileDetail {
        val p = get(id)
        return FieldAuditProfileDetail(p, FieldAuditRuleEngine.effectiveRules(p.config))
    }

    fun create(req: FieldAuditProfileRequest): FieldAuditProfileDetail {
        val name = req.name.trim()
        if (name.isEmpty()) throw IllegalArgumentException("规则方案名称不能为空")
        if (repo.findByName(name) != null) throw IllegalArgumentException("规则方案名称已存在: $name")
        val normalized = normalizeAndValidate(req.config)
        val id = repo.insert(name, req.description?.trim(), isBuiltin = false, isDefault = req.isDefault, config = normalized)
        return detail(id)
    }

    fun update(id: Long, req: FieldAuditProfileRequest): FieldAuditProfileDetail {
        val existing = get(id)
        val name = req.name.trim().ifEmpty { existing.name }
        val other = repo.findByName(name)
        if (other != null && other.id != id) throw IllegalArgumentException("规则方案名称已存在: $name")
        val normalized = normalizeAndValidate(req.config)
        val keepDefault = if (existing.isDefault && !req.isDefault) true else req.isDefault
        repo.update(id, name, req.description?.trim(), keepDefault, normalized)
        return detail(id)
    }

    fun delete(id: Long) {
        val existing = get(id)
        if (existing.isBuiltin) throw IllegalArgumentException("内置默认规则方案不可删除")
        if (existing.isDefault) throw IllegalArgumentException("当前默认方案不可删除,请先将其他方案设为默认")
        repo.delete(id)
    }

    /** 恢复默认:传 ruleId 则仅清除该内置规则的用户覆盖;不传则整体恢复该方案为内置默认配置 */
    fun reset(id: Long, ruleId: String? = null): FieldAuditProfileDetail {
        val existing = get(id)
        val nextCfg = if (ruleId.isNullOrBlank()) {
            FieldAuditRuleEngine.defaultProfileConfig()
        } else {
            val nextOverrides = LinkedHashMap(existing.config.builtinOverrides)
            nextOverrides.remove(ruleId.trim())
            existing.config.copy(builtinOverrides = nextOverrides)
        }
        repo.update(id, existing.name, existing.description, existing.isDefault, nextCfg)
        return detail(id)
    }

    /** 在线沙箱试跑(可传入未保存的临时 config) */
    fun dryRun(id: Long, req: FieldAuditDryRunRequest): FieldAuditDryRunResult {
        val cfg = req.config?.let { normalizeAndValidate(it) } ?: get(id).config
        return FieldAuditRuleEngine.dryRun(cfg, req)
    }

    /** 往指定方案的白名单追加字段(供页面 2「豁免并加入白名单」一键沉淀) */
    fun addWhitelist(profileId: Long, tableName: String, columnName: String, global: Boolean) {
        val existing = repo.findById(profileId) ?: return
        val cfg = existing.config
        val dicts = cfg.dicts
        val nextDicts = if (global) {
            val set = LinkedHashSet(dicts.whitelistedFields).apply { add(columnName.trim().lowercase()) }
            dicts.copy(whitelistedFields = set.toList())
        } else {
            val key = "${tableName.trim().lowercase()}.${columnName.trim().lowercase()}"
            val set = LinkedHashSet(dicts.whitelistedTableFields).apply { add(key) }
            dicts.copy(whitelistedTableFields = set.toList())
        }
        repo.update(existing.id, existing.name, existing.description, existing.isDefault, cfg.copy(dicts = nextDicts))
    }

    /** 导出规则方案为 JSON 字符串(跨机分享/备份) */
    fun exportJson(id: Long): Pair<String, String> {
        val p = get(id)
        val payload = mapOf(
            "version" to 1,
            "name" to p.name,
            "description" to p.description,
            "config" to p.config,
        )
        val json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
        val safeName = p.name.replace(Regex("""[\\/:*?"<>|]"""), "_")
        return "$safeName-规则方案.json" to json
    }

    /** 从 JSON 导入新建规则方案(重名自动追加后缀) */
    fun importJson(jsonText: String): FieldAuditProfileDetail {
        val node = try {
            mapper.readTree(jsonText)
        } catch (e: Exception) {
            throw IllegalArgumentException("规则方案 JSON 格式错误: ${e.message}")
        }
        val rawName = node.path("name").asText("").trim().ifEmpty { "导入规则方案" }
        val desc = node.path("description").takeIf { !it.isNull }?.asText("")?.trim()
        val cfgNode = node.path("config")
        if (cfgNode.isMissingNode || !cfgNode.isObject) {
            throw IllegalArgumentException("JSON 中缺少 config 配置对象")
        }
        val cfg = try {
            mapper.treeToValue(cfgNode, FieldAuditProfileConfig::class.java)
        } catch (e: Exception) {
            throw IllegalArgumentException("规则配置反序列化失败: ${e.message}")
        }
        val normalized = normalizeAndValidate(cfg)
        var finalName = rawName
        var idx = 2
        while (repo.findByName(finalName) != null) {
            finalName = "$rawName ($idx)"
            idx++
        }
        val id = repo.insert(finalName, desc, isBuiltin = false, isDefault = false, config = normalized)
        return detail(id)
    }

    /** 归一化自定义规则编号(U01, U02...)并校验正则/参数合法性 */
    private fun normalizeAndValidate(cfg: FieldAuditProfileConfig): FieldAuditProfileConfig {
        val usedIds = HashSet<String>()
        var seq = 1
        val normalizedCustom = cfg.customRules.map { raw ->
            var id = raw.id.trim().uppercase()
            if (id.isEmpty() || !usedIds.add(id)) {
                while (true) {
                    val cand = "U%02d".format(seq++)
                    if (usedIds.add(cand)) {
                        id = cand
                        break
                    }
                }
            }
            val fixed = raw.copy(id = id, name = raw.name.trim())
            FieldAuditRuleEngine.validateCustomRule(fixed)
            fixed
        }
        // 校验内置覆盖中的 R18 正则(如有)
        val r18Pat = cfg.builtinOverrides["R18"]?.params?.get("pattern")?.toString()
        if (!r18Pat.isNullOrBlank()) {
            try {
                java.util.regex.Pattern.compile(r18Pat)
            } catch (e: Exception) {
                throw IllegalArgumentException("R18 占位命名正则语法错误: ${e.message}")
            }
        }
        return cfg.copy(customRules = normalizedCustom)
    }
}
