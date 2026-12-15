package com.bidr.llm.agent.conversation.dao.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 对话项目/文件夹表实体（sys_agent_conversation_folder）——MySQL 持久化正源。
 */
@Data
@TableName("sys_agent_conversation_folder")
public class AgentConversationFolderEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("folder_id")
    private String folderId;

    @TableField("operator")
    private String operator;

    @TableField("name")
    private String name;

    @TableField("status")
    private String status;

    @TableField(value = "create_by", fill = FieldFill.INSERT)
    private String createBy;

    @TableField(value = "create_at", fill = FieldFill.INSERT)
    private Date createAt;

    @TableField(value = "update_by", fill = FieldFill.INSERT_UPDATE)
    private String updateBy;

    @TableField(value = "update_at", fill = FieldFill.INSERT_UPDATE)
    private Date updateAt;

    @TableField("`valid`")
    private String valid;
}
