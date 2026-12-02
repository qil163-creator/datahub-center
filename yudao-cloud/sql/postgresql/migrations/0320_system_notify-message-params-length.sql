-- Migration: 0320 站内信模板参数支持长链接
-- Target: PostgreSQL datahub-center schema
-- Purpose: 保存完整的站内信模板参数，支持携带实例名称、版本和运维跳转链接的运行告警。
-- Precondition: 系统站内信表已存在。
-- Depends on: 0319
-- Repeatable: yes
-- Rollback: 事务失败自动回滚；提交后保留已有长参数，使用后续迁移修复。

BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;

DO $notify_params$
DECLARE
    current_type regtype;
BEGIN
    SELECT atttypid INTO current_type FROM pg_attribute
    WHERE attrelid = 'system_notify_message'::regclass AND attname = 'template_params'
      AND attnum > 0 AND NOT attisdropped;
    IF current_type = 'varchar'::regtype THEN
        ALTER TABLE system_notify_message ALTER COLUMN template_params TYPE text;
    ELSIF current_type IS DISTINCT FROM 'text'::regtype THEN
        RAISE EXCEPTION '0320 请核对 system_notify_message.template_params 的类型';
    END IF;
END $notify_params$;

COMMIT;
