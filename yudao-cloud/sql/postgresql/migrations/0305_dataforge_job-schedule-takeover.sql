-- Migration: 0305 旧 DS 作业周期接管意图与恢复
-- Purpose: 在停用旧周期之前持久化切换意图，支持协调器领取、故障重试和本地原子提交。
-- Depends on: 0258_dataforge_job-durable-scheduling.sql；按全局编号继续 0304。
-- Target: 已有 PostgreSQL 平台库；请先停止旧版 DataForge 作业写入口与作业协调器，新库基线已包含。
-- Repeatable: 是。仅新增字段和部分索引，不修改当前周期或历史数据。
-- Rollback: 应先处理所有未完成接管。DDL 不改变旧 DS 周期状态，回退程序无法继续处理已持久化的接管意图。
BEGIN;
SET LOCAL search_path TO "datahub-center",pg_catalog;
SET LOCAL lock_timeout='10s';
SET LOCAL statement_timeout='120s';

ALTER TABLE dh_dataforge_job
    ADD COLUMN IF NOT EXISTS schedule_takeover_json jsonb,
    ADD COLUMN IF NOT EXISTS schedule_takeover_owner varchar(36),
    ADD COLUMN IF NOT EXISTS schedule_takeover_due_at timestamp,
    ADD COLUMN IF NOT EXISTS schedule_takeover_attempts integer NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS schedule_takeover_error varchar(500);

COMMENT ON COLUMN dh_dataforge_job.schedule_takeover_json IS '待确认的周期变更，含旧周期编号、目标 Cron 与冻结执行身份，不含凭据';
COMMENT ON COLUMN dh_dataforge_job.schedule_takeover_owner IS '当前旧周期接管领取令牌';
COMMENT ON COLUMN dh_dataforge_job.schedule_takeover_due_at IS '上海时区下的下次接管时间；已领取时为租约到期时间';
COMMENT ON COLUMN dh_dataforge_job.schedule_takeover_attempts IS '最近一次显式提交以来的接管失败次数';
COMMENT ON COLUMN dh_dataforge_job.schedule_takeover_error IS '面向作业操作人的脱敏接管状态和恢复提示';

CREATE INDEX IF NOT EXISTS idx_job_due_schedule_takeover ON dh_dataforge_job (schedule_takeover_due_at, id)
    WHERE deleted = 0 AND schedule_takeover_due_at IS NOT NULL;

COMMIT;
