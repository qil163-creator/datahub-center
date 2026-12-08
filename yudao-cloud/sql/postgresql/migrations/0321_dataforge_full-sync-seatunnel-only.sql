-- Migration: 0321 整库同步统一使用 SeaTunnel Zeta
-- Purpose: 新建整库同步默认采用 DOLPHIN_SEATUNNEL；尚未发布到 DolphinScheduler 的 DataX、DB Switch 草稿改由 SeaTunnel 执行。
-- Depends on: 0309_dataforge_full-sync-seatunnel-runtime.sql。
-- Target: 已有 PostgreSQL 平台库；新库使用全量基线。
-- Precondition: 应用已升级到只提供 SeaTunnel 引擎的版本，或在升级窗口内执行；旧版应用仍会按原引擎保存草稿。
-- Repeatable: 是；默认值和注释重复设置，已转换的草稿不再命中更新条件。
-- Rollback: 默认值可改回 DOLPHIN_DATAX；草稿的原引擎标识已被覆盖，回退需从备份恢复 execution_mode 和 config_json，或在页面重新编辑。
-- Risk: 不改动已发布任务。DOLPHIN_DATAX、DOLPHIN_DBSWITCH 的已发布任务保留原模式，升级后只能停用调度、下线和查看，
--       远端 DolphinScheduler 工作流及其调度不会被本迁移停止，须在页面逐个停用。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '5s';

ALTER TABLE dh_dataforge_full_sync_wizard
    ALTER COLUMN execution_mode SET DEFAULT 'DOLPHIN_SEATUNNEL';
COMMENT ON COLUMN dh_dataforge_full_sync_wizard.execution_mode IS
    '整库同步执行模式；DOLPHIN_SEATUNNEL 由 DolphinScheduler 调度 SeaTunnel Zeta，是唯一可新建和运行的模式；DOLPHIN_DATAX、DOLPHIN_DBSWITCH 已停用，仅原任务保留用于停用调度、下线和查看；DBSWITCH 为历史执行模式';

-- 只转换从未在 DolphinScheduler 留下工作流、调度或实例的草稿，已发布任务的冻结计划不能换引擎。
-- 修订号加一，让升级前打开的编辑页在保存时重新加载。
UPDATE dh_dataforge_full_sync_wizard
SET execution_mode = 'DOLPHIN_SEATUNNEL',
    revision = revision + 1,
    config_json = (config_json - 'dataxJobJson')
        || jsonb_build_object('engine', 'SEATUNNEL', 'executionMode', 'DOLPHIN_SEATUNNEL')
WHERE deleted = 0
  AND status IN ('DRAFT', 'FAILED')
  AND execution_mode IN ('DBSWITCH', 'DOLPHIN_DATAX', 'DOLPHIN_DBSWITCH')
  AND data_access_id IS NULL
  AND ds_workflow_code IS NULL
  AND ds_schedule_id IS NULL
  AND ds_instance_id IS NULL;

COMMIT;
