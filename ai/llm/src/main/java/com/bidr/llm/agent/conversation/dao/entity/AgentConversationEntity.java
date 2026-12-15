package com.bidr.llm.agent.conversation.dao.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 对话历史表实体（sys_agent_conversation）——MySQL 持久化正源。
 *
 * <p>messages 列存 JSON 数组；删除走软删（status=deleted），到期对话保留在库、
 * 查询按 update_at（最后修改时间）做保留期筛选。</p>
 */
@Data
@TableName("sys_agent_conversation")
public class AgentConversationEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("conversation_id")
    private String conversationId;

    @TableField("agent_code")
    private String agentCode;

    @TableField("operator")
    private String operator;

    @TableField("title")
    private String title;

    @TableField("status")
    private String status;

    @TableField("pinned")
    private String pinned;

    @TableField("folder_id")
    private String folderId;

    @TableField("messages")
    private String messages;

    @TableField("message_count")
    private Integer messageCount;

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
