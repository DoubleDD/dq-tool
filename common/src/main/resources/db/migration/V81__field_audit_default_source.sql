-- 字段规范检查默认数据源设置(全局单行 id=1,只允许一个数据源的某个库/schema):
-- Excel 清单「数据库IP」为空的行,按此处 datasource_id + db_name + schema_name 找表并做命名规范检查;
-- 「数据库IP」非空的行仍按现有 IP 匹配逻辑处理,不受默认数据源影响。
CREATE TABLE IF NOT EXISTS field_audit_default_source (
    id             BIGINT PRIMARY KEY,
    datasource_id  BIGINT       NOT NULL,
    db_name        VARCHAR(256),
    schema_name    VARCHAR(256) NOT NULL,
    updated_at     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
