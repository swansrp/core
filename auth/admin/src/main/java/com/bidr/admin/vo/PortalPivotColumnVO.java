package com.bidr.admin.vo;

import com.bidr.kernel.config.anno.portal.PortalIdField;
import com.bidr.kernel.config.anno.portal.PortalNameField;
import com.bidr.kernel.config.anno.portal.PortalOrderField;
import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 透视报表父表头列配置 VO - 前端交互
 *
 * @author Sharp
 */
@ApiModel(description = "透视报表父表头列配置")
@Data
@EqualsAndHashCode(callSuper = true)
public class PortalPivotColumnVO extends BaseVO {
    /**
     * 主键 ID
     */
    @PortalIdField
    @ApiModelProperty(value = "主键 ID")
    private Long id;

    /**
     * table_id
     */
    @ApiModelProperty(value = "table_id")
    private Long tableId;

    /**
     * 列标识
     */
    @PortalNameField
    @ApiModelProperty(value = "列标识")
    private String itemValue;

    /**
     * 表头名称
     */
    @PortalNameField
    @ApiModelProperty(value = "表头名称")
    private String itemName;

    /**
     * 列条件json
     */
    @ApiModelProperty(value = "列条件json")
    private String condition;

    /**
     * 显示顺序
     */
    @PortalOrderField
    @ApiModelProperty(value = "显示顺序")
    private Integer displayOrder;

    /**
     * 状态
     */
    @ApiModelProperty(value = "状态")
    private String status;

    /**
     * 父链路径JSON(叶子列的多层父表头 label 链, 自外向内; 仅 row 树形表头使用)
     */
    @ApiModelProperty(value = "父链路径JSON")
    private String groupPath;

    /**
     * 列级钻取目标表格编码(空=跟随整表 sys_portal_table.drill_table_code)
     */
    @ApiModelProperty(value = "列级钻取目标表格编码")
    private String drillTableCode;
}
