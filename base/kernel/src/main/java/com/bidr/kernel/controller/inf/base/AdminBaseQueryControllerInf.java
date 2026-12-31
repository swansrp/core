package com.bidr.kernel.controller.inf.base;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.bidr.kernel.mybatis.bo.DynamicColumn;
import com.bidr.kernel.mybatis.repository.inf.PortalSelectRepo;
import com.bidr.kernel.utils.DbUtil;
import com.bidr.kernel.utils.FuncUtil;
import com.bidr.kernel.utils.ReflectionUtil;
import com.bidr.kernel.vo.portal.AdvancedQueryReq;
import com.bidr.kernel.vo.portal.PortalQuerySqlRes;
import com.bidr.kernel.vo.portal.Query;
import com.bidr.kernel.vo.portal.QueryConditionReq;
import com.bidr.kernel.vo.query.QueryReqVO;
import com.github.yulichang.wrapper.MPJLambdaWrapper;
import com.github.yulichang.wrapper.segments.SelectString;

import java.util.*;

import static com.bidr.kernel.utils.DbUtil.extractSelectAliases;

/**
 * Title: AdminBaseQueryControllerInf
 * Description: Copyright: Copyright (c) 2025 Company: Bidr Ltd.
 *
 * @author Sharp
 * @since 2025/4/28 14:55
 */

public interface AdminBaseQueryControllerInf<ENTITY, VO> extends AdminBaseInf<ENTITY, VO>, PortalSelectRepo<ENTITY> {
    default Page<VO> queryByGeneralReq(QueryConditionReq req) {
        if (!isAdmin()) {
            beforeQuery(req);
        }
        return query(new Query(req), req);
    }

    /**
     * 查询前操作
     *
     * @param req 查询条件
     */
    default void beforeQuery(QueryConditionReq req) {
        if (FuncUtil.isNotEmpty(getPortalService())) {
            getPortalService().beforeQuery(req);
        }
    }

    default Page<VO> query(Query query, QueryReqVO page) {
        defaultQuery(query);
        QueryWrappers<ENTITY> built = buildQueryWrappers(query);
        return getRepo().select(query, page.getCurrentPage(), page.getPageSize(),
                built.aliasMap, built.havingFields, built.wrapper, getVoClass());
    }

    /**
     * 构建本次查询的 wrapper 及别名/HAVING 口径（运行态查询与 SQL 回显共用，保证同源）
     */
    default QueryWrappers<ENTITY> buildQueryWrappers(Query query) {
        Map<String, String> aliasMap = null;
        Set<String> havingFields = null;
        Map<String, List<DynamicColumn>> selectApplyMap = null;
        MPJLambdaWrapper<ENTITY> wrapper = new MPJLambdaWrapper<>(getEntityClass());
        if (FuncUtil.isNotEmpty(getPortalService())) {
            aliasMap = getPortalService().getAliasMap();
            wrapper = getPortalService().getJoinWrapper();
            wrapper = getPortalService().getDynamicJoinWrapper(wrapper, query.getSelectColumnCondition());
            havingFields = getPortalService().getHavingFields();
            selectApplyMap = getPortalService().getSelectApplyMap();
        }
        Map<String, String> selectAliasMap = parseSelectApply(query.getSelectColumnCondition(), aliasMap, selectApplyMap, wrapper);
        addDynamicGroupBy(wrapper, selectAliasMap);
        filterSelectColumn(query.getSelectColumnList(), query.getDistinct(), wrapper);
        if (FuncUtil.isNotEmpty(query.getSelectColumnList()) && FuncUtil.isNotEmpty(havingFields)) {
            havingFields = new HashSet<>(havingFields);
            havingFields.retainAll(query.getSelectColumnList());
        }
        boolean defaultHaveHavingFields = hasHavingFields(query.getDefaultQuery(), havingFields);
        boolean conditionHaveHavingFields = hasHavingFields(query.getCondition(), havingFields);
        if (defaultHaveHavingFields || conditionHaveHavingFields) {
            Map<String, String> newAliasMap = new LinkedHashMap<>();
            wrapper = buildSubWrapperWithoutHavingField(query, havingFields, selectAliasMap, defaultHaveHavingFields, conditionHaveHavingFields, newAliasMap);
            return new QueryWrappers<>(wrapper, newAliasMap, null);
        }
        return new QueryWrappers<>(wrapper, selectAliasMap, havingFields);
    }

