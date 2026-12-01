-- Migration: 0316_governance_quality-task-dispatch.sql
-- Purpose: 持久化质量任务实例的分组、优先级、延时及重试领取进度。
-- Depends on: 已有质量任务实例、冻结定义与运行租约字段。
-- Target: PostgreSQL 数据中台现有库及新库基线。
-- Repeatable: 可重复执行，仅首次为旧排队实例填充冻结配置和最早执行时间。
-- Rollback: 先停止领取并处理等待中的实例，回退应用可保留新增字段；删除字段会丢失调度记录。
BEGIN;
SET LOCAL lock_timeout = '5s';

ALTER TABLE "datahub-center".dh_governance_quality_task_instance
    ADD COLUMN IF NOT EXISTS worker_group varchar(64),
    ADD COLUMN IF NOT EXISTS priority varchar(16),
    ADD COLUMN IF NOT EXISTS due_at timestamp,
    ADD COLUMN IF NOT EXISTS attempt_count integer,
    ADD COLUMN IF NOT EXISTS first_start_time timestamp;
ALTER TABLE "datahub-center".dh_governance_quality_task_instance
    ALTER COLUMN worker_group SET DEFAULT 'default',
    ALTER COLUMN priority SET DEFAULT 'MID',
    ALTER COLUMN attempt_count SET DEFAULT 0;
COMMENT ON COLUMN "datahub-center".dh_governance_quality_task_instance.worker_group IS '实例冻结的执行 Worker 分组';
COMMENT ON COLUMN "datahub-center".dh_governance_quality_task_instance.priority IS '实例冻结的队列优先级：HIGH、MID、LOW';
COMMENT ON COLUMN "datahub-center".dh_governance_quality_task_instance.due_at IS '本次尝试最早可被 Worker 领取的时间';
COMMENT ON COLUMN "datahub-center".dh_governance_quality_task_instance.attempt_count IS '当前实例已开始执行的尝试次数';
COMMENT ON COLUMN "datahub-center".dh_governance_quality_task_instance.first_start_time IS '当前实例第一次被领取的时间';

-- 无有效冻结定义的旧实例仍可被领取并由执行器记录失败。
CREATE OR REPLACE FUNCTION pg_temp.quality_dispatch_task(snapshot text) RETURNS jsonb
LANGUAGE plpgsql AS $$
BEGIN
    RETURN snapshot::jsonb -> 'task';
EXCEPTION WHEN invalid_text_representation THEN
    RETURN NULL;
END $$;
WITH queued AS MATERIALIZED (
    SELECT id, pg_temp.quality_dispatch_task(definition_snapshot) AS task
    FROM "datahub-center".dh_governance_quality_task_instance
    WHERE deleted = 0 AND instance_status = 'QUEUED' AND due_at IS NULL
)
UPDATE "datahub-center".dh_governance_quality_task_instance i
SET worker_group = COALESCE(NULLIF(trim(queued.task ->> 'workerGroup'), ''), 'default'),
    priority = COALESCE(NULLIF(queued.task ->> 'priority', ''), 'MID'),
    due_at = i.create_time + CASE WHEN (queued.task ->> 'delayExecTime') ~ '^[0-9]{1,4}$'
        THEN (queued.task ->> 'delayExecTime')::int ELSE 0 END * interval '1 minute',
    attempt_count = 0
FROM queued WHERE i.id = queued.id;

CREATE INDEX IF NOT EXISTS idx_quality_instance_ready
    ON "datahub-center".dh_governance_quality_task_instance
    (worker_group, (CASE priority WHEN 'HIGH' THEN 0 WHEN 'LOW' THEN 2 ELSE 1 END), due_at NULLS FIRST, id)
    WHERE deleted = 0 AND instance_status = 'QUEUED';
COMMIT;
