package com.bidr.llm.agent.conversation;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * Title: AgentConversation
 * Description: agent 通用历史对话（自 ChatBiConversation 上提，业务零绑定）——
 * MySQL 按访问人隔离存储，保留天数经 {@link AgentConversationRetentionProvider} SPI 注入（缺省 30 天），
 * 列表按最后修改时间 updateTime 做保留期筛选（到期行仍留在库里供分析）。
 * 对话归属统一注册中心的 agentCode（flow:{flowKey} / 自主 agentKey / {namespace}:{code}），
 * 历史列表可跨 agent 聚合展示、按 agentCode 过滤。列表视图不带 messages（前端按需走详情）。
 *
 * @author Sharp
 * @since 2026/8/22
 */
@Data
public class AgentConversation {

    /** 状态：正常（可见、参与保留期时间筛选） */
    public static final String STATUS_ACTIVE = "active";

    /** 状态：已删除（软删保留数据供回归分析，不再出现在列表/详情） */
    public static final String STATUS_DELETED = "deleted";

    /** 对话标识（UUID，首问时后端创建） */
    private String conversationId;

    /** 归属 agent（统一注册中心 agentCode，历史/评价按它归组） */
    private String agentCode;

    /** 访问人（对话按人隔离；免登回落 anonymous） */
    private String operator;

    /** 对话标题（首问摘要，截断 50 字；可被用户重命名） */
    private String title;

    /** 对话状态：active=正常 / deleted=用户删除（软删保留数据供回归分析） */
    private String status;

    /** 是否置顶（用户个人历史列表展示态；缺省 null 视同未置顶；置顶对话不参与保留期时间筛选） */
    private Boolean pinned;

    /** 所属对话项目/文件夹标识（null＝未分组，展示在「最近」） */
    private String folderId;

    /** 创建时间（毫秒时间戳） */
    private Long createTime;

    /** 最近活跃时间（毫秒时间戳，列表按它倒序/做保留期筛选） */
    private Long updateTime;

    /** 消息条数（列表视图展示用） */
    private Integer messageCount;

    /** 消息明细（列表视图不带，详情才有） */
    private List<AgentConversationMessage> messages = new ArrayList<>();
}
