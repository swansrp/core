package com.bidr.forge.vo.dataset;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;

/**
 * Portal 列中文名回写请求
 */
@Data
@ApiModel(description = "Portal列中文名回写请求")
public class DatasetPortalWritebackReq {

    @NotNull(message = "datasetId不能为空")
    @ApiModelProperty(value = "数据集ID", required = true)
    private Long datasetId;

    @NotBlank(message = "portalName不能为空")
    @ApiModelProperty(value = "Portal名称（默认配置角色下）", required = true)
    private String portalName;
}