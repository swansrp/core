package com.bidr.forge.dao.schema;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.LinkedHashMap;

/**
 * 快照表历史结构修复腿的形状断言。
 * <p>
 * 曾经出现：库里的 sys_dataset_sql_snapshot 被手工重建后丢失主键/自增，
 * 实体按 IdType.AUTO 插入时省略 id，报 "Field 'id' doesn't have a default value"。
 * v1 升级必须同时补索引与 AUTO_INCREMENT；缺任一条都修不好。
 * </p>
 */
public class SysDatasetSqlSnapshotSchemaTest {

    @Test
    public void upgradeV1RepairsAutoIncrement() {
        LinkedHashMap<Integer, String> scripts = new SysDatasetSqlSnapshotSchema().getUpgradeScripts();

        Assert.assertEquals(scripts.size(), 1);
        String sql = scripts.get(1).toUpperCase();
        Assert.assertTrue(sql.contains("ADD INDEX"), sql);
        Assert.assertTrue(sql.contains("MODIFY COLUMN"), sql);
        Assert.assertTrue(sql.contains("AUTO_INCREMENT"), sql);
    }

    @Test
    public void createDdlKeepsAutoIncrementPrimaryKey() {
        String ddl = new SysDatasetSqlSnapshotSchema().getCreateSql().toUpperCase();
        Assert.assertTrue(ddl.contains("`ID` BIGINT(20) NOT NULL AUTO_INCREMENT"), ddl);
        Assert.assertTrue(ddl.contains("PRIMARY KEY (`ID`)"), ddl);
    }
}