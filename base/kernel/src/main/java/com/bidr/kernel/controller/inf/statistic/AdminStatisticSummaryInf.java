package com.bidr.kernel.controller.inf.statistic;

import com.bidr.kernel.utils.DbUtil;
import com.bidr.kernel.utils.FuncUtil;
import com.bidr.kernel.utils.ReflectionUtil;
import com.bidr.kernel.vo.portal.PortalQuerySqlRes;
import com.bidr.kernel.vo.portal.Query;
import com.bidr.kernel.vo.portal.statistic.AdvancedSummaryReq;
import com.bidr.kernel.vo.portal.statistic.GeneralSummaryReq;
import com.github.yulichang.wrapper.MPJLambdaWrapper;
import com.github.yulichang.wrapper.segments.SelectString;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Title: AdminStatisticCountInf
 * Description: Copyright: Copyright (c) 2025 Company: Bidr Ltd.
 *
 * @author Sharp
 * @since 2025/4/29 8:43
 */

public interface AdminStatisticSummaryInf<ENTITY, VO> extends AdminStatisticBaseInf<ENTITY, VO> {
    /**
     * 汇总
     *
     * @param req 查询条件
     * @return 汇总数据
     */
    default Map<String, Object> summaryByGeneralReq(GeneralSummaryReq req) {
        Query query = new Query(req);
        defaultQuery(query);
        if (!isAdmin()) {
            beforeQuery(req);
        }
        return summary(query, req.getColumns());
    }

    /**
     * 汇总
     *
     * @param req 高级查询条件
     * @return 汇总数据
     */
    default Map<String, Object> summaryByAdvancedReq(AdvancedSummaryReq req) {
        Query query = new Query(req);
        defaultQuery(query);
        if (!isAdmin()) {
            beforeQuery(req);
        }
        return summary(query, req.getColumns());
    }

    default Map<String, Object> summary(Query query, List<String> summaryColumns) {
        MPJLambdaWrapper<ENTITY> wrapper = buildSummaryWrapper(query, summaryColumns);
        if (wrapper == null) {
            return new HashMap<>(0);
        }
        return getRepo().selectJoinMap(wrapper);
    }

    default MPJLambdaWrapper<ENTITY> buildSummaryWrapper(Query query, List<String> summaryColumns) {
        if (FuncUtil.isEmpty(summaryColumns)) {
            return null;
        }
        MPJLambdaWrapper<ENTITY> wrapper = new MPJLambdaWrapper<>(getEntityClass());
        Set<String> havingFields = FuncUtil.isNotEmpty(getPortalService()) ? getPortalService().getHavingFields() : null;
        boolean defaultHaveHavingFields = hasHavingFields(query.getDefaultQuery(), havingFields);
        boolean conditionHaveHavingFields = hasHavingFields(query.getCondition(), havingFields);
        if (defaultHaveHavingFields || conditionHaveHavingFields) {
            for (String column : summaryColumns) {
                wrapper.getSelectColum().add(new SelectString(String.format("sum(%s) as '%s'", column, column), wrapper.getAlias()));
            }
        } else {
            for (String column : summaryColumns) {
                DbUtil.addSumSelect(wrapper, column, column);
            }
        }
        wrapper.from(from -> buildSubFromWrapper(query, from));
        return wrapper;
    }

    /**
     * 拼装实体模式汇总 SQL（不执行）：复用 {@link #buildSummaryWrapper} 与运行态 summary 同源
     */
    default PortalQuerySqlRes buildSummarySql(Query query, List<String> summaryColumns) {
        PortalQuerySqlRes res = new PortalQuerySqlRes();
        res.setDataMode("ENTITY");
        res.setParameters(new LinkedHashMap<>());
        MPJLambdaWrapper<ENTITY> wrapper = buildSummaryWrapper(query, summaryColumns);
        if (wrapper == null) {
            return res;
        }
        Class<?> mapperClass = ReflectionUtil.getSuperClassGenericType(getRepo().getClass(), 0);
        res.setSql(DbUtil.getRealSql(mapperClass, "selectJoinOne", wrapper));
        return res;
    }

    default PortalQuerySqlRes buildGeneralSummarySql(GeneralSummaryReq req) {
        Query query = new Query(req);
        defaultQuery(query);
        if (!isAdmin()) {
            beforeQuery(req);
        }
        return buildSummarySql(query, req.getColumns());
    }

    default PortalQuerySqlRes buildAdvancedSummarySql(AdvancedSummaryReq req) {
        Query query = new Query(req);
        defaultQuery(query);
        if (!isAdmin()) {
            beforeQuery(req);
        }
        return buildSummarySql(query, req.getColumns());
    }
}
