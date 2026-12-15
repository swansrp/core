package com.bidr.llm.agent.conversation;

import lombok.Data;

/**
 * Title: AgentConversationFolder
 * Description: 对话项目/文件夹（按访问人隔离，MySQL 持久保存；删除为软删保留数据）。
 * 一条对话通过 {@link AgentConversation#getFolderId()} 归属某个项目；前端按项目内
 * 对话最近活跃时间排序项目。
 *
 * @author Sharp
 */
@Data
public class AgentConversationFolder {

    /** 状态：正常 */
    public static final String STATUS_ACTIVE = "active";

    /** 状态：已删除（软删保留数据） */
    public static final String STATUS_DELETED = "deleted";

    /** 项目标识（UUID） */
    private String folderId;

    /** 项目名称 */
    private String name;

    /** 项目状态：active=正常 / deleted=已删除（软删保留数据） */
    private String status;

    /** 创建时间（毫秒时间戳；项目为空时作为活跃时间兜底） */
    private Long createTime;
}
