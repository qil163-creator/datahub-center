-- Migration: 0306 数据导出申请撤回对账
-- Purpose: 保存撤回待确认状态和到期处理时间，在流程结果不明确时持续核对。
-- Depends on: 0280_asset_data-export.sql；在平台 0305 基线之后执行。
-- Target: 已有平台库 "datahub-center"；先迁移再部署新版 Asset，并配置撤回对账任务。
-- Repeatable: 是，列和索引采用存在性保护，约束可在同一事务重建。
-- Rollback: 不自动撤回 BPM 流程。停止写入和对账任务，待处理请求全部按实际流程终态结清后，才能恢复旧状态约束并删除新增索引与列。

BEGIN;
SET LOCAL search_path TO "datahub-center", public;

ALTER TABLE dh_asset_data_export
    ADD COLUMN IF NOT EXISTS cancel_retry_at timestamp(6);
ALTER TABLE dh_asset_data_export
    DROP CONSTRAINT IF EXISTS ck_asset_data_export_status,
    DROP CONSTRAINT IF EXISTS ck_asset_data_export_cancel_retry,
    ADD CONSTRAINT ck_asset_data_export_status CHECK (status IN
        ('PENDING', 'APPROVED', 'REJECTED', 'CANCEL_PENDING', 'CANCELED', 'DOWNLOADED', 'FAILED')),
    ADD CONSTRAINT ck_asset_data_export_cancel_retry CHECK
        ((status = 'CANCEL_PENDING') = (cancel_retry_at IS NOT NULL));
CREATE INDEX IF NOT EXISTS idx_dh_asset_data_export_cancel_due
    ON dh_asset_data_export (cancel_retry_at, id)
    WHERE status = 'CANCEL_PENDING' AND deleted = 0;
COMMENT ON COLUMN dh_asset_data_export.status IS '状态：PENDING审批中、APPROVED已批准、REJECTED已驳回、CANCEL_PENDING撤回处理中、CANCELED已撤回、DOWNLOADED已下载、FAILED流程未能发起';
COMMENT ON COLUMN dh_asset_data_export.cancel_retry_at IS '撤回对账下次可领取时间，领取时向后延迟，防止并发重复处理';

COMMIT;
