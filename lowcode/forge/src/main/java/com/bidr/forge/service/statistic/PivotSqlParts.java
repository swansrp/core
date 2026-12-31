package com.bidr.forge.service.statistic;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.Map;

/**
 * 透视聚合 SQL 片段：与执行参数一同返回，供运行态查询与 SQL 回显复用
 *
 * @author Sharp
 * @since 2025-12-31
 */
@Data
@AllArgsConstructor
public class PivotSqlParts {

    /**
     * 拼装后的 SQL（命名参数占位符 :param_N）
     */
    private String sql;

    /**
     * SQL 命名参数
     */
    private Map<String, Object> parameters;
}
