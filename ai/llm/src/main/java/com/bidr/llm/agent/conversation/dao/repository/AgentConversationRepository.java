package com.bidr.llm.agent.conversation.dao.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bidr.kernel.mybatis.repository.BaseSqlRepo;
import com.bidr.llm.agent.conversation.AgentConversation;
import com.bidr.llm.agent.conversation.dao.entity.AgentConversationEntity;
import com.bidr.llm.agent.conversation.dao.mapper.AgentConversationMapper;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Date;
import java.util.List;

/**
 * 对话历史数据仓库（MySQL）。
 *
 * <p>列表查询只取列表列（不查 messages 大字段）；写腿走带实体的 insert/update，确保
 * BasePO 审计列 createBy/createAt/updateBy/updateAt 由框架自动填充；需要清空的可空列
 * （agent_code/folder_id）用 wrapper 显式 set null（MyBatis-Plus 默认跳过实体 null 字段）。</p>
 */
@Service
public class AgentConversationRepository extends BaseSqlRepo<AgentConversationMapper, AgentConversationEntity> {

    public AgentConversationEntity findByConversationId(String conversationId) {
        if (!StringUtils.hasText(conversationId)) {
            return null;
        }
        return lambdaQuery()
                .eq(AgentConversationEntity::getConversationId, conversationId)
                .last("limit 1")
                .one();
    }

    /**
     * 列表候选（已按 operator/status/valid/agentCode 过滤，SQL 级时间预筛：
     * 置顶 OR update_at &gt;= minUpdateAt）。不查 messages 列；精确的按 agentCode 保留天数过滤
     * 由服务层按最后修改时间 updateAt 再做一次。
     */
    public List<AgentConversationEntity> listCandidates(String operator, String agentCode,
                                                        boolean allScope, Date minUpdateAt) {
        LambdaQueryWrapper<AgentConversationEntity> wrapper = Wrappers.lambdaQuery(AgentConversationEntity.class);
        wrapper.select(AgentConversationEntity::getId,
                AgentConversationEntity::getConversationId,
                AgentConversationEntity::getAgentCode,
                AgentConversationEntity::getOperator,
                AgentConversationEntity::getTitle,
                AgentConversationEntity::getStatus,
                AgentConversationEntity::getPinned,
                AgentConversationEntity::getFolderId,
                AgentConversationEntity::getMessageCount,
                AgentConversationEntity::getCreateBy,
                AgentConversationEntity::getCreateAt,
                AgentConversationEntity::getUpdateBy,
                AgentConversationEntity::getUpdateAt,
                AgentConversationEntity::getValid);
        wrapper.eq(AgentConversationEntity::getStatus, AgentConversation.STATUS_ACTIVE);
        wrapper.eq(AgentConversationEntity::getValid, "1");
        if (!allScope) {
            wrapper.eq(AgentConversationEntity::getOperator, operator);
        }
        if (StringUtils.hasText(agentCode)) {
            wrapper.eq(AgentConversationEntity::getAgentCode, agentCode.trim());
        }
        wrapper.and(w -> w.eq(AgentConversationEntity::getPinned, "1")
                .or()
                .ge(AgentConversationEntity::getUpdateAt, minUpdateAt));
        wrapper.orderByDesc(AgentConversationEntity::getUpdateAt);
        return select(wrapper);
    }

    /** 整行落库：不存在则插、存在则带实体更新（审计列自动填充；可空列显式写 NULL） */
    public boolean saveConversation(AgentConversationEntity entity) {
        if (entity == null || !StringUtils.hasText(entity.getConversationId())) {
            return false;
        }
        AgentConversationEntity existing = findByConversationId(entity.getConversationId());
        if (entity.getValid() == null) {
            entity.setValid("1");
        }
        if (existing == null) {
            return insert(entity);
        }
        // updateFill 会补 updateBy/updateAt；createBy/createAt 以库内原值为准，避免更新时被误填
        entity.setCreateBy(existing.getCreateBy());
        entity.setCreateAt(existing.getCreateAt());
        LambdaUpdateWrapper<AgentConversationEntity> wrapper = Wrappers.<AgentConversationEntity>lambdaUpdate()
                .eq(AgentConversationEntity::getConversationId, entity.getConversationId());
        if (entity.getAgentCode() == null) {
            wrapper.set(AgentConversationEntity::getAgentCode, null);
        }
        if (entity.getFolderId() == null) {
            wrapper.set(AgentConversationEntity::getFolderId, null);
        }
        return update(entity, wrapper);
    }

    /** 软删除对话：status=deleted、valid=0（保留行供回归分析，审计列自动更新） */
    public boolean markDeleted(String conversationId) {
        if (!StringUtils.hasText(conversationId)) {
            return false;
        }
        LambdaQueryWrapper<AgentConversationEntity> query = Wrappers.<AgentConversationEntity>lambdaQuery()
                .select(AgentConversationEntity::getCreateBy, AgentConversationEntity::getCreateAt)
                .eq(AgentConversationEntity::getConversationId, conversationId)
                .eq(AgentConversationEntity::getStatus, AgentConversation.STATUS_ACTIVE)
                .last("limit 1");
        List<AgentConversationEntity> rows = select(query);
        AgentConversationEntity existing = rows == null || rows.isEmpty() ? null : rows.get(0);
        if (existing == null) {
            return false;
        }
        AgentConversationEntity patch = new AgentConversationEntity();
        patch.setStatus(AgentConversation.STATUS_DELETED);
        patch.setValid("0");
        patch.setCreateBy(existing.getCreateBy());
        patch.setCreateAt(existing.getCreateAt());
        return update(patch, Wrappers.<AgentConversationEntity>lambdaUpdate()
                .eq(AgentConversationEntity::getConversationId, conversationId)
                .eq(AgentConversationEntity::getStatus, AgentConversation.STATUS_ACTIVE));
    }

    /** 删除项目时把该操作人名下（正常态）对话移出项目（只清 folder_id） */
    public boolean clearFolder(String operator, String folderId) {
        if (!StringUtils.hasText(operator) || !StringUtils.hasText(folderId)) {
            return false;
        }
        LambdaQueryWrapper<AgentConversationEntity> query = Wrappers.<AgentConversationEntity>lambdaQuery()
                .select(AgentConversationEntity::getConversationId,
                        AgentConversationEntity::getCreateBy,
                        AgentConversationEntity::getCreateAt)
                .eq(AgentConversationEntity::getOperator, operator)
                .eq(AgentConversationEntity::getFolderId, folderId)
                .eq(AgentConversationEntity::getStatus, AgentConversation.STATUS_ACTIVE)
                .eq(AgentConversationEntity::getValid, "1");
        List<AgentConversationEntity> rows = select(query);
        if (rows == null || rows.isEmpty()) {
            return false;
        }
        boolean changed = false;
        for (AgentConversationEntity row : rows) {
            AgentConversationEntity patch = new AgentConversationEntity();
            patch.setCreateBy(row.getCreateBy());
            patch.setCreateAt(row.getCreateAt());
            changed |= update(patch, Wrappers.<AgentConversationEntity>lambdaUpdate()
                    .eq(AgentConversationEntity::getConversationId, row.getConversationId())
                    .set(AgentConversationEntity::getFolderId, null));
        }
        return changed;
    }
}
