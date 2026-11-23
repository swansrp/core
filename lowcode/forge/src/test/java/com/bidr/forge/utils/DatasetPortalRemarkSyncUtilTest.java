package com.bidr.forge.utils;

import com.bidr.admin.dao.entity.SysPortalColumn;
import com.bidr.forge.dao.entity.SysDatasetColumn;
import com.bidr.forge.dao.entity.SysDatasetTable;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Portal 列名回写 Dataset 备注的映射规则测试。
 */
public class DatasetPortalRemarkSyncUtilTest {

    @Test
    public void testDbFieldExactMatchWritesChineseNames() {
        SysDatasetColumn orderNo = datasetColumn(1L, "orderNo", "Order No");
        SysDatasetColumn amount = datasetColumn(2L, "amount", null);
        List<SysDatasetColumn> datasetColumns = new ArrayList<>(Arrays.asList(orderNo, amount));

        List<SysPortalColumn> portalColumns = Arrays.asList(
                portalColumn("orderNo", "orderNo", "订单编号"),
                portalColumn("amount", "amount", "金额"));

        DatasetPortalRemarkSyncUtil.Result result = DatasetPortalRemarkSyncUtil.resolve(portalColumns, datasetColumns);

        Assert.assertEquals(result.getUpdated(), 2);
        Assert.assertEquals(result.getRemarkByColumnId().get(1L), "订单编号");
        Assert.assertEquals(result.getRemarkByColumnId().get(2L), "金额");
        Assert.assertEquals(result.getUnmatched(), 0);
    }

    @Test
    public void testPropertyFallbackWhenDbFieldDiffers() {
        SysDatasetColumn userName = datasetColumn(1L, "userName", "User Name");
        List<SysDatasetColumn> datasetColumns = new ArrayList<>(Collections.singletonList(userName));

        // dbField 与 alias 不一致（人工改过 property），按 property 兜底命中
        List<SysPortalColumn> portalColumns = Collections.singletonList(
                portalColumn("userName", "manual_field", "姓名"));

        DatasetPortalRemarkSyncUtil.Result result = DatasetPortalRemarkSyncUtil.resolve(portalColumns, datasetColumns);

        Assert.assertEquals(result.getUpdated(), 1);
        Assert.assertEquals(result.getRemarkByColumnId().get(1L), "姓名");
    }

    @Test
    public void testEnglishDisplayNameDoesNotOverrideChineseRemark() {
        SysDatasetColumn status = datasetColumn(1L, "status", "状态");
        List<SysDatasetColumn> datasetColumns = new ArrayList<>(Collections.singletonList(status));

        List<SysPortalColumn> portalColumns = Collections.singletonList(
                portalColumn("status", "status", "Status"));

        DatasetPortalRemarkSyncUtil.Result result = DatasetPortalRemarkSyncUtil.resolve(portalColumns, datasetColumns);

        Assert.assertEquals(result.getUpdated(), 0);
        Assert.assertEquals(result.getSkipped(), 1);
        Assert.assertTrue(result.getRemarkByColumnId().isEmpty());
    }

    @Test
    public void testEnglishDisplayNameMayOverrideEnglishRemark() {
        SysDatasetColumn status = datasetColumn(1L, "status", "Old Status");
        List<SysDatasetColumn> datasetColumns = new ArrayList<>(Collections.singletonList(status));

        List<SysPortalColumn> portalColumns = Collections.singletonList(
                portalColumn("status", "status", "Status"));

        DatasetPortalRemarkSyncUtil.Result result = DatasetPortalRemarkSyncUtil.resolve(portalColumns, datasetColumns);

        Assert.assertEquals(result.getUpdated(), 1);
        Assert.assertEquals(result.getRemarkByColumnId().get(1L), "Status");
    }

