package com.bidr.llm.skill.dao.schema;

import com.bidr.kernel.mybatis.repository.BaseMybatisSchema;
import com.bidr.llm.skill.dao.entity.SkillRatingEntity;
import org.springframework.stereotype.Service;

/**
 * 回答评价快照表结构（DDL 正源，建表即冻结）。
 * 审计列遵循 BasePO 命名以启用框架自动填充。
 */
@Service
public class SkillRatingSchema extends BaseMybatisSchema<SkillRatingEntity> {

    static {
        setCreateDDL("CREATE TABLE IF NOT EXISTS `sys_skill_rating`\n" +
                "(\n" +
                "    `id`              bigint(20)   NOT NULL AUTO_INCREMENT COMMENT 'id',\n" +
                "    `rating_id`       varchar(128) NOT NULL COMMENT '评价标识（ratingId＝sessionId / conversationId:messageId）',\n" +
                "    `skill_code`      varchar(128) NOT NULL COMMENT '归属 skillCode / agentCode（运营统计分组键）',\n" +
                "    `conversation_id` varchar(128) DEFAULT NULL COMMENT '关联对话标识（可空）',\n" +
                "    `message_id`      varchar(128) DEFAULT NULL COMMENT '关联消息标识 / 会话轮次标识（可空）',\n" +
                "    `operator`        varchar(64)  DEFAULT NULL COMMENT '评价人（业务归属字段）',\n" +
                "    `question`        varchar(512) DEFAULT NULL COMMENT '提问摘要（截断 200 字）',\n" +
                "    `answer`          varchar(512) DEFAULT NULL COMMENT '回答摘要（截断 200 字）',\n" +
                "    `rating`          varchar(16)  NOT NULL COMMENT '评价：like-点赞 / dislike-点踩',\n" +
                "    `status`          varchar(16)  NOT NULL DEFAULT 'active' COMMENT '状态：active=生效 / deleted=已取消（软删保留数据）',\n" +
                "    `message_time`    bigint(20)   DEFAULT NULL COMMENT '回答时间（毫秒时间戳）',\n" +
                "    `rating_time`     bigint(20)   NOT NULL COMMENT '评价时间（毫秒时间戳；列表倒序/时间段筛选）',\n" +
                "    `expire_time`     bigint(20)   NOT NULL COMMENT '过期时间（毫秒时间戳）＝评价时间+保留天数；查询按当前时间筛选，不清库',\n" +
                "    `ext`             longtext     COMMENT '业务维度扩展 JSON（如 agentKey/subject/tableId/feedback）',\n" +
                "    `create_by`       varchar(50)  DEFAULT NULL COMMENT '创建者',\n" +
                "    `create_at`       datetime(3)  DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',\n" +
                "    `update_by`       varchar(50)  DEFAULT NULL COMMENT '更新者',\n" +
                "    `update_at`       datetime(3)  DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',\n" +
                "    `valid`           char(1)      DEFAULT '1' COMMENT '有效性：1=有效 0=无效（取消评价同步置 0）',\n" +
                "    PRIMARY KEY (`id`),\n" +
                "    UNIQUE KEY `uk_sys_skill_rating_skill_rating` (`skill_code`, `rating_id`),\n" +
                "    KEY `idx_sys_skill_rating_time` (`skill_code`, `status`, `expire_time`, `rating_time`),\n" +
                "    KEY `idx_sys_skill_rating_conversation` (`conversation_id`)\n" +
                ") COMMENT='回答评价快照（MySQL 持久化；取消评价为软删 status=deleted，过期按 expire_time 时间筛选保留数据）'");
    }
}
