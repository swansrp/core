package com.bidr.forge.vo.dataset;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

/**
 * Portal 列中文名回写结果
 */
@Data
@ApiModel(description = "Portal列中文名回写结果")
public class DatasetPortalWritebackRes {

    @ApiModelProperty("datasetId")
    private Long datasetId;

    @ApiModelProperty("Portal名称")
    private String portalName;

    @ApiModelProperty("Portal显示名称")
    private String portalDisplayName;

    @ApiModelProperty("已回写（备注发生变化）的列数")
    private Integer updatedCount;

    @ApiModelProperty("Portal与Dataset一致、无需更新的列数")
    private Integer unchangedCount;

    @ApiModelProperty("匹配到但未回写的列数（名称为空或英文名会让位给已有中文备注）")
    private Integer skippedCount;

    @ApiModelProperty("Portal中存在但Dataset找不到对应列的列数")
    private Integer unmatchedCount;

    @ApiModelProperty("回写后重建的SQL（含列备注注释）")
    private String sql;

    @ApiModelProperty("常驻过滤谓词（外层 WHERE 片段），前端拼回编辑器末尾")
    private String baseFilter;
}