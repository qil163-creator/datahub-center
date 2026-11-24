-- Migration: 0303 数仓分层分类改为系统字典。
-- Purpose: 分层分类（贴源层/公共层/应用层）基本固定，不再以 CATEGORY 节点存放在 dh_modeling_dw_layer 中。
--          新增字典 modeling_dw_layer_category，分层改用 category 列保存字典值；现存的自定义分类按 CATEGORY_<原编号>
--          补为字典项，分层归类不丢失。随后物理删除分类节点，删除 parent_id、ancestors、level_no、node_type 四列及
--          对应约束和索引，并改写只依赖 node_type 的两个分层守卫函数。逻辑模型的 layer_id 只引用实际分层，不受影响。
-- Depends on: 0302_system_clear-demo-avatar.sql（编号前驱）；dh_modeling_dw_layer 为 CATEGORY/LAYER 两级结构；
--             system_dict_type、system_dict_data 及其序列；modeling_guard_layer_reference、modeling_guard_layer_change
--             及 trg_modeling_layer_change 触发器已由此前迁移建立。
-- Target: 已有 PostgreSQL 平台库的 "datahub-center" 模式；新库基线已包含本迁移。
-- Repeatable: 是；字典只补缺失项，不覆盖管理员维护的标签或状态；结构转换以 node_type 列是否存在为准，已转换的库再次执行不变更数据。
-- Rollback: 破坏性操作，提交后不可自动回滚：分类节点被物理删除，四个树形列被删除。执行前备份 dh_modeling_dw_layer
--           全表。回滚需按备份恢复四列及分类节点、删除 category 列，并恢复本迁移改写前的两个分层守卫函数。
--           执行前若仍有有效模型引用分类节点，迁移会报错并整笔回滚。
BEGIN;
SET LOCAL search_path TO "datahub-center", pg_catalog;
SET LOCAL lock_timeout = '5s';

SELECT setval('system_dict_type_seq', greatest((SELECT last_value FROM system_dict_type_seq), coalesce((SELECT max(id) FROM system_dict_type), 1)));
SELECT setval('system_dict_data_seq', greatest((SELECT last_value FROM system_dict_data_seq), coalesce((SELECT max(id) FROM system_dict_data), 1)));

INSERT INTO system_dict_type (id, name, type, status, remark, creator, updater)
SELECT nextval('system_dict_type_seq'), '数仓分层分类', 'modeling_dw_layer_category', 0,
       '数仓分层所属分类，键值保存在 dh_modeling_dw_layer.category', 'migration:0303', 'migration:0303'
WHERE NOT EXISTS (SELECT 1 FROM system_dict_type WHERE type = 'modeling_dw_layer_category' AND deleted = 0);

INSERT INTO system_dict_data (id, sort, label, value, dict_type, status, remark, creator, updater)
SELECT nextval('system_dict_data_seq'), s.sort, s.label, s.value, 'modeling_dw_layer_category', 0,
       s.remark, 'migration:0303', 'migration:0303'
FROM (VALUES
          (1, '贴源层', 'SOURCE', '接入并保留业务系统、日志、第三方等原始数据'),
          (2, '公共层', 'COMMON', '统一清洗、整合并沉淀可复用的公共数据'),
          (3, '应用层', 'APPLICATION', '面向具体业务场景加工的数据服务层')
     ) AS s(sort, label, value, remark)
WHERE NOT EXISTS (SELECT 1 FROM system_dict_data d
                  WHERE d.dict_type = 'modeling_dw_layer_category' AND d.value = s.value AND d.deleted = 0)
ORDER BY s.sort;

-- 守卫函数不再依赖 node_type；新版本同时兼容转换前后的表结构
CREATE OR REPLACE FUNCTION modeling_guard_layer_reference() RETURNS trigger LANGUAGE plpgsql AS $guard$
DECLARE v_status smallint;
BEGIN
    IF NEW.deleted<>0 OR NEW.layer_id IS NULL THEN RETURN NEW; END IF;
    IF TG_OP='UPDATE' AND NEW.layer_id IS NOT DISTINCT FROM OLD.layer_id THEN RETURN NEW; END IF;
    SELECT status INTO v_status FROM "datahub-center".dh_modeling_dw_layer
    WHERE id=NEW.layer_id AND deleted=0 FOR SHARE;
    IF NOT FOUND OR v_status<>0 THEN
        RAISE EXCEPTION '分层不存在或已停用' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $guard$;
COMMENT ON FUNCTION modeling_guard_layer_reference() IS '保护模型对有效分层的引用';

CREATE OR REPLACE FUNCTION modeling_guard_layer_change() RETURNS trigger LANGUAGE plpgsql SET search_path="datahub-center",pg_catalog AS $guard$
BEGIN
    IF TG_OP='UPDATE' AND ROW(NEW.deleted,NEW.status,NEW.layer_code,NEW.table_prefix,NEW.default_table_type)
       IS NOT DISTINCT FROM ROW(OLD.deleted,OLD.status,OLD.layer_code,OLD.table_prefix,OLD.default_table_type) THEN RETURN NEW; END IF;
    IF EXISTS(SELECT 1 FROM dh_modeling_logic_model WHERE layer_id=OLD.id AND deleted=0) THEN
        RAISE EXCEPTION '分层已被模型引用，不能删除、停用或改变技术配置' USING ERRCODE='23514';
    END IF;
    IF TG_OP='DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END $guard$;
