-- Migration: 0314_asset_demand-match-linked-grant.sql
-- Purpose: 保存需求方关联已有授权时确认交付的物理字段，用于验收复核。
-- Depends on: 0169_datahub_remove-business-tenancy.sql；需求匹配表已存在。
-- Target: PostgreSQL 平台库的 datahub-center 模式。
-- Repeatable: 是，重放保留已有匹配及其交付范围。
-- Rollback: 可先回退应用并保留此列；删除列前应备份已经确认的字段证据。
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER TABLE "datahub-center".dh_market_demand_match ADD COLUMN IF NOT EXISTS linked_grant_columns text;
COMMENT ON COLUMN "datahub-center".dh_market_demand_match.linked_grant_columns IS '需求方关联已有授权时确认的交付物理字段（JSON 数组）；其他匹配方式为空';
COMMIT;