    /**
     * 拼装实体模式查询 SQL（不执行）：复用 {@link #query(Query, QueryReqVO)} 的同一套 wrapper 构建与条件解析
     */
    default PortalQuerySqlRes buildQuerySql(Query query, QueryReqVO page) {
        defaultQuery(query);
        QueryWrappers<ENTITY> built = buildQueryWrappers(query);
        getRepo().parseQuery(query, built.aliasMap, built.havingFields, built.wrapper);
        Class<?> mapperClass = ReflectionUtil.getSuperClassGenericType(getRepo().getClass(), 0);
        String baseSelectSql = DbUtil.getRealSql(mapperClass, "selectJoinPage", built.wrapper);
        getRepo().parseSort(query.getSortList(), built.aliasMap, built.wrapper);
        String selectSql = DbUtil.getRealSql(mapperClass, "selectJoinPage", built.wrapper);
        Long currentPage = page == null ? null : page.getCurrentPage();
        Long pageSize = page == null ? null : page.getPageSize();
        if (FuncUtil.isNotEmpty(currentPage) && FuncUtil.isNotEmpty(pageSize)) {
            long offset = (currentPage - 1) * pageSize;
            selectSql = selectSql + " LIMIT " + offset + ", " + pageSize;
        }
        PortalQuerySqlRes res = new PortalQuerySqlRes();
        res.setDataMode("ENTITY");
        res.setSql(selectSql);
        res.setCountSql("SELECT COUNT(*) FROM (" + baseSelectSql + ") AS count_table");
        res.setParameters(new LinkedHashMap<>());
        return res;
    }

    default PortalQuerySqlRes buildGeneralQuerySql(QueryConditionReq req) {
        if (!isAdmin()) {
            beforeQuery(req);
        }
        return buildQuerySql(new Query(req), req);
    }

    default PortalQuerySqlRes buildAdvancedQuerySql(AdvancedQueryReq req) {
        if (!isAdmin()) {
            beforeQuery(req);
        }
        return buildQuerySql(new Query(req), req);
    }

    /**
     * 查询 wrapper 构建产物：wrapper 与参与条件解析/排序的别名、HAVING 字段口径
     */
    class QueryWrappers<EN> {
        final MPJLambdaWrapper<EN> wrapper;
        final Map<String, String> aliasMap;
        final Set<String> havingFields;

        QueryWrappers(MPJLambdaWrapper<EN> wrapper, Map<String, String> aliasMap, Set<String> havingFields) {
            this.wrapper = wrapper;
            this.aliasMap = aliasMap;
            this.havingFields = havingFields;
        }
    }

    default MPJLambdaWrapper<ENTITY> buildSubWrapperWithoutHavingField(Query query, Set<String> havingFields, Map<String, String> selectAliasMap,
                                                                       boolean defaultHaveHavingFields, boolean conditionHaveHavingFields,
                                                                       Map<String, String> newAliasMap) {
        MPJLambdaWrapper<ENTITY> wrapper = new MPJLambdaWrapper<>(getEntityClass());
        buildSubWrapperWithoutHavingField(wrapper, query, havingFields, selectAliasMap, defaultHaveHavingFields, conditionHaveHavingFields, newAliasMap);
        return wrapper;
    }

    default void buildSubWrapperWithoutHavingField(MPJLambdaWrapper<ENTITY> wrapper, Query query, Set<String> havingFields,
                                                   Map<String, String> selectAliasMap, boolean defaultHaveHavingFields, boolean conditionHaveHavingFields,
                                                   Map<String, String> newAliasMap) {
        Query newQuery = new Query();
        newQuery.setConditionList(query.getConditionList());
        newQuery.setDefaultQuery(defaultHaveHavingFields ? null : query.getDefaultQuery());
        newQuery.setCondition(conditionHaveHavingFields ? null : query.getCondition());
        wrapper.from(from -> {
            if (FuncUtil.isNotEmpty(getPortalService())) {
                getPortalService().getJoinWrapper(from);
                from = getPortalService().getDynamicJoinWrapper(from, query.getSelectColumnCondition());
            }
            for (String value : extractSelectAliases(from).values()) {
                newAliasMap.put(value, value);
                wrapper.getSelectColum().add(new SelectString(value, wrapper.getAlias()));
            }
            getRepo().buildPortalWrapper(newQuery, selectAliasMap, havingFields, from);
            return from;
        });
    }

    /**
     * 基础查询条件
     *
     * @param req 查询条件
     */
    default void defaultQuery(Query req) {
        if (FuncUtil.isNotEmpty(getPortalService())) {
            getPortalService().defaultQuery(req);
        }
    }

