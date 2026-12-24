-- 字段规范检查:空字段注释的 AI 注释候选(仅建议;字段列表/导出展示,可人工修改)
ALTER TABLE field_audit_field ADD COLUMN IF NOT EXISTS suggested_comment CLOB;