COMMENT ON FUNCTION modeling_guard_layer_change() IS '阻止修改仍被模型引用的分层技术配置';

DO $dw_layer_category$
DECLARE referenced boolean;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                   WHERE table_schema = 'datahub-center' AND table_name = 'dh_modeling_dw_layer'
                     AND column_name = 'node_type') THEN
        RETURN;
    END IF;
    LOCK TABLE dh_modeling_dw_layer IN SHARE ROW EXCLUSIVE MODE;

    -- 模型只能引用实际分层；若历史数据违背该约定则停止，避免删除分类节点后留下悬空引用
    SELECT EXISTS (SELECT 1 FROM dh_modeling_logic_model m
                   JOIN dh_modeling_dw_layer c ON c.id = m.layer_id AND c.node_type = 'CATEGORY'
                   WHERE m.deleted = 0) INTO referenced;
    IF NOT referenced AND EXISTS (SELECT 1 FROM information_schema.columns
                                  WHERE table_schema = 'datahub-center' AND table_name = 'dh_modeling_concept_model'
                                    AND column_name = 'layer_id') THEN
        EXECUTE 'SELECT EXISTS (SELECT 1 FROM dh_modeling_concept_model m
                 JOIN dh_modeling_dw_layer c ON c.id = m.layer_id AND c.node_type = ''CATEGORY''
                 WHERE m.deleted = 0)' INTO referenced;
    END IF;
    IF referenced THEN
        RAISE EXCEPTION '存在引用分层分类节点的有效模型，请先改为引用实际分层后再执行 0303' USING ERRCODE = '23514';
    END IF;

    -- 自定义分类补为字典项，保留原名称、排序与说明
    INSERT INTO system_dict_data (id, sort, label, value, dict_type, status, remark, creator, updater)
    SELECT nextval('system_dict_data_seq'), 10 + coalesce(c.sort_order, 0), left(c.layer_name, 100), 'CATEGORY_' || c.id,
           'modeling_dw_layer_category', 0, left(c.description, 500), 'migration:0303', 'migration:0303'
    FROM dh_modeling_dw_layer c
    WHERE c.node_type = 'CATEGORY' AND c.deleted = 0
      AND c.layer_name NOT IN ('贴源层', '公共层', '应用层')
      AND NOT EXISTS (SELECT 1 FROM system_dict_data d
                      WHERE d.dict_type = 'modeling_dw_layer_category' AND d.value = 'CATEGORY_' || c.id AND d.deleted = 0)
    ORDER BY c.sort_order, c.id;

    ALTER TABLE dh_modeling_dw_layer ADD COLUMN IF NOT EXISTS category varchar(64);

    -- 有效分类按名称映射到内置字典值或自定义字典值；已删除分类下的历史分层按默认表类型归类
    UPDATE dh_modeling_dw_layer l
    SET category = coalesce(
            (SELECT CASE c.layer_name
                        WHEN '贴源层' THEN 'SOURCE'
                        WHEN '公共层' THEN 'COMMON'
                        WHEN '应用层' THEN 'APPLICATION'
                        ELSE CASE WHEN c.deleted = 0 THEN 'CATEGORY_' || c.id END
                    END
             FROM dh_modeling_dw_layer c
             WHERE c.id = l.parent_id AND c.node_type = 'CATEGORY'),
            CASE l.default_table_type
                WHEN 'SOURCE' THEN 'SOURCE'
                WHEN 'APPLICATION' THEN 'APPLICATION'
                ELSE 'COMMON'
            END)
    WHERE l.node_type = 'LAYER' AND l.category IS NULL;

    DELETE FROM dh_modeling_dw_layer WHERE node_type = 'CATEGORY';

    ALTER TABLE dh_modeling_dw_layer
        DROP CONSTRAINT IF EXISTS ck_dh_dw_layer_category_rule,
        DROP CONSTRAINT IF EXISTS ck_dh_dw_layer_level_no,
        DROP CONSTRAINT IF EXISTS ck_dh_dw_layer_node_type;
    DROP INDEX IF EXISTS idx_dh_dw_layer_ancestors;
    DROP INDEX IF EXISTS idx_dh_dw_layer_parent_id;
    ALTER TABLE dh_modeling_dw_layer
        DROP COLUMN IF EXISTS parent_id,
        DROP COLUMN IF EXISTS ancestors,
        DROP COLUMN IF EXISTS level_no,
        DROP COLUMN IF EXISTS node_type,
        ALTER COLUMN category SET NOT NULL,
        ALTER COLUMN layer_code SET NOT NULL,
        ALTER COLUMN table_prefix SET NOT NULL,
        ALTER COLUMN default_table_type SET NOT NULL;
END $dw_layer_category$;

CREATE INDEX IF NOT EXISTS idx_dh_dw_layer_category ON dh_modeling_dw_layer (category);
COMMENT ON COLUMN dh_modeling_dw_layer.category IS '分层分类，字典 modeling_dw_layer_category 的键值';
COMMENT ON COLUMN dh_modeling_dw_layer.layer_code IS '分层编码：ODS/DIM/DWD/DWS/ADS';
COMMENT ON COLUMN dh_modeling_dw_layer.table_prefix IS '默认表前缀，空串表示不加前缀';
COMMENT ON COLUMN dh_modeling_dw_layer.is_builtin IS '是否内置：0否 1是，内置分层不允许删除';

COMMIT;
