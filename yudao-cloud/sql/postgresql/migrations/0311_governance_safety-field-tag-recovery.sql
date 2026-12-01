-- Migration: 0311 敏感字段标签精确回写与扫描恢复
-- Purpose: 保留命名空间和元数据回写时间；每个数据源只允许一个运行中的扫描。
-- Depends on: 0310_governance_metadata-collection-consistency.sql
-- Target: 既有 PostgreSQL 平台库，升级时暂停提交扫描并等待正在执行的扫描结束。
-- Repeatable: 是。历史标签保留原有保护范围，未核实的回写可人工重试。
-- Rollback: 保留已采集的命名空间、回写时间与历史扫描；如须降级先备份并核对跨模式同名标签。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '5s';
ALTER TABLE dh_governance_safety_field_tag
    ADD COLUMN IF NOT EXISTS schema_name varchar(256),
    ADD COLUMN IF NOT EXISTS metadata_written_at timestamp;
COMMENT ON COLUMN dh_governance_safety_field_tag.schema_name IS '物理表所属命名空间；历史空值须唯一匹配';
COMMENT ON COLUMN dh_governance_safety_field_tag.metadata_written_at IS '成功回写当前元数据的时间；空值表示尚未核实';
DROP INDEX IF EXISTS uk_safety_field_tag_column;
CREATE UNIQUE INDEX IF NOT EXISTS uk_safety_field_tag_schema_column
    ON dh_governance_safety_field_tag(database_id, COALESCE(schema_name,''), table_name, column_name) WHERE deleted = 0;
CREATE UNIQUE INDEX IF NOT EXISTS uk_safety_scan_run_active
    ON dh_governance_safety_scan_run(database_id) WHERE deleted = 0 AND run_status = 2;
COMMIT;
