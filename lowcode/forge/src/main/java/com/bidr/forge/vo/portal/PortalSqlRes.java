package com.bidr.forge.vo.portal;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

import java.util.Map;

/**
 * 运行态查询 SQL 回显：按当前页面实际下发的查询条件重新拼装，不执行
 *
 * @author Sharp
 * @since 2025-12-31
 */
@Data
@ApiModel(description = "运行态查询 SQL 回显")
public class PortalSqlRes {

    @ApiModelProperty("数据模式: DATASET/MATRIX")
    private String dataMode;

    @ApiModelProperty("查询 SQL（参数值已内联，可直接复制执行）")
    private String sql;

    @ApiModelProperty("计数 SQL（分页查询才有）")
    private String countSql;

    @ApiModelProperty("SQL 命名参数原始值")
    private Map<String, Object> parameters;
}
