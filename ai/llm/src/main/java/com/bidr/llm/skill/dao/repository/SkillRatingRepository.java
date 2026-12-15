package com.bidr.llm.skill.dao.repository;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bidr.kernel.mybatis.repository.BaseSqlRepo;
import com.bidr.llm.skill.dao.entity.SkillRatingEntity;
import com.bidr.llm.skill.dao.mapper.SkillRatingMapper;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * 回答评价快照数据仓库（MySQL，BasePO 审计列自动填充）。
 */
@Service
public class SkillRatingRepository extends BaseSqlRepo<SkillRatingMapper, SkillRatingEntity> {

    public static final String STATUS_ACTIVE = "active";

    public static final String STATUS_DELETED = "deleted";

    /** 单条读取：仅 active ∧ valid=1 ∧ 未过期（expire_time &gt; now） */
    public SkillRatingEntity findActive(String skillCode, String ratingId, long now) {
        if (!StringUtils.hasText(skillCode) || !StringUtils.hasText(ratingId)) {
            return null;
        }
        return lambdaQuery()
                .eq(SkillRatingEntity::getSkillCode, skillCode)
                .eq(SkillRatingEntity::getRatingId, ratingId)
                .eq(SkillRatingEntity::getStatus, STATUS_ACTIVE)
                .eq(SkillRatingEntity::getValid, "1")
                .gt(SkillRatingEntity::getExpireTime, now)
                .last("limit 1")
                .one();
    }

    /** 某 skill 生效且未过期的评价清单（评价时间新→旧） */
    public List<SkillRatingEntity> listActive(String skillCode, long now) {
        if (!StringUtils.hasText(skillCode)) {
            return new ArrayList<>();
        }
        return lambdaQuery()
                .eq(SkillRatingEntity::getSkillCode, skillCode)
                .eq(SkillRatingEntity::getStatus, STATUS_ACTIVE)
                .eq(SkillRatingEntity::getValid, "1")
                .gt(SkillRatingEntity::getExpireTime, now)
                .orderByDesc(SkillRatingEntity::getRatingTime)
                .list();
    }

    /** 按 (skill_code, rating_id) upsert：带实体更新触发审计自动填充，可空列显式写 NULL */
    public boolean saveRating(SkillRatingEntity entity) {
        if (entity == null || !StringUtils.hasText(entity.getSkillCode())
                || !StringUtils.hasText(entity.getRatingId())) {
            return false;
        }
        SkillRatingEntity existing = findAny(entity.getSkillCode(), entity.getRatingId());
        if (entity.getValid() == null) {
            entity.setValid("1");
        }
        if (existing == null) {
            return insert(entity);
        }
        // updateFill 会补 updateBy/updateAt；createBy/createAt 保留库内原值
        entity.setCreateBy(existing.getCreateBy());
        entity.setCreateAt(existing.getCreateAt());
        LambdaUpdateWrapper<SkillRatingEntity> wrapper = Wrappers.<SkillRatingEntity>lambdaUpdate()
                .eq(SkillRatingEntity::getSkillCode, entity.getSkillCode())
                .eq(SkillRatingEntity::getRatingId, entity.getRatingId());
        if (entity.getConversationId() == null) {
            wrapper.set(SkillRatingEntity::getConversationId, null);
        }
        if (entity.getMessageId() == null) {
            wrapper.set(SkillRatingEntity::getMessageId, null);
        }
        if (entity.getMessageTime() == null) {
            wrapper.set(SkillRatingEntity::getMessageTime, null);
        }
        return update(entity, wrapper);
    }

    /** 取消评价：软删保留行（status=deleted、valid=0，审计列自动更新） */
    public boolean markDeleted(String skillCode, String ratingId) {
        if (!StringUtils.hasText(skillCode) || !StringUtils.hasText(ratingId)) {
            return false;
        }
        SkillRatingEntity existing = findAny(skillCode, ratingId);
        if (existing == null || !STATUS_ACTIVE.equals(existing.getStatus())) {
            return false;
        }
        SkillRatingEntity patch = new SkillRatingEntity();
        patch.setStatus(STATUS_DELETED);
        patch.setValid("0");
        patch.setCreateBy(existing.getCreateBy());
        patch.setCreateAt(existing.getCreateAt());
        return update(patch, Wrappers.<SkillRatingEntity>lambdaUpdate()
                .eq(SkillRatingEntity::getSkillCode, skillCode)
                .eq(SkillRatingEntity::getRatingId, ratingId)
                .eq(SkillRatingEntity::getStatus, STATUS_ACTIVE));
    }

    private SkillRatingEntity findAny(String skillCode, String ratingId) {
        if (!StringUtils.hasText(skillCode) || !StringUtils.hasText(ratingId)) {
            return null;
        }
        return lambdaQuery()
                .eq(SkillRatingEntity::getSkillCode, skillCode)
                .eq(SkillRatingEntity::getRatingId, ratingId)
                .last("limit 1")
                .one();
    }
}
