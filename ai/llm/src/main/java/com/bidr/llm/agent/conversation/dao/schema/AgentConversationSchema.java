package com.bidr.llm.agent.conversation.dao.schema;

import com.bidr.kernel.mybatis.repository.BaseMybatisSchema;
import com.bidr.llm.agent.conversation.dao.entity.AgentConversationEntity;
import org.springframework.stereotype.Service;

/**
 * 对话历史表结构（DDL 正源，建表即冻结）。
 * 审计列遵循 BasePO 命名（create_by/create_at/update_by/update_at/valid）以启用框架自动填充。
 */
@Service
public class AgentConversationSchema extends BaseMybatisSchema<AgentConversationEntity> {

    static {
        setCreateDDL("CREATE TABLE IF NOT EXISTS `sys_agent_conversation`\n" +
                "(\n" +
                "    `id`              bigint(20)   NOT NULL AUTO_INCREMENT COMMENT 'id',\n" +
                "    `conversation_id` varchar(64)  NOT NULL COMMENT '对话标识（UUID）',\n" +
                "    `agent_code`      varchar(128) DEFAULT NULL COMMENT '归属 agent（统一注册中心 agentCode）',\n" +
                "    `operator`        varchar(64)  NOT NULL COMMENT '访问人（对话按人隔离；免登回落 anonymous）',\n" +
                "    `title`           varchar(255) DEFAULT NULL COMMENT '对话标题（首问摘要，可重命名）',\n" +
                "    `status`          varchar(16)  NOT NULL DEFAULT 'active' COMMENT '对话状态：active=正常 / deleted=用户已删除（软删保留数据供回归分析）',\n" +
                "    `pinned`          char(1)      NOT NULL DEFAULT '0' COMMENT '是否置顶：1=置顶（不参与保留期时间筛选）/ 0=否',\n" +
                "    `folder_id`       varchar(64)  DEFAULT NULL COMMENT '所属对话项目/文件夹标识（NULL=未分组）',\n" +
                "    `messages`        longtext     COMMENT '消息明细 JSON 数组（role/content/status/time/messageId/rating/ext）',\n" +
                "    `message_count`   int(11)      NOT NULL DEFAULT 0 COMMENT '消息条数（列表展示用）',\n" +
                "    `create_by`       varchar(50)  DEFAULT NULL COMMENT '创建者',\n" +
                "    `create_at`       datetime(3)  DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',\n" +
                "    `update_by`       varchar(50)  DEFAULT NULL COMMENT '更新者',\n" +
                "    `update_at`       datetime(3)  DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '最后修改时间（保留期筛选与列表倒序按此列）',\n" +
                "    `valid`           char(1)      DEFAULT '1' COMMENT '有效性：1=有效 0=无效（软删同步置 0）',\n" +
                "    PRIMARY KEY (`id`),\n" +
                "    UNIQUE KEY `uk_sys_agent_conversation_id` (`conversation_id`),\n" +
                "    KEY `idx_sys_agent_conversation_operator_update` (`operator`, `status`, `update_at`),\n" +
                "    KEY `idx_sys_agent_conversation_agent_update` (`agent_code`, `status`, `update_at`)\n" +
                ") COMMENT='agent 通用历史对话（MySQL 持久化；按 update_at 做保留期筛选，删除为软删 status=deleted 保留数据）'");
    }
}
