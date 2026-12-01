-- Migration: 0310 元数据采集约束、退役标签和调度时间修复
-- Purpose: 外键与单列唯一性支持未知，释放已退役对象的标签引用并清除已停用任务的下次运行时间。
-- Depends on: 0309_dataforge_full-sync-seatunnel-runtime.sql。
-- Target: 既有 PostgreSQL 平台库；整段在一个事务中执行。
-- Repeatable: 是；首次放宽约束时转换原采集器的默认零值，重放保留后续采集得到的否值。
-- Rollback: 历史绑定行及元数据快照均保留；若需精确还原原字段值、活动绑定和计划时间，应从升级前备份恢复。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '5s';

DO $constraint_flags$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_attribute
               WHERE attrelid = 'dh_governance_meta_column'::regclass
                 AND attname = 'fk_flag' AND attnotnull) THEN
        ALTER TABLE dh_governance_meta_column
            ALTER COLUMN fk_flag DROP NOT NULL, ALTER COLUMN fk_flag DROP DEFAULT,
            ALTER COLUMN unique_flag DROP NOT NULL, ALTER COLUMN unique_flag DROP DEFAULT;
        UPDATE dh_governance_meta_column
        SET fk_flag = nullif(fk_flag, 0), unique_flag = nullif(unique_flag, 0)
        WHERE origin = 1 AND (fk_flag = 0 OR unique_flag = 0);
    END IF;
END $constraint_flags$;
COMMENT ON COLUMN dh_governance_meta_column.fk_flag IS '是否参与外键：1 是，0 否，空值表示未知';
COMMENT ON COLUMN dh_governance_meta_column.unique_flag IS '是否单列唯一：1 是，0 否，空值表示未知';

UPDATE dh_governance_meta_tag_rel r
SET deleted = 1, updater = 'migration:0310', update_time = CURRENT_TIMESTAMP
WHERE r.deleted = 0 AND (
    (r.object_type = 1 AND EXISTS (SELECT 1 FROM dh_governance_meta_db d
        WHERE d.id = r.object_id AND (d.object_status = 3 OR d.deleted = 1))) OR
    (r.object_type = 2 AND EXISTS (SELECT 1 FROM dh_governance_meta_table t
        WHERE t.id = r.object_id AND (t.object_status = 3 OR t.deleted = 1))) OR
    (r.object_type = 3 AND EXISTS (SELECT 1 FROM dh_governance_meta_column c
        WHERE c.id = r.object_id AND (c.object_status = 3 OR c.deleted = 1)))
);
UPDATE dh_governance_meta_collect_task
SET next_run_time = NULL
WHERE deleted = 0 AND (enabled = 0 OR schedule_enabled = 0) AND next_run_time IS NOT NULL;

COMMIT;
