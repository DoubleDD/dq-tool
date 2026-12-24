-- 字段规范检查任务来源:EXCEL=双 Sheet 清单导入(默认,存量任务按此处理), MANUAL=手动选择数据源/库/表
ALTER TABLE field_audit_job ADD COLUMN IF NOT EXISTS source_type VARCHAR(16) NOT NULL DEFAULT 'EXCEL';
