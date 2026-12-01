-- Migration: 0317_governance_quality-work-order-id-unique.sql
-- Purpose: 为工单编号补齐问题行外键依赖的唯一索引，已有等效索引时跳过。
-- Depends on: 已存在的问题工单表及无重复的工单编号。
-- Target: 既有 PostgreSQL 库。尚未执行 0315 且缺少工单编号唯一索引的库应先执行此修复，再继续原顺序。
-- Repeatable: 可重复执行；检查有效、立即生效且覆盖全表的单列唯一索引。
-- Rollback: 已建立的问题明细外键依赖此索引，应保留。重复编号会阻止建索引，需核对历史记录后重试。
BEGIN;
SET LOCAL lock_timeout = '5s';
-- 部分旧库缺少工单编号唯一索引，行处置建立工单外键前须补齐。
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_index idx
        JOIN pg_catalog.pg_attribute col ON col.attrelid = idx.indrelid AND col.attname = 'id'
        WHERE idx.indrelid = '"datahub-center".dh_governance_quality_work_order'::regclass
          AND idx.indisunique AND idx.indisvalid AND idx.indimmediate
          AND idx.indpred IS NULL AND idx.indnkeyatts = 1 AND idx.indkey[0] = col.attnum
    ) THEN
        CREATE UNIQUE INDEX uk_dh_quality_work_order_id ON "datahub-center".dh_governance_quality_work_order (id);
    END IF;
END $$;
COMMIT;
