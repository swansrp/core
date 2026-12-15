package com.bidr.llm.agent.conversation.dao.repository;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bidr.kernel.mybatis.repository.BaseSqlRepo;
import com.bidr.llm.agent.conversation.AgentConversationFolder;
import com.bidr.llm.agent.conversation.dao.entity.AgentConversationFolderEntity;
import com.bidr.llm.agent.conversation.dao.mapper.AgentConversationFolderMapper;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * 对话项目/文件夹数据仓库（MySQL，BasePO 审计列自动填充）。
 */
@Service
public class AgentConversationFolderRepository
        extends BaseSqlRepo<AgentConversationFolderMapper, AgentConversationFolderEntity> {

    public List<AgentConversationFolderEntity> listActive(String operator) {
        if (!StringUtils.hasText(operator)) {
            return new ArrayList<>();
        }
        return lambdaQuery()
                .eq(AgentConversationFolderEntity::getOperator, operator)
                .eq(AgentConversationFolderEntity::getStatus, AgentConversationFolder.STATUS_ACTIVE)
                .eq(AgentConversationFolderEntity::getValid, "1")
                .orderByAsc(AgentConversationFolderEntity::getCreateAt)
                .list();
    }

    public AgentConversationFolderEntity findActive(String operator, String folderId) {
        if (!StringUtils.hasText(operator) || !StringUtils.hasText(folderId)) {
            return null;
        }
        return lambdaQuery()
                .eq(AgentConversationFolderEntity::getOperator, operator)
                .eq(AgentConversationFolderEntity::getFolderId, folderId)
                .eq(AgentConversationFolderEntity::getStatus, AgentConversationFolder.STATUS_ACTIVE)
                .eq(AgentConversationFolderEntity::getValid, "1")
                .last("limit 1")
                .one();
    }

    public boolean insertFolder(AgentConversationFolderEntity entity) {
        if (entity == null || !StringUtils.hasText(entity.getFolderId())) {
            return false;
        }
        if (entity.getValid() == null) {
            entity.setValid("1");
        }
        return insert(entity);
    }

    public boolean updateFolder(AgentConversationFolderEntity entity) {
        if (entity == null || !StringUtils.hasText(entity.getFolderId())) {
            return false;
        }
        if (entity.getValid() == null) {
            entity.setValid("1");
        }
        AgentConversationFolderEntity existing = findActive(entity.getOperator(), entity.getFolderId());
        if (existing != null) {
            // updateFill 会补 updateBy/updateAt；createBy/createAt 保留库内原值
            entity.setCreateBy(existing.getCreateBy());
            entity.setCreateAt(existing.getCreateAt());
        }
        return update(entity, Wrappers.<AgentConversationFolderEntity>lambdaUpdate()
                .eq(AgentConversationFolderEntity::getFolderId, entity.getFolderId())
                .eq(AgentConversationFolderEntity::getOperator, entity.getOperator()));
    }

    /** 软删除项目：status=deleted、valid=0（保留行供回归分析，审计列自动更新） */
    public boolean markDeleted(String operator, String folderId) {
        if (!StringUtils.hasText(operator) || !StringUtils.hasText(folderId)) {
            return false;
        }
        AgentConversationFolderEntity existing = findActive(operator, folderId);
        if (existing == null) {
            return false;
        }
        AgentConversationFolderEntity patch = new AgentConversationFolderEntity();
        patch.setStatus(AgentConversationFolder.STATUS_DELETED);
        patch.setValid("0");
        patch.setCreateBy(existing.getCreateBy());
        patch.setCreateAt(existing.getCreateAt());
        return update(patch, Wrappers.<AgentConversationFolderEntity>lambdaUpdate()
                .eq(AgentConversationFolderEntity::getOperator, operator)
                .eq(AgentConversationFolderEntity::getFolderId, folderId)
                .eq(AgentConversationFolderEntity::getStatus, AgentConversationFolder.STATUS_ACTIVE));
    }
}
