-- 表分类复核与字段命名规范检查(V77):
-- 1) field_audit_profile: 用户可自主维护的规则方案(内置默认方案 + 多套自定义方案,含内置规则覆盖/自定义规则/词典白名单/Prompt 模板)
-- 2) field_audit_job: 一次双 Sheet Excel 导入与审查任务(固化规则快照 rules_snapshot_json + 复核后分类说明 categories_json)
-- 3) field_audit_table: 清单有效待检表(已跳过「无价值」),记录数据源匹配、AI 分类复核(准/不准/建议分类/理由)及表级字段统计
-- 4) field_audit_field: 全量字段明细(仅分类判「准」的表落行,含是否规范/严重级别/命中规则/建议新字段名/怎么改/为什么这么改/人工复核)
-- 5) field_audit_consistency: 跨表一致性问题(C01/C02/C03 按系统+IP+模式分组聚合)
-- 遵循项目无外键约定,删除任务由 Service 层事务级联清理。

CREATE TABLE IF NOT EXISTS field_audit_profile (
    id                      BIGINT AUTO_INCREMENT PRIMARY KEY,
    name                    VARCHAR(128)  NOT NULL UNIQUE,
    description             VARCHAR(512),
    is_builtin              BOOLEAN       NOT NULL DEFAULT FALSE,
    is_default              BOOLEAN       NOT NULL DEFAULT FALSE,
    config_json             CLOB          NOT NULL,
    created_at              TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at              TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS field_audit_job (
    id                      BIGINT AUTO_INCREMENT PRIMARY KEY,
    name                    VARCHAR(256)  NOT NULL,
    source_file_name        VARCHAR(256)  NOT NULL,
    source_file_rel_path    VARCHAR(512),
    profile_id              BIGINT,
    profile_name            VARCHAR(128)  NOT NULL,
    rules_snapshot_json     CLOB          NOT NULL,
    categories_json         CLOB          NOT NULL,
    extra_headers_json      CLOB,
    status                  VARCHAR(32)   NOT NULL,
    stage                   VARCHAR(256),
    raw_row_count           INT           NOT NULL DEFAULT 0,
    skipped_no_value_count  INT           NOT NULL DEFAULT 0,
    total_tables            INT           NOT NULL DEFAULT 0,
    done_tables             INT           NOT NULL DEFAULT 0,
    ds_matched_tables       INT           NOT NULL DEFAULT 0,
    ds_missing_tables       INT           NOT NULL DEFAULT 0,
    cat_accurate_count      INT           NOT NULL DEFAULT 0,
    cat_inaccurate_count    INT           NOT NULL DEFAULT 0,
    cat_error_count         INT           NOT NULL DEFAULT 0,
    total_fields            INT           NOT NULL DEFAULT 0,
    compliant_fields        INT           NOT NULL DEFAULT 0,
    error_fields            INT           NOT NULL DEFAULT 0,
    warn_fields             INT           NOT NULL DEFAULT 0,
    exempt_fields           INT           NOT NULL DEFAULT 0,
    error_message           CLOB,
    created_at              TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    started_at              TIMESTAMP,
    finished_at             TIMESTAMP
);

CREATE TABLE IF NOT EXISTS field_audit_table (
    id                      BIGINT AUTO_INCREMENT PRIMARY KEY,
    job_id                  BIGINT        NOT NULL,
    row_order               INT           NOT NULL,
    source_row_no           VARCHAR(64),
    system_name             VARCHAR(256)  NOT NULL,
    db_ip                   VARCHAR(128)  NOT NULL,
    db_schema_raw           VARCHAR(256)  NOT NULL,
    table_en_name           VARCHAR(256)  NOT NULL,
    table_cn_name           VARCHAR(512),
    table_row_count_raw     VARCHAR(64),
    table_col_count_raw     VARCHAR(64),
    init_category           VARCHAR(64),
    review_category         VARCHAR(64)   NOT NULL,
    extra_cols_json         CLOB,
    datasource_id           BIGINT,
    datasource_name         VARCHAR(256),
    db_type                 VARCHAR(32),
    resolved_db             VARCHAR(256),
    resolved_schema         VARCHAR(256),
    actual_table_name       VARCHAR(256),
    db_table_comment        CLOB,
    match_status            VARCHAR(32)   NOT NULL,
    match_error             CLOB,
    candidate_ds_json       CLOB,
    category_result         VARCHAR(32)   NOT NULL DEFAULT 'PENDING',
    suggested_category      VARCHAR(64),
    category_reason         CLOB,
    columns_summary         CLOB,
    columns_snapshot_json   CLOB,
    cat_review_status       VARCHAR(32)   NOT NULL DEFAULT 'PENDING',
    cat_review_remark       VARCHAR(512),
    naming_status           VARCHAR(32)   NOT NULL DEFAULT 'PENDING',
    naming_error            CLOB,
    field_total             INT           NOT NULL DEFAULT 0,
    field_compliant         INT           NOT NULL DEFAULT 0,
    field_error             INT           NOT NULL DEFAULT 0,
    field_warn              INT           NOT NULL DEFAULT 0,
    field_exempt            INT           NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS field_audit_field (
    id                      BIGINT AUTO_INCREMENT PRIMARY KEY,
    job_id                  BIGINT        NOT NULL,
    table_item_id           BIGINT        NOT NULL,
    ordinal_position        INT           NOT NULL,
    source_row_no           VARCHAR(64),
    system_name             VARCHAR(256)  NOT NULL,
    db_ip                   VARCHAR(128)  NOT NULL,
    db_schema_raw           VARCHAR(256)  NOT NULL,
    review_category         VARCHAR(64)   NOT NULL,
    table_en_name           VARCHAR(256)  NOT NULL,
    table_cn_name           VARCHAR(512),
    column_name             VARCHAR(256)  NOT NULL,
    raw_data_type           CLOB,
    logical_type            VARCHAR(32),
    col_length              INT,
    col_precision           INT,
    col_scale               INT,
    is_primary_key          BOOLEAN       NOT NULL DEFAULT FALSE,
    column_comment          CLOB,
    compliance_status       VARCHAR(32)   NOT NULL,
    severity                VARCHAR(32)   NOT NULL,
    detect_source           VARCHAR(32)   NOT NULL,
    hit_rules_json          CLOB,
    hit_rule_codes          VARCHAR(512),
    suggested_name          VARCHAR(256),
    change_advice           CLOB,
    reason                  CLOB,
    review_status           VARCHAR(32)   NOT NULL DEFAULT 'PENDING',
    review_remark           VARCHAR(512)
);

CREATE TABLE IF NOT EXISTS field_audit_consistency (
    id                      BIGINT AUTO_INCREMENT PRIMARY KEY,
    job_id                  BIGINT        NOT NULL,
    system_name             VARCHAR(256)  NOT NULL,
    db_ip                   VARCHAR(128)  NOT NULL,
    db_schema_raw           VARCHAR(256)  NOT NULL,
    rule_id                 VARCHAR(32)   NOT NULL,
    rule_name               VARCHAR(128)  NOT NULL,
    severity                VARCHAR(32)   NOT NULL,
    concept_or_column       VARCHAR(256)  NOT NULL,
    table_count             INT           NOT NULL DEFAULT 0,
    tables_json             CLOB,
    detail_text             CLOB,
    suggestion              CLOB,
    reason                  CLOB
);

CREATE INDEX IF NOT EXISTS idx_fa_table_job ON field_audit_table(job_id, row_order);
CREATE INDEX IF NOT EXISTS idx_fa_table_cat ON field_audit_table(job_id, category_result);
CREATE INDEX IF NOT EXISTS idx_fa_field_job ON field_audit_field(job_id, table_item_id, ordinal_position);
CREATE INDEX IF NOT EXISTS idx_fa_field_filter ON field_audit_field(job_id, compliance_status, severity);
CREATE INDEX IF NOT EXISTS idx_fa_consistency_job ON field_audit_consistency(job_id);
