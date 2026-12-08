-- Migration: 0323 整库同步实时同步（CDC）启动序号
-- Purpose: 为整库同步任务增加实时同步的启动序号和断点链起点序号，用于推导 SeaTunnel Zeta 作业编号并决定从哪次启动的断点恢复。
-- Depends on: 0322_dataforge_full-sync-seatunnel-cleanup.sql。
-- Target: 已有 PostgreSQL 平台库；新库使用全量基线。
-- Precondition: 无数据前置条件；执行方式（含实时同步）保存在 config_json，本迁移不改动已有任务的配置。
-- Repeatable: 是；列按存在与否新增，约束先删后建，注释重复设置。
-- Rollback: 确认没有实时同步任务后，可删除约束 ck_dh_full_sync_wizard_stream_run 和两列；
--           已启动过的实时任务删除序号后无法再从断点恢复，只能重新同步。
-- Risk: 新增带常量默认值的非空列只改目录，不重写表；需要短暂的表级排他锁，锁等待 5 秒。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '5s';

ALTER TABLE dh_dataforge_full_sync_wizard
    ADD COLUMN IF NOT EXISTS stream_run_no integer NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS stream_base_run_no integer NOT NULL DEFAULT 0;

ALTER TABLE dh_dataforge_full_sync_wizard
    DROP CONSTRAINT IF EXISTS ck_dh_full_sync_wizard_stream_run;
ALTER TABLE dh_dataforge_full_sync_wizard
    ADD CONSTRAINT ck_dh_full_sync_wizard_stream_run
        CHECK (stream_run_no BETWEEN 0 AND 999999 AND stream_base_run_no BETWEEN 0 AND stream_run_no);

COMMENT ON COLUMN dh_dataforge_full_sync_wizard.stream_run_no IS
    '实时同步启动序号：每次启动加一且不复用，SeaTunnel Zeta 作业编号 = 任务编号 × 1000000 + 本序号；0 表示从未启动';
COMMENT ON COLUMN dh_dataforge_full_sync_wizard.stream_base_run_no IS
    '实时同步当前断点链起点的启动序号：首次启动和重新同步时置为当次序号，只从不早于它的启动所留断点恢复；0 表示从未启动';

COMMIT;
