-- Migration: 0307 整库同步 DataX 运行与操作权限
-- Purpose: 新整库同步配置默认使用 DataX，补齐发布、调度和手动运行的独立权限。
-- Depends on: 0237_dataforge_full-sync-wizard.sql；0253_dataforge_full-sync-menu.sql；按全局编号继续 0306。
-- Target: 已有 PostgreSQL 平台库；新库基线包含本迁移。
-- Repeatable: 是，重复设置相同默认值，按权限和角色授权身份补齐。
-- Rollback: 先下线新工作流及调度，再按需恢复旧默认值和撤回新增角色授权，保留现有任务数据。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '10s';

ALTER TABLE dh_dataforge_full_sync_wizard
    ALTER COLUMN execution_mode SET DEFAULT 'DOLPHIN_DATAX';
COMMENT ON COLUMN dh_dataforge_full_sync_wizard.execution_mode IS '整库同步执行器；新配置使用受管 DataX，旧配置保留原执行器标识';

LOCK TABLE system_menu, system_role_menu IN SHARE ROW EXCLUSIVE MODE;
DO $full_sync_permissions$
DECLARE
    page_id bigint;
    item record;
    menu_id_value bigint;
    high_id bigint;
BEGIN
    SELECT id INTO STRICT page_id FROM system_menu
    WHERE component = 'dataforge/fullsync/index' AND permission = 'dataforge:full-sync:query'
          AND type = 2 AND deleted = 0;

    FOR item IN SELECT * FROM (VALUES
        ('dataforge:full-sync:release', '发布或下线整库同步', 4),
        ('dataforge:full-sync:schedule', '启停整库同步调度', 5),
        ('dataforge:full-sync:run', '手动运行整库同步', 6)
    ) AS permissions(code, label, sort)
    LOOP
        IF EXISTS (SELECT 1 FROM system_menu
                   WHERE permission = item.code AND deleted = 0
                         AND (parent_id <> page_id OR type <> 3)) THEN
            RAISE EXCEPTION '整库同步权限归属冲突：%', item.code;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM system_menu WHERE permission = item.code AND deleted = 0) THEN
            SELECT greatest(coalesce(max(id), 0), (SELECT last_value FROM system_menu_seq),
                            (SELECT last_value FROM system_menu_id_seq)) + 1
            INTO menu_id_value FROM system_menu;
            INSERT INTO system_menu (id, name, permission, type, sort, parent_id, path, status,
                                     visible, keep_alive, always_show, creator, updater, deleted)
            VALUES (menu_id_value, item.label, item.code, 3, item.sort, page_id, '', 0,
                    true, true, true, 'migration:0307', 'migration:0307', 0);
        END IF;
    END LOOP;

    SELECT greatest(coalesce(max(id), 0), (SELECT last_value FROM system_menu_seq),
                    (SELECT last_value FROM system_menu_id_seq)) INTO high_id FROM system_menu;
    PERFORM setval('system_menu_seq', high_id);
    PERFORM setval('system_menu_id_seq', high_id);

    SELECT greatest(coalesce(max(id), 0), (SELECT last_value FROM system_role_menu_seq))
    INTO high_id FROM system_role_menu;
    INSERT INTO system_role_menu (id, role_id, menu_id, tenant_id, creator, updater, deleted)
    SELECT high_id + row_number() OVER (ORDER BY r.id, r.tenant_id, m.id), r.id, m.id, r.tenant_id,
           'migration:0307', 'migration:0307', 0
    FROM system_role r CROSS JOIN system_menu m
    WHERE r.code = 'super_admin' AND r.deleted = 0 AND m.parent_id = page_id AND m.deleted = 0
          AND m.permission IN ('dataforge:full-sync:release', 'dataforge:full-sync:schedule', 'dataforge:full-sync:run')
          AND NOT EXISTS (SELECT 1 FROM system_role_menu old WHERE old.role_id = r.id
                          AND old.tenant_id = r.tenant_id AND old.menu_id = m.id AND old.deleted = 0);
    SELECT greatest(coalesce(max(id), 0), (SELECT last_value FROM system_role_menu_seq))
    INTO high_id FROM system_role_menu;
    PERFORM setval('system_role_menu_seq', high_id);
END $full_sync_permissions$;

COMMIT;
