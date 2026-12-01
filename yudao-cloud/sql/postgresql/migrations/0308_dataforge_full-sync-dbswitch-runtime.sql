-- Migration: 0308 整库同步接入 DolphinScheduler 托管 DB Switch
-- Purpose: 允许新向导记录保存 DOLPHIN_DBSWITCH，同时保留历史模式与默认 DataX。
-- Depends on: 0307_dataforge_full-sync-datax-runtime.sql。
-- Target: 已有 PostgreSQL 平台库；新库使用全量基线。
-- Repeatable: 是，重放会替换为同一校验约束。
-- Rollback: 下线托管 DB Switch 工作流，确认没有 DOLPHIN_DBSWITCH 记录后，可恢复旧约束。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '5s';

ALTER TABLE dh_dataforge_full_sync_wizard
    DROP CONSTRAINT ck_dh_full_sync_wizard_mode,
    ADD CONSTRAINT ck_dh_full_sync_wizard_mode
        CHECK (execution_mode IN ('DBSWITCH', 'DOLPHIN_DATAX', 'DOLPHIN_DBSWITCH'));
COMMENT ON COLUMN dh_dataforge_full_sync_wizard.execution_mode IS
    '整库同步执行模式；DOLPHIN_DATAX 与 DOLPHIN_DBSWITCH 由 DolphinScheduler 调度，DBSWITCH 为历史执行模式';

COMMIT;
