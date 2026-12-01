-- Migration: 0315_governance_quality-issue-row-actions.sql
-- Purpose: 扩展问题明细处置状态和批量审计，绑定实际整改问题工单。
-- Depends on: 0189_governance_quality-task-report.sql 和既有质量问题工单表。
-- Target: existing PostgreSQL database, datahub-center schema
-- Repeatable: yes, additive column and named replacement checks.
-- Rollback: 回退应用时保留新状态与历史审计。恢复旧约束前须先处理新状态，备份工单关联。
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER TABLE "datahub-center".dh_governance_quality_issue_row_state
    ADD COLUMN IF NOT EXISTS work_order_id bigint REFERENCES "datahub-center".dh_governance_quality_work_order(id),
    DROP CONSTRAINT IF EXISTS dh_governance_quality_issue_row_state_state_check,
    ADD CONSTRAINT dh_governance_quality_issue_row_state_state_check CHECK (state IN ('UNPROCESSED', 'IGNORED', 'DEFERRED', 'PENDING_REPAIR'));
COMMENT ON COLUMN "datahub-center".dh_governance_quality_issue_row_state.work_order_id IS '本行最近一次重新修复关联的问题工单编号';
ALTER TABLE "datahub-center".dh_governance_quality_issue_row_audit
    ADD COLUMN IF NOT EXISTS work_order_id bigint REFERENCES "datahub-center".dh_governance_quality_work_order(id),
    DROP CONSTRAINT IF EXISTS dh_governance_quality_issue_row_audit_action_check,
    ADD CONSTRAINT dh_governance_quality_issue_row_audit_action_check CHECK (action IN ('IGNORE', 'REMARK', 'DEFER', 'RETRY_REPAIR', 'UNDO_IGNORE', 'UNDO_DEFER', 'RETURN')),
    DROP CONSTRAINT IF EXISTS dh_governance_quality_issue_row_audit_before_state_check,
    ADD CONSTRAINT dh_governance_quality_issue_row_audit_before_state_check CHECK (before_state IN ('UNPROCESSED', 'IGNORED', 'DEFERRED', 'PENDING_REPAIR')),
    DROP CONSTRAINT IF EXISTS dh_governance_quality_issue_row_audit_after_state_check,
    ADD CONSTRAINT dh_governance_quality_issue_row_audit_after_state_check CHECK (after_state IN ('UNPROCESSED', 'IGNORED', 'DEFERRED', 'PENDING_REPAIR'));
COMMENT ON COLUMN "datahub-center".dh_governance_quality_issue_row_audit.work_order_id IS '本行最近一次重新修复关联的问题工单编号';
COMMENT ON COLUMN "datahub-center".dh_governance_quality_issue_row_state.state IS '问题行处置状态：未处理、已忽略、暂缓修复、已提交整改';
COMMENT ON COLUMN "datahub-center".dh_governance_quality_issue_row_audit.action IS '本次处置动作，包括备注、忽略、暂缓、重新修复、撤销与退回';
COMMIT;
