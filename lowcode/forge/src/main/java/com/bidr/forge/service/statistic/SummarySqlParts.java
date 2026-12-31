package com.bidr.forge.service.statistic;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.Map;

/**
 * 汇总查询 SQL 拼装结果（不执行）：运行态 summary 与回显共用
 */
@Data
@AllArgsConstructor
public class SummarySqlParts {
    private String sql;
    private Map<String, Object> parameters;
}