    @Test
    public void testUnchangedAndUnmatchedCounts() {
        SysDatasetColumn first = datasetColumn(1L, "first", "甲");
        List<SysDatasetColumn> datasetColumns = new ArrayList<>(Collections.singletonList(first));

        List<SysPortalColumn> portalColumns = Arrays.asList(
                portalColumn("first", "first", "甲"),
                portalColumn("ghost", "ghost", "无对应"));

        DatasetPortalRemarkSyncUtil.Result result = DatasetPortalRemarkSyncUtil.resolve(portalColumns, datasetColumns);

        Assert.assertEquals(result.getUpdated(), 0);
        Assert.assertEquals(result.getUnchanged(), 1);
        Assert.assertEquals(result.getUnmatched(), 1);
    }

    @Test
    public void testSameDatasetColumnMatchedOnlyOnce() {
        SysDatasetColumn amount = datasetColumn(1L, "amount", "Amount");
        List<SysDatasetColumn> datasetColumns = new ArrayList<>(Collections.singletonList(amount));

        List<SysPortalColumn> portalColumns = Arrays.asList(
                portalColumn("amount", "amount", "金额"),
                portalColumn("amountCopy", "amount", "金额副本"));

        DatasetPortalRemarkSyncUtil.Result result = DatasetPortalRemarkSyncUtil.resolve(portalColumns, datasetColumns);

        Assert.assertEquals(result.getUpdated(), 1);
        Assert.assertEquals(result.getRemarkByColumnId().get(1L), "金额");
        Assert.assertEquals(result.getUnmatched(), 1);
    }

    @Test
    public void testDisplayNameNewlineFlattened() {
        SysDatasetColumn orderNo = datasetColumn(1L, "orderNo", "Order No");
        List<SysDatasetColumn> datasetColumns = new ArrayList<>(Collections.singletonList(orderNo));

        List<SysPortalColumn> portalColumns = Collections.singletonList(
                portalColumn("orderNo", "orderNo", "订单\n编号"));

        DatasetPortalRemarkSyncUtil.Result result = DatasetPortalRemarkSyncUtil.resolve(portalColumns, datasetColumns);

        Assert.assertEquals(result.getRemarkByColumnId().get(1L), "订单 编号");
    }

    @Test
    public void testRebuiltSqlCarriesWrittenBackRemarks() {
        SysDatasetColumn id = datasetColumn(1L, "id", "主键");
        SysDatasetColumn orderNo = datasetColumn(2L, "orderNo", "Order No");
        List<SysDatasetColumn> datasetColumns = new ArrayList<>(Arrays.asList(id, orderNo));

        List<SysPortalColumn> portalColumns = Arrays.asList(
                portalColumn("id", "id", "主键"),
                portalColumn("orderNo", "orderNo", "订单编号"));

        DatasetPortalRemarkSyncUtil.Result result = DatasetPortalRemarkSyncUtil.resolve(portalColumns, datasetColumns);
        for (SysDatasetColumn column : datasetColumns) {
            String remark = result.getRemarkByColumnId().get(column.getId());
            if (remark != null) {
                column.setRemark(remark);
            }
        }

        SysDatasetTable table = new SysDatasetTable();
        table.setTableSql("t_order");
        table.setTableAlias("o");
        table.setTableOrder(1);

        String sql = PortalDatasetSqlUtil.buildQuerySql(Collections.singletonList(table), datasetColumns, true);

        Assert.assertTrue(sql.contains("id, -- 主键"), sql);
        Assert.assertTrue(sql.contains("orderNo -- 订单编号"), sql);
    }

    private static SysDatasetColumn datasetColumn(Long id, String alias, String remark) {
        SysDatasetColumn column = new SysDatasetColumn();
        column.setId(id);
        column.setColumnSql(alias);
        column.setColumnAlias(alias);
        column.setRemark(remark);
        return column;
    }

    private static SysPortalColumn portalColumn(String property, String dbField, String displayName) {
        SysPortalColumn column = new SysPortalColumn();
        column.setProperty(property);
        column.setDbField(dbField);
        column.setDisplayName(displayName);
        return column;
    }
}