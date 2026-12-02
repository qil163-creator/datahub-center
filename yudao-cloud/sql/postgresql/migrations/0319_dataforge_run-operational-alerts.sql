-- Migration: 0319 数据研发运行告警扩展
-- Target: PostgreSQL datahub-center schema
-- Purpose: 登记有证据的漏调度、排队过久和目标零产出，增加受管整库同步告警和运维跳转参数。
-- Precondition: 已应用 0292 运行告警与整库同步向导表相关迁移。
-- Depends on: 0318
-- Repeatable: yes
-- Rollback: 部署前事务失败自动回滚；已登记新事件后须保留其审计记录，使用后续迁移修复。

BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;

ALTER TABLE dh_dataforge_run_alert ADD COLUMN IF NOT EXISTS event_key varchar(128) NOT NULL DEFAULT '';
COMMENT ON COLUMN dh_dataforge_run_alert.event_key IS '计划时点、目标批次或外部实例的稳定身份；平台运行告警使用空字符串';
ALTER TABLE dh_dataforge_run_alert DROP CONSTRAINT IF EXISTS ck_dh_dataforge_run_alert_kind;
ALTER TABLE dh_dataforge_run_alert ADD CONSTRAINT ck_dh_dataforge_run_alert_kind
    CHECK (source_kind IN ('DEVELOPMENT', 'DATA_ACCESS', 'ETL', 'INTEGRATION', 'JOB', 'FULL_SYNC'));
ALTER TABLE dh_dataforge_run_alert DROP CONSTRAINT IF EXISTS ck_dh_dataforge_run_alert_event;
ALTER TABLE dh_dataforge_run_alert ADD CONSTRAINT ck_dh_dataforge_run_alert_event
    CHECK (event_type IN ('FAILURE', 'MISSED', 'QUEUED', 'NO_OUTPUT'));
DROP INDEX IF EXISTS uk_dh_dataforge_run_alert_target;
CREATE UNIQUE INDEX uk_dh_dataforge_run_alert_target
    ON dh_dataforge_run_alert (source_kind, run_id, event_type, event_key, channel, receiver_user_id);
COMMENT ON TABLE dh_dataforge_run_alert IS '数据研发任务运行告警投递记录';
COMMENT ON COLUMN dh_dataforge_run_alert.event_type IS '告警类型：运行失败、漏调度、排队过久、目标零产出';
COMMENT ON COLUMN dh_dataforge_run_alert.run_id IS '平台运行、尚无运行的计划任务或受管整库任务编号；配合事件身份唯一定位';

ALTER TABLE dh_dataforge_full_sync_wizard ADD COLUMN IF NOT EXISTS alert_probed_at timestamp(6);
COMMENT ON COLUMN dh_dataforge_full_sync_wizard.alert_probed_at IS '上次检查调度器告警的时间，用于公平轮询；不代表取得运行状态';
CREATE INDEX IF NOT EXISTS idx_dh_dataforge_fullsync_alert_probe
    ON dh_dataforge_full_sync_wizard (alert_probed_at NULLS FIRST, id)
    WHERE deleted=0 AND ds_project_code IS NOT NULL AND ds_workflow_code IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_dh_dataforge_job_queued_alert
    ON dh_dataforge_job_record (queued_time, id)
    WHERE deleted=0 AND origin='PLATFORM' AND status='WAITING' AND queue_state='QUEUED';
CREATE INDEX IF NOT EXISTS idx_dh_dataforge_dev_queued_alert
    ON dh_dataforge_dev_record (create_time, id)
    WHERE deleted=0 AND status='WAITING' AND start_time IS NULL AND ds_instance_id IS NULL;
CREATE INDEX IF NOT EXISTS idx_dh_dataforge_etl_output_alert
    ON dh_dataforge_etl_record (pipeline_id, end_time, id)
    WHERE deleted=0 AND run_status=3 AND scheduled_time IS NOT NULL;

DO $ops_alert_template$
DECLARE
    template_sequence regclass;
    next_id bigint;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtext('dataforge_run_event'));
    IF NOT EXISTS (SELECT 1 FROM system_notify_template
                   WHERE code = 'dataforge_run_event' AND deleted = 0) THEN
        template_sequence := COALESCE(pg_get_serial_sequence('"datahub-center".system_notify_template', 'id')::regclass,
                                      to_regclass('"datahub-center".system_notify_template_seq'));
        IF template_sequence IS NULL THEN
            RAISE EXCEPTION '0319 缺少站内信模板主键序列';
        END IF;
        LOOP
            next_id := nextval(template_sequence);
            EXIT WHEN NOT EXISTS (SELECT 1 FROM system_notify_template WHERE id = next_id);
        END LOOP;
        INSERT INTO system_notify_template
            (id, name, code, nickname, content, type, params, status, remark, creator, updater, deleted)
        VALUES (next_id, '数据研发-运行告警', 'dataforge_run_event', '数据研发',
                '{kindName}任务「{taskName}」{eventName}（{runName}，时间 {failTime}，运行版本 {version}）。查看运维：{opsPath}',
                2, '["kindName","taskName","eventName","runName","failTime","version","opsPath"]', 0,
                '站内信携带平台相对运维入口。日志和操作仍按现有权限校验。', '1', '1', 0);
    END IF;
END $ops_alert_template$;

COMMIT;
