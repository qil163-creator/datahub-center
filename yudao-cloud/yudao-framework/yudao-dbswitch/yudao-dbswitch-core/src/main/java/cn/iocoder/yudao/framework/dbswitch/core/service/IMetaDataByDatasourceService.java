package cn.iocoder.yudao.framework.dbswitch.core.service;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnDescription;
import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnConstraints;
import cn.iocoder.yudao.framework.dbswitch.core.model.IndexDescription;
import cn.iocoder.yudao.framework.dbswitch.core.model.SchemaTableData;
import cn.iocoder.yudao.framework.dbswitch.core.model.SchemaTableMeta;
import cn.iocoder.yudao.framework.dbswitch.core.model.TableDescription;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface IMetaDataByDatasourceService {

    /**
     * 获取数据源对象
     *
     * @return
     */
    DataSource getDataSource();

    /**
     * 获取数据库的schema模式列表
     *
     * @return
     */
    List<String> querySchemaList();

    /**
     * 获取指定Schema下所有的表列表
     *
     * @param schemaName 模式名称
     * @return
     */
    List<TableDescription> queryTableList(String schemaName);

    /**
     * 获取物理表的DDL建表语句
     *
     * @param schemaName 模式名称
     * @param tableName  表名称
     * @return
     */
    String getTableDDL(String schemaName, String tableName);

    /**
     * 获取物理表的注释
     *
     * @param schemaName 模式名称
     * @param tableName  表名称
     * @return
     */
    String getTableRemark(String schemaName, String tableName);

    /**
     * 获取物理表的DDL建表语句
     *
     * @param schemaName 模式名称
     * @param tableName  表名称
     * @return
     */
    String getViewDDL(String schemaName, String tableName);

    /**
     * 获取指定schema.table的字段名列表
     *
     * @param schemaName 模式名称
     * @param tableName  表或视图名称
     * @return
     */
    List<String> queryTableColumnName(String schemaName, String tableName);

    /**
     * 获取指定schema.table的表结构字段信息
     *
     * @param schemaName 模式名称
     * @param tableName  表或视图名称
     * @return
     */
    List<ColumnDescription> queryTableColumnMeta(String schemaName, String tableName);

    /** 对不能仅使用可移植 JDBC 类型的映射，提供显式原生目录依据。 */
    default List<ColumnDescription> queryTableColumnMetaWithNativeEvidence(String schemaName, String tableName) {
        throw new UnsupportedOperationException("Native column metadata is unavailable from this provider");
    }

    /**
     * 读取表结构中的列定义。
     */
    List<ColumnDescription> queryTableColumnMetaOnly(String schemaName, String tableName);

    /**
     * 获取指定SQL结构字段信息
     *
     * @param querySql 查询的SQL语句
     * @return
     */
    List<ColumnDescription> querySqlColumnMeta(String querySql);

    /**
     * 获取表的主键信息字段列表
     *
     * @param schemaName
     * @param tableName
     * @return
     */
    List<String> queryTablePrimaryKeys(String schemaName, String tableName);

    /** 按精确列名读取源目录约束。未实现的产品返回 empty，执行失败则抛出异常。 */
    default Optional<Map<String, ColumnConstraints>> queryTableColumnConstraints(String schemaName, String tableName) {
        return Optional.empty();
    }

    /**
     * 获取表的索引列表（移植自 dbswitch 2.0.2），语义见 {@code IDatabaseInterface#queryTableIndexes}
     *
     * @param schemaName 模式名称
     * @param tableName  表名称
     * @return 索引列表（含主键背后的索引）
     */
    List<IndexDescription> queryTableIndexes(String schemaName, String tableName);

    /**
     * 测试数据库SQL查询
     *
     * @param sql 待查询的SQL语句
     */
    void testQuerySQL(String sql);

    /**
     * 获取表的元数据
     *
     * @param schemaName 模式名称
     * @param tableName  表名称
     * @return
     */
    SchemaTableMeta queryTableMeta(String schemaName, String tableName);

    /**
     * 获取表的数据内容
     *
     * @param schemaName 模式名称
     * @param tableName  表名称
     * @param rowCount   记录总数
     * @return
     */
    SchemaTableData queryTableData(String schemaName, String tableName, int rowCount);

    /**
     * 根据字段结构信息组装对应数据库的建表DDL语句
     *
     * @param type        目的数据库类型
     * @param fieldNames  字段结构信息
     * @param primaryKeys 主键字段信息
     * @param schemaName  模式名称
     * @param tableName   表名称
     * @param autoIncr    是否允许主键自增
     * @return 对应数据库的DDL建表语句
     */
    List<String> getDDLCreateTableSQL(ProductTypeEnum type, List<ColumnDescription> fieldNames,
            List<String> primaryKeys, String schemaName, String tableName, String tableRemarks,
            boolean autoIncr, Map<String, String> tblProperties);

    /** 逐次调用的显式类型映射策略；较早的第三方实现默认拒绝。 */
    default List<String> getDDLCreateTableSQL(ProductTypeEnum type, List<ColumnDescription> fieldNames,
            List<String> primaryKeys, String schemaName, String tableName, String tableRemarks,
            boolean autoIncr, Map<String, String> tblProperties,
            cn.iocoder.yudao.framework.dbswitch.core.schema.mapping.TypeMappingOptions typeMapping) {
        throw new UnsupportedOperationException("Explicit type mapping policy is not implemented");
    }

    /**
     * 根据要同步的字段添加目标表中不存在的字段
     *
     * @param targetSchemaName
     * @param targetTableName
     */
    void addNoExistColumnsByTarget(String targetSchemaName, String targetTableName,
            List<ColumnDescription> targetColumnDescriptions);
}
