package com.bidr.llm.agent.conversation.dao.schema;

import com.bidr.kernel.mybatis.repository.BaseMybatisSchema;
import com.bidr.llm.agent.conversation.dao.entity.AgentConversationFolderEntity;
import org.springframework.stereotype.Service;

/**
 * 对话项目/文件夹表结构（DDL 正源，建表即冻结）。
 * 审计列遵循 BasePO 命名以启用框架自动填充。
 */
@Service
public class AgentConversationFolderSchema extends BaseMybatisSchema<AgentConversationFolderEntity> {

    static {
        setCreateDDL("CREATE TABLE IF NOT EXISTS `sys_agent_conversation_folder`\n" +
                "(\n" +
                "    `id`          bigint(20)   NOT NULL AUTO_INCREMENT COMMENT 'id',\n" +
                "    `folder_id`   varchar(64)  NOT NULL COMMENT '项目/文件夹标识（UUID）',\n" +
                "    `operator`    varchar(64)  NOT NULL COMMENT '访问人（按人隔离）',\n" +
                "    `name`        varchar(128) NOT NULL COMMENT '项目名称',\n" +
                "    `status`      varchar(16)  NOT NULL DEFAULT 'active' COMMENT '状态：active=正常 / deleted=已删除（软删保留数据）',\n" +
                "    `create_by`   varchar(50)  DEFAULT NULL COMMENT '创建者',\n" +
                "    `create_at`   datetime(3)  DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',\n" +
                "    `update_by`   varchar(50)  DEFAULT NULL COMMENT '更新者',\n" +
                "    `update_at`   datetime(3)  DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',\n" +
                "    `valid`       char(1)      DEFAULT '1' COMMENT '有效性：1=有效 0=无效（软删同步置 0）',\n" +
                "    PRIMARY KEY (`id`),\n" +
                "    UNIQUE KEY `uk_sys_agent_conversation_folder_id` (`folder_id`),\n" +
                "    KEY `idx_sys_agent_conversation_folder_operator` (`operator`, `status`, `create_at`)\n" +
                ") COMMENT='agent 对话项目/文件夹（MySQL 持久化；删除为软删保留数据）'");
    }
}
