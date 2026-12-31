package com.bidr.forge.engine.driver;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.bidr.forge.bo.DatasetColumns;
import com.bidr.forge.dao.entity.SysDataset;
import com.bidr.forge.dao.entity.SysDatasetColumn;
import com.bidr.forge.dao.entity.SysDatasetTable;
import com.bidr.forge.dao.repository.SysDatasetColumnService;
import com.bidr.forge.dao.repository.SysDatasetService;
import com.bidr.forge.dao.repository.SysDatasetTableService;
import com.bidr.forge.engine.DriverCapability;
import com.bidr.forge.engine.PortalDataMode;
import com.bidr.forge.engine.builder.DatasetSqlBuilder;
import com.bidr.forge.engine.builder.SqlBuilder;
import com.bidr.forge.service.perm.ColumnAliasMap;
import com.bidr.forge.service.statistic.DatasetStatisticQueryContext;
import com.bidr.forge.service.statistic.DriverStatisticSupportService;
import com.bidr.forge.service.statistic.PivotSqlParts;
import com.bidr.forge.service.statistic.SummarySqlParts;
import com.bidr.kernel.jdbc.JdbcConnectService;
import com.bidr.kernel.utils.FuncUtil;
import com.bidr.kernel.vo.common.IdPidReqVO;
import com.bidr.kernel.vo.common.IdReqVO;
import com.bidr.kernel.vo.common.TreeDataItemVO;
import com.bidr.kernel.vo.common.TreeDataResVO;
import com.bidr.kernel.vo.portal.AdvancedQueryReq;
import com.bidr.kernel.vo.portal.statistic.AdvancedPivotReq;
import com.bidr.kernel.vo.portal.statistic.AdvancedStatisticReq;
import com.bidr.kernel.vo.portal.statistic.AdvancedSummaryReq;
import com.bidr.kernel.vo.portal.statistic.StatisticRes;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Dataset驱动实现
 * 支持多表联接视图的只读查询，支持复杂表达式（CASE WHEN等）
 *
 * @author Sharp
 * @since 2025-11-24
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DatasetDriver implements PortalDriver<Map<String, Object>> {

    private final SysDatasetService sysDatasetService;
    private final SysDatasetTableService sysDatasetTableService;
    private final SysDatasetColumnService sysDatasetColumnService;
    private final JdbcConnectService jdbcConnectService;
    private final DriverStatisticSupportService driverStatisticSupportService;

    @Override
    public DriverCapability getCapability() {
        return DriverCapability.readOnly();
    }

    @Override
    public PortalDataMode getDataMode() {
        return PortalDataMode.DATASET;
    }

    @Override
    public SqlBuilder getSqlBuilder(String portalName, Long roleId) {
        Long datasetId = getDatasetIdFromPortal(portalName, roleId);
        SysDataset dataset = sysDatasetService.selectById(datasetId);
        List<SysDatasetTable> datasets = sysDatasetTableService.getByDatasetId(datasetId);
        List<SysDatasetColumn> columns = retainPermittedDatasetColumns(sysDatasetColumnService.getByDatasetId(datasetId));
        return new DatasetSqlBuilder(datasetId, datasets, columns, dataset == null ? null : dataset.getBaseFilter());
    }

    @Override
    public JdbcConnectService getJdbcConnectService() {
        return jdbcConnectService;
    }

    @Override
    public String getDataSource(String portalName, Long roleId) {
        Long datasetId = getDatasetIdFromPortal(portalName, roleId);
        SysDataset dataset = sysDatasetService.selectById(datasetId);
        if (dataset == null) {
            LoggerFactory.getLogger(getClass()).warn("未找到Dataset配置，使用默认数据源，datasetId: {}", datasetId);
            return null;
        }
        return dataset.getDataSource();
    }

    @Override
    public boolean isEmptyQuerySource(String portalName, Long roleId) {
        Long datasetId = getDatasetIdFromPortal(portalName, roleId);
        return sysDatasetTableService.getByDatasetId(datasetId).isEmpty();
    }

    @Override
    public Page<Map<String, Object>> queryPage(AdvancedQueryReq req, String portalName, Long roleId) {
        Long datasetId = getDatasetIdFromPortal(portalName, roleId);
        List<SysDatasetTable> datasets = sysDatasetTableService.getByDatasetId(datasetId);

        if (datasets.isEmpty()) {
            return new Page<>(req.getCurrentPage(), req.getPageSize());
        }

        return doQueryPage(req, portalName, roleId);
    }

    @Override
    public List<Map<String, Object>> queryList(AdvancedQueryReq req, String portalName, Long roleId) {
        return doQueryList(req, portalName, roleId);
    }

    @Override
    public Map<String, Object> queryOne(AdvancedQueryReq req, String portalName, Long roleId) {
        Long datasetId = getDatasetIdFromPortal(portalName, roleId);
        List<SysDatasetTable> datasets = sysDatasetTableService.getByDatasetId(datasetId);

        if (datasets.isEmpty()) {
            return null;
        }

        return doQueryOne(req, portalName, roleId);
    }

    @Override
    public Map<String, Object> selectById(Object id, String portalName, Long roleId) {
        throw new UnsupportedOperationException("Dataset模式不支持按主键ID查询操作");
    }

    @Override
    public List<Map<String, Object>> getAllData(String portalName, Long roleId) {
        AdvancedQueryReq req = new AdvancedQueryReq();
        return queryList(req, portalName, roleId);
    }

    @Override
    public int insert(Map<String, Object> data, String portalName, Long roleId) {
        throw new UnsupportedOperationException("Dataset模式不支持INSERT操作");
    }

    @Override
    public int batchInsert(List<Map<String, Object>> dataList, String portalName, Long roleId) {
        throw new UnsupportedOperationException("Dataset模式不支持INSERT操作");
    }

    @Override
    public int update(Map<String, Object> data, String portalName, Long roleId) {
        throw new UnsupportedOperationException("Dataset模式不支持UPDATE操作");
    }

    @Override
    public int batchUpdate(List<Map<String, Object>> dataList, String portalName, Long roleId) {
        throw new UnsupportedOperationException("Dataset模式不支持UPDATE操作");
    }

    @Override
    public int delete(Object id, String portalName, Long roleId) {
        throw new UnsupportedOperationException("Dataset模式不支持DELETE操作");
    }

    @Override
    public int batchDelete(List<Object> ids, String portalName, Long roleId) {
        throw new UnsupportedOperationException("Dataset模式不支持DELETE操作");
    }

    // ========== 统计方法（暂不支持） ==========

    @Override
    public Long count(AdvancedQueryReq req, String portalName, Long roleId) {
        Long datasetId = getDatasetIdFromPortal(portalName, roleId);
        List<SysDatasetTable> datasets = sysDatasetTableService.getByDatasetId(datasetId);

        if (datasets.isEmpty()) {
            return 0L;
        }

        return doCount(req, portalName, roleId);
    }

    @Override
    public Map<String, Object> summary(AdvancedSummaryReq req, String portalName, Long roleId) {
        DatasetColumns datasetColumns = driverStatisticSupportService.getDatasetColumns(portalName);
        // 保存当前线程进入本方法前的数据源（可能为空=默认），用于后续精确恢复
        String prevDataSource = jdbcConnectService.getCurrentDataSourceName();

        // 1) 先在“进入方法前的数据源”里读取 Dataset 配置表
        List<SysDatasetTable> datasets;
        List<SysDatasetColumn> columns;
        if (FuncUtil.isNotEmpty(prevDataSource)) {
            try (JdbcConnectService.DataSourceScope ignored = jdbcConnectService.switchDataSourceScope(prevDataSource)) {
                datasets = sysDatasetTableService.getByDatasetId(datasetColumns.getId());
                columns = sysDatasetColumnService.getByDatasetId(datasetColumns.getId());
            }
        } else {
            datasets = sysDatasetTableService.getByDatasetId(datasetColumns.getId());
            columns = sysDatasetColumnService.getByDatasetId(datasetColumns.getId());
        }

        // 列级授权：无权列不进入内层子查询与上下文，避免被直传真实列名绕过
        columns = retainPermittedDatasetColumns(columns);

        // 汇总 SQL 的条件拼在预览子查询的“外层”，外层只能看到 columnAlias（驼峰输出列名），
        // 看不到物理列；用 portal 的 buildAliasMap（value=columnSql）会拼出 t.pmp_state 这种外层不可见的列
        Map<String, String> aliasMap = buildStatisticAliasMap(columns);

        // 2) 在 Dataset 指定的数据源中执行统计 SQL
        Set<String> hiddenFields = resolveHiddenColumnFields(portalName);
        if (FuncUtil.isEmpty(datasetColumns.getDataSource())) {
            DatasetStatisticQueryContext ctx = new DatasetStatisticQueryContext(datasetColumns, datasets, columns, datasetColumns.getBaseFilter());
            Map<String, Object> result = driverStatisticSupportService.summary(jdbcConnectService, req, ctx, aliasMap);
            ColumnAliasMap.blankHiddenColumns(result, hiddenFields);
            return result;
        }

        try (JdbcConnectService.DataSourceScope ignored = jdbcConnectService.switchDataSourceScope(datasetColumns.getDataSource())) {
            DatasetStatisticQueryContext ctx = new DatasetStatisticQueryContext(datasetColumns, datasets, columns, datasetColumns.getBaseFilter());
            Map<String, Object> result = driverStatisticSupportService.summary(jdbcConnectService, req, ctx, aliasMap);
            ColumnAliasMap.blankHiddenColumns(result, hiddenFields);
            return result;
        } finally {
            // 双保险：确保离开本方法时恢复到进入本方法前的数据源
            jdbcConnectService.restoreDataSource(prevDataSource);
        }
    }

    @Override
    public List<StatisticRes> statistic(AdvancedStatisticReq req, String portalName, Long roleId) {
        DatasetColumns datasetColumns = driverStatisticSupportService.getDatasetColumns(portalName);
//        Map<String, String> aliasMap = buildAliasMap(portalName, roleId);

        // 保存当前线程进入本方法前的数据源（可能为空=默认），用于后续精确恢复
        String prevDataSource = jdbcConnectService.getCurrentDataSourceName();
        log.info("DatasetDriver.statistic 切换数据源前，当前数据源：{}", prevDataSource);

        // 1) 先在“进入方法前的数据源”里读取 Dataset 配置表（这些表一定在 ERP/默认库）
        //    避免因为后续切到 Doris 等统计源导致 MyBatis 去 Doris 查询 sys_dataset_* 从而出现 No database selected。
        List<SysDatasetTable> datasets;
        List<SysDatasetColumn> columns;
        if (FuncUtil.isNotEmpty(prevDataSource)) {
            try (JdbcConnectService.DataSourceScope ignored = jdbcConnectService.switchDataSourceScope(prevDataSource)) {
                datasets = sysDatasetTableService.getByDatasetId(datasetColumns.getId());
                columns = sysDatasetColumnService.getByDatasetId(datasetColumns.getId());
            }
        } else {
            datasets = sysDatasetTableService.getByDatasetId(datasetColumns.getId());
            columns = sysDatasetColumnService.getByDatasetId(datasetColumns.getId());
        }

        // 列级授权：无权列不进入内层子查询与上下文，避免被直传真实列名绕过
        columns = retainPermittedDatasetColumns(columns);

        // 为统计查询构建特殊的别名映射，使用Dataset中定义的columnAlias作为键值
        Map<String, String> aliasMap = buildStatisticAliasMap(columns);

        // 2) 隐藏列解析涉及本地 ac_resource_perm 查询，必须在切换数据源之前完成，
        //    否则随统计作用域被路由到 DORIS 等外部源报 No database selected
        Set<String> hiddenFields = resolveHiddenColumnFields(portalName);

        // 3) 在 Dataset 指定的数据源中执行统计 SQL（真正访问业务表/维表的阶段）
        if (FuncUtil.isEmpty(datasetColumns.getDataSource())) {
            DatasetStatisticQueryContext ctx = new DatasetStatisticQueryContext(datasetColumns, datasets, columns, datasetColumns.getBaseFilter());
            List<StatisticRes> result = driverStatisticSupportService.statistic(jdbcConnectService, req, ctx, aliasMap);
            blankHiddenStatistics(result, hiddenFields);
            return result;
        }

        try (JdbcConnectService.DataSourceScope ignored = jdbcConnectService.switchDataSourceScope(datasetColumns.getDataSource())) {
            DatasetStatisticQueryContext ctx = new DatasetStatisticQueryContext(datasetColumns, datasets, columns, datasetColumns.getBaseFilter());
            List<StatisticRes> result = driverStatisticSupportService.statistic(jdbcConnectService, req, ctx, aliasMap);
            blankHiddenStatistics(result, hiddenFields);
            return result;
        } finally {
            // 双保险：确保离开本方法时恢复到进入本方法前的数据源
            jdbcConnectService.restoreDataSource(prevDataSource);
        }
    }

    @Override
    public List<Map<String, Object>> pivot(AdvancedPivotReq req, String portalName, Long roleId) {
        DatasetColumns datasetColumns = driverStatisticSupportService.getDatasetColumns(portalName);

        // 保存当前线程进入本方法前的数据源（可能为空=默认），用于后续精确恢复
        String prevDataSource = jdbcConnectService.getCurrentDataSourceName();

        // 1) 先在“进入方法前的数据源”里读取 Dataset 配置表（这些表一定在 ERP/默认库）
        List<SysDatasetTable> datasets;
        List<SysDatasetColumn> columns;
        if (FuncUtil.isNotEmpty(prevDataSource)) {
            try (JdbcConnectService.DataSourceScope ignored = jdbcConnectService.switchDataSourceScope(prevDataSource)) {
                datasets = sysDatasetTableService.getByDatasetId(datasetColumns.getId());
                columns = sysDatasetColumnService.getByDatasetId(datasetColumns.getId());
            }
        } else {
            datasets = sysDatasetTableService.getByDatasetId(datasetColumns.getId());
            columns = sysDatasetColumnService.getByDatasetId(datasetColumns.getId());
        }

        // 列级授权：无权列不进入内层子查询与上下文，避免被直传真实列名绕过
        columns = retainPermittedDatasetColumns(columns);

        // 为统计查询构建特殊的别名映射，使用Dataset中定义的columnAlias作为键值
        Map<String, String> aliasMap = buildStatisticAliasMap(columns);

        // 2) 在 Dataset 指定的数据源中执行透视聚合 SQL
        Set<String> hiddenFields = resolveHiddenColumnFields(portalName);
        if (FuncUtil.isEmpty(datasetColumns.getDataSource())) {
            DatasetStatisticQueryContext ctx = new DatasetStatisticQueryContext(datasetColumns, datasets, columns, datasetColumns.getBaseFilter());
            List<Map<String, Object>> result = driverStatisticSupportService.pivot(jdbcConnectService, req, ctx, aliasMap);
            ColumnAliasMap.blankHiddenColumns(result, hiddenFields);
            return result;
        }

        try (JdbcConnectService.DataSourceScope ignored = jdbcConnectService.switchDataSourceScope(datasetColumns.getDataSource())) {
            DatasetStatisticQueryContext ctx = new DatasetStatisticQueryContext(datasetColumns, datasets, columns, datasetColumns.getBaseFilter());
            List<Map<String, Object>> result = driverStatisticSupportService.pivot(jdbcConnectService, req, ctx, aliasMap);
            ColumnAliasMap.blankHiddenColumns(result, hiddenFields);
            return result;
        } finally {
            // 双保险：确保离开本方法时恢复到进入本方法前的数据源
            jdbcConnectService.restoreDataSource(prevDataSource);
        }
    }

    @Override
    public PivotSqlParts buildPivotSql(AdvancedPivotReq req, String portalName, Long roleId) {
        DatasetColumns datasetColumns = driverStatisticSupportService.getDatasetColumns(portalName);
        List<SysDatasetTable> datasets = sysDatasetTableService.getByDatasetId(datasetColumns.getId());
        // 列级授权口径与 pivot() 一致：无权列不进入上下文，避免回显 SQL 暴露隐藏列
        List<SysDatasetColumn> columns = retainPermittedDatasetColumns(
                sysDatasetColumnService.getByDatasetId(datasetColumns.getId()));
        Map<String, String> aliasMap = buildStatisticAliasMap(columns);
        DatasetStatisticQueryContext ctx = new DatasetStatisticQueryContext(
                datasetColumns, datasets, columns, datasetColumns.getBaseFilter());
        return driverStatisticSupportService.buildPivotSql(req, ctx, aliasMap);
    }

    @Override
    public SummarySqlParts buildSummarySql(AdvancedSummaryReq req, String portalName, Long roleId) {
        DatasetColumns datasetColumns = driverStatisticSupportService.getDatasetColumns(portalName);
        List<SysDatasetTable> datasets = sysDatasetTableService.getByDatasetId(datasetColumns.getId());
        List<SysDatasetColumn> columns = retainPermittedDatasetColumns(
                sysDatasetColumnService.getByDatasetId(datasetColumns.getId()));
        Map<String, String> aliasMap = buildStatisticAliasMap(columns);
        DatasetStatisticQueryContext ctx = new DatasetStatisticQueryContext(
                datasetColumns, datasets, columns, datasetColumns.getBaseFilter());
        return driverStatisticSupportService.buildSummarySql(req, ctx, aliasMap);
    }

    // ========== 树形结构方法（暂不支持） ==========

    @Override
    public List<TreeDataResVO> getTreeData(String portalName, Long roleId) {
        throw new UnsupportedOperationException("Dataset不支持树形结构");
    }

    @Override
    public List<TreeDataResVO> getAdvancedTreeData(AdvancedQueryReq req, String portalName, Long roleId) {
        return Collections.emptyList();
    }

    @Override
    public TreeDataItemVO getParent(IdReqVO req, String portalName, Long roleId) {
        return null;
    }

    @Override
    public List<TreeDataItemVO> getChildren(IdReqVO req, String portalName, Long roleId) {
        return Collections.emptyList();
    }

    @Override
    public List<TreeDataItemVO> getBrothers(IdReqVO req, String portalName, Long roleId) {
        return Collections.emptyList();
    }

    @Override
    public void updatePid(IdPidReqVO req, String portalName, Long roleId) {

    }
}
