-- Migration: 0309 整库同步接入 DolphinScheduler SeaTunnel
-- Purpose: 允许整库同步向导持久化 DOLPHIN_SEATUNNEL 执行模式。
-- Depends on: 0308_dataforge_full-sync-dbswitch-runtime.sql。
-- Target: 已有 PostgreSQL 平台库；新库使用全量基线。
-- Repeatable: 是，重复安装同一约束及注释。
-- Rollback: 下线 SeaTunnel 工作流并确认无 DOLPHIN_SEATUNNEL 记录后，恢复 0308 约束。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '5s';

ALTER TABLE dh_dataforge_full_sync_wizard
    DROP CONSTRAINT ck_dh_full_sync_wizard_mode,
    ADD CONSTRAINT ck_dh_full_sync_wizard_mode
        CHECK (execution_mode IN ('DBSWITCH', 'DOLPHIN_DATAX', 'DOLPHIN_DBSWITCH', 'DOLPHIN_SEATUNNEL'));
COMMENT ON COLUMN dh_dataforge_full_sync_wizard.execution_mode IS
    '整库同步执行模式；DOLPHIN_DATAX、DOLPHIN_DBSWITCH、DOLPHIN_SEATUNNEL 由 DolphinScheduler 调度，DBSWITCH 为历史执行模式';

COMMIT;
