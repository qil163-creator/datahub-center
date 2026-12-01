package cn.iocoder.yudao.framework.dbswitch.core.model;

/** 源目录确认的列约束：复合外键的成员均为外键，复合唯一键的成员本身不具备单列唯一性。 */
public record ColumnConstraints(boolean foreignKey, boolean unique) {
}
