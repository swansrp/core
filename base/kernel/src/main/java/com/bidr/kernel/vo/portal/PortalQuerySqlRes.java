package com.bidr.kernel.vo.portal;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

import java.util.Map;

/**
 * Title: PortalQuerySqlRes
 * Description: 实体模式 Portal 查询 SQL 回显结果（参数已内联，前端直接展示/复制）
 *
 * @author Sharp
 * @since 2026-12-31
 */
@Data
@ApiModel("Portal查询SQL回显")
public class PortalQuerySqlRes {

    @ApiModelProperty("数据模式：ENTITY")
    private String dataMode;

    @ApiModelProperty("本次查询 SQL（参数已内联）")
    private String sql;

    @ApiModelProperty("COUNT SQL（参数已内联，透视可为空）")
    private String countSql;

    @ApiModelProperty("原始参数（实体模式已内联，保留空表以统一前端契约）")
    private Map<String, Object> parameters;
}
