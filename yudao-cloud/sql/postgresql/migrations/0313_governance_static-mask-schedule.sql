-- Migration: 0313_governance_static-mask-schedule.sql
-- Purpose: 记录静态脱敏调度进度及唯一计划时点，支持延迟补跑及重放去重。
-- Depends on: 0312_governance_safety-audit-request.sql。
-- Target: 已完成前置迁移的 PostgreSQL 平台库。
-- Repeatable: 是；已有任务仅在首次增加列时以迁移时间为起点。
-- Rollback: 回退前备份调度记录，停用调度后删除新增触发器、函数、索引及两列；会丢失受理时点。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '5s';
ALTER TABLE dh_governance_safety_static_task ADD COLUMN IF NOT EXISTS schedule_cursor timestamp NOT NULL DEFAULT LOCALTIMESTAMP;
ALTER TABLE dh_governance_safety_static_task_log ADD COLUMN IF NOT EXISTS scheduled_for timestamp;
COMMENT ON COLUMN dh_governance_safety_static_task.schedule_cursor IS '本轮上线或调整计划后，最后受理的计划时点';
COMMENT ON COLUMN dh_governance_safety_static_task_log.scheduled_for IS '此次调度的计划时点，手动或历史执行为空';
CREATE UNIQUE INDEX IF NOT EXISTS uk_safety_static_task_schedule_slot
    ON dh_governance_safety_static_task_log(task_id, scheduled_for) WHERE scheduled_for IS NOT NULL;

CREATE OR REPLACE FUNCTION dh_reset_static_task_schedule() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status IS DISTINCT FROM OLD.status OR NEW.cron_expression IS DISTINCT FROM OLD.cron_expression THEN
        NEW.schedule_cursor := LOCALTIMESTAMP;
    END IF;
    RETURN NEW;
END $$;
CREATE OR REPLACE TRIGGER reset_static_task_schedule BEFORE UPDATE OF status, cron_expression
    ON dh_governance_safety_static_task FOR EACH ROW EXECUTE FUNCTION dh_reset_static_task_schedule();
COMMIT;
