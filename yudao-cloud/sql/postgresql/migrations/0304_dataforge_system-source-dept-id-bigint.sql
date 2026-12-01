-- Migration: 0304 扩展来源系统的所属部门编号位宽。
-- Purpose: 将来源系统的 dept_id 扩展为 bigint，与 system_dept.id 一致，保留现有部门编号、默认值和非空约束。
-- Depends on: 0303_modeling_dw-layer-category-dict.sql（编号前驱）；dh_foundation_system_source 已存在。
-- Target: 已有 PostgreSQL 平台库的 "datahub-center" 模式；新库基线包含本变更。
-- Repeatable: 是；字段已为 bigint 时跳过类型变更。
-- Rollback: 事务内失败自动回滚；提交后，仅当全部 dept_id 仍在 smallint 取值范围内时才可缩回 smallint。
BEGIN;
SET LOCAL lock_timeout = '5s';

DO $system_source_dept_id$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute
        WHERE attrelid = '"datahub-center".dh_foundation_system_source'::regclass
          AND attname = 'dept_id' AND NOT attisdropped AND atttypid = 'bigint'::regtype
    ) THEN
        ALTER TABLE "datahub-center".dh_foundation_system_source
            ALTER COLUMN dept_id TYPE bigint USING dept_id::bigint;
    END IF;
END $system_source_dept_id$;

COMMENT ON COLUMN "datahub-center".dh_foundation_system_source.dept_id IS '所属部门编号';
COMMIT;
