-- Migration: 0322 整库同步只保留 SeaTunnel 执行模式
-- Purpose: 删除 DataX、DB Switch 执行模式留下的整库同步任务，执行模式约束收紧为只允许 DOLPHIN_SEATUNNEL，
--          并删除只有这些模式使用过的列、索引和配置字段。
-- Depends on: 0321_dataforge_full-sync-seatunnel-only.sql。
-- Target: 已有 PostgreSQL 平台库；新库使用全量基线。
-- Precondition: 平台尚未上线，其他执行模式的任务均为测试数据；应用已升级到只提供 SeaTunnel 引擎的版本。
--               若这些任务在 DolphinScheduler 里还有上线的工作流或调度，先在 DolphinScheduler 停用并下线。
-- Repeatable: 是；重复执行时没有可删除的任务，约束、默认值和注释重复设置，列和索引按存在与否删除。
-- Rollback: 不可回退。被删除的任务和三列数据只能从执行前的备份恢复；约束可用后续迁移重新放宽。
-- Risk: 物理删除 execution_mode 不是 DOLPHIN_SEATUNNEL 的全部任务（含已逻辑删除的行），不可恢复；
--       本迁移不访问 DolphinScheduler，不会停止或删除远端工作流。删除列需要短暂的表级排他锁，锁等待 5 秒。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '5s';

-- 约束针对全部行生效，已逻辑删除的行也必须一并物理删除。
DELETE FROM dh_dataforge_full_sync_wizard
WHERE execution_mode <> 'DOLPHIN_SEATUNNEL';

ALTER TABLE dh_dataforge_full_sync_wizard
    DROP CONSTRAINT IF EXISTS ck_dh_full_sync_wizard_mode;
ALTER TABLE dh_dataforge_full_sync_wizard
    ADD CONSTRAINT ck_dh_full_sync_wizard_mode CHECK (execution_mode = 'DOLPHIN_SEATUNNEL');
ALTER TABLE dh_dataforge_full_sync_wizard
    ALTER COLUMN execution_mode SET DEFAULT 'DOLPHIN_SEATUNNEL';
COMMENT ON COLUMN dh_dataforge_full_sync_wizard.execution_mode IS
    '整库同步执行模式，固定为 DOLPHIN_SEATUNNEL：由 DolphinScheduler 调度 SeaTunnel Zeta 执行';

-- 这三列只服务于已删除的执行模式：关联的离线同步任务，以及 DolphinScheduler 数据源中心的来源、目标编号。
DROP INDEX IF EXISTS idx_dh_full_sync_wizard_data_access;
ALTER TABLE dh_dataforge_full_sync_wizard
    DROP COLUMN IF EXISTS data_access_id,
    DROP COLUMN IF EXISTS ds_source_datasource_code,
    DROP COLUMN IF EXISTS ds_target_datasource_code;

-- 配置里由其他执行模式写入、应用已不再读取的字段；修订号不变，不影响已打开的编辑页。
UPDATE dh_dataforge_full_sync_wizard
SET config_json = config_json - ARRAY['dsProjectCode', 'dsWorkerGroup', 'dsTenantCode', 'dsSourceDatasourceCode',
                                      'dsTargetDatasourceCode', 'dataxJobJson', 'dsTaskPriority', 'dsExecutionType']
WHERE config_json <> config_json - ARRAY['dsProjectCode', 'dsWorkerGroup', 'dsTenantCode', 'dsSourceDatasourceCode',
                                         'dsTargetDatasourceCode', 'dataxJobJson', 'dsTaskPriority', 'dsExecutionType'];

COMMIT;