    /**
     * 获取查询sql语句
     *
     * @return sql语句
     */
    default String getSql() {
        Query query = new Query();
        defaultQuery(query);
        Map<String, String> aliasMap;
        Set<String> havingFields;
        Map<String, List<DynamicColumn>> selectApplyMap;
        MPJLambdaWrapper<ENTITY> wrapper = new MPJLambdaWrapper<>(getEntityClass());
        if (FuncUtil.isNotEmpty(getPortalService())) {
            aliasMap = getPortalService().getAliasMap();
            wrapper = getPortalService().getJoinWrapper();
            wrapper = getPortalService().getDynamicJoinWrapper(wrapper, query.getSelectColumnCondition());
            havingFields = getPortalService().getHavingFields();
            selectApplyMap = getPortalService().getSelectApplyMap();
        } else {
            selectApplyMap = null;
            havingFields = null;
            aliasMap = null;
        }
        MPJLambdaWrapper<ENTITY> wr;
        Map<String, String> selectAliasMap = parseSelectApply(query.getSelectColumnCondition(), aliasMap, selectApplyMap, wrapper);
        addDynamicGroupBy(wrapper, selectAliasMap);
        boolean defaultHaveHavingFields = hasHavingFields(query.getDefaultQuery(), havingFields);
        boolean conditionHaveHavingFields = hasHavingFields(query.getDefaultQuery(), havingFields);
        if (hasHavingFields(query.getDefaultQuery(), havingFields)) {
            Map<String, String> newAliasMap = new LinkedHashMap<>();
            wrapper = buildSubWrapperWithoutHavingField(query, havingFields, selectAliasMap, defaultHaveHavingFields, conditionHaveHavingFields, newAliasMap);
            wr = getRepo().buildPortalWrapper(query, newAliasMap, null, wrapper);
        } else {
            wr = getRepo().buildPortalWrapper(query, selectAliasMap, havingFields, wrapper);
        }
        Class<?> mapperClass = ReflectionUtil.getSuperClassGenericType(getRepo().getClass(), 0);
        return DbUtil.getRealSql(mapperClass, "selectJoinPage", wr);
    }

    default Page<VO> queryByAdvancedReq(AdvancedQueryReq req) {
        if (!isAdmin()) {
            beforeQuery(req);
        }
        return query(new Query(req), req);
    }

    /**
     * 高级查询前操作
     *
     * @param req 高级查询
     */
    default void beforeQuery(AdvancedQueryReq req) {
        if (FuncUtil.isNotEmpty(getPortalService())) {
            getPortalService().beforeQuery(req);
        }
    }

    default List<VO> selectByGeneralReq(QueryConditionReq req) {
        if (!isAdmin()) {
            beforeQuery(req);
        }
        return select(new Query(req));
    }

    default List<VO> select(Query query) {
        defaultQuery(query);
        Map<String, String> aliasMap = null;
        Set<String> havingFields;
        Map<String, List<DynamicColumn>> selectApplyMap;
        MPJLambdaWrapper<ENTITY> wrapper = new MPJLambdaWrapper<>(getEntityClass());
        if (FuncUtil.isNotEmpty(getPortalService())) {
            aliasMap = getPortalService().getAliasMap();
            wrapper = getPortalService().getJoinWrapper();
            wrapper = getPortalService().getDynamicJoinWrapper(wrapper, query.getSelectColumnCondition());
            havingFields = getPortalService().getHavingFields();
            selectApplyMap = getPortalService().getSelectApplyMap();
        } else {
            selectApplyMap = null;
            havingFields = null;
        }
        Map<String, String> selectAliasMap = parseSelectApply(query.getSelectColumnCondition(), aliasMap, selectApplyMap, wrapper);
        addDynamicGroupBy(wrapper, selectAliasMap);
        filterSelectColumn(query.getSelectColumnList(), query.getDistinct(), wrapper);
        if (FuncUtil.isNotEmpty(query.getSelectColumnList()) && FuncUtil.isNotEmpty(havingFields)) {
            havingFields = new HashSet<>(havingFields);
            havingFields.retainAll(query.getSelectColumnList());
        }
        boolean defaultHaveHavingFields = hasHavingFields(query.getDefaultQuery(), havingFields);
        boolean conditionHaveHavingFields = hasHavingFields(query.getDefaultQuery(), havingFields);
        if (defaultHaveHavingFields || conditionHaveHavingFields) {
            Map<String, String> newAliasMap = new LinkedHashMap<>();
            wrapper = buildSubWrapperWithoutHavingField(query, havingFields, selectAliasMap, defaultHaveHavingFields, conditionHaveHavingFields, newAliasMap);
            return getRepo().select(query, newAliasMap, null, wrapper, getVoClass());
        } else {
            return getRepo().select(query, selectAliasMap, havingFields, wrapper, getVoClass());
        }
    }

    default List<VO> selectByAdvancedReq(AdvancedQueryReq req) {
        if (!isAdmin()) {
            beforeQuery(req);
        }
        return select(new Query(req));
    }

    /**
     * 动态列解析后，为 @PortalSelect(group = true) 的动态字段补充 GROUP BY
     */
    default void addDynamicGroupBy(MPJLambdaWrapper<ENTITY> wrapper, Map<String, String> selectAliasMap) {
        if (FuncUtil.isEmpty(getPortalService()) || FuncUtil.isEmpty(selectAliasMap)) {
            return;
        }
        Set<String> groupByFields = getPortalService().getDynamicGroupByFields();
        if (FuncUtil.isEmpty(groupByFields)) {
            return;
        }
        for (String fieldName : groupByFields) {
            String alias = selectAliasMap.get(fieldName);
            if (FuncUtil.isNotEmpty(alias) && alias.length() > 2) {
                // alias 格式为 (retention_sub.retention) 或 ( null )，去掉外层括号并判断是否为 null
                String expr = alias.substring(1, alias.length() - 1).trim();
                if (!"null".equals(expr)) {
                    wrapper.groupBy(expr);
                }
            }
        }
    }
}
