-- Migration: 0312 敏感访问审计关联号
-- Purpose: 同一业务访问的分段审计使用同一个关联号，历史记录沿用日志主键统计。
-- Depends on: 0311_governance_safety-field-tag-recovery.sql。
-- Target: 已有 PostgreSQL 平台库，在单个事务中执行。
-- Repeatable: 是；仅增加可空字段与中文说明，不改写历史数据。
-- Rollback: 先回退读写该列的应用；保留该列即可兼容旧版本。删除该列会丢失新增的关联信息。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '5s';
ALTER TABLE dh_governance_safety_access_log ADD COLUMN IF NOT EXISTS access_request_id varchar(36);
COMMENT ON COLUMN dh_governance_safety_access_log.access_request_id IS '同一次业务访问的关联号，多个预览样本共享';
COMMENT ON COLUMN dh_governance_safety_access_log.masked_flag IS '实际返回状态：1 已脱敏，0 明文';
COMMIT;
