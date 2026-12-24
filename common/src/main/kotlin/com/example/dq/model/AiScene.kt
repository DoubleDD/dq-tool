package com.example.dq.model

/** AI 调用场景(用量统计按场景归类展示) */
enum class AiScene(val label: String) {
    /** 表说明(手动生成 + 扫描后自动生成) */
    TABLE_DOC("表说明"),
    /** 扫描后 AI 自动打标 */
    AUTO_TAG("自动打标"),
    /** Word 报告分析文字生成 */
    WORD_REPORT("报告分析"),
    /** ER 关系推导·语义匹配(表级粗筛 + 字段级精判) */
    RELATION_INFER("关系推导"),
    /** 数据比对·匹配逻辑 3:编码与名称都没配上的残余对象交大模型归一化配对 */
    COMPARE_MATCH("比对匹配"),
    /** 数据比对·列级对比:大模型按字段名/注释预生成「基准字段 → 目标列」映射,人工审核 */
    COMPARE_MAPPING("比对映射"),
    /** 数据比对·导出:名称/注释未命中时,大模型从字段清单里挑「数据最新修改时间」字段 */
    COMPARE_TIME("比对时间"),
    /** 数据比对·匹配逻辑 3:规则未命中时,大模型从比对字段里挑佐证字段(行政区划/位置/所在河流) */
    COMPARE_EVIDENCE("比对佐证"),
    /** 字段规范检查·前置闸门:依据「复核后分类」说明判断表分类是否准确 */
    FIELD_AUDIT_CATEGORY("分类复核"),
    /** 字段规范检查·语义阶段:按表审查拼音/缩写/拼写/名实不符并补全改名建议 */
    FIELD_AUDIT_NAMING("字段命名审查"),
    /** 「AI 配置」连通性测试 */
    TEST("连通测试"),
    ;

    companion object {
        fun labelOf(name: String?): String = name?.let { runCatching { valueOf(it).label }.getOrNull() } ?: name ?: "-"
    }
}
