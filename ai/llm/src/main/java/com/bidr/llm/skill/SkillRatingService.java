package com.bidr.llm.skill;

import com.bidr.llm.skill.dao.entity.SkillRatingEntity;
import com.bidr.llm.skill.dao.repository.SkillRatingRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.*;

/**
 * Title: SkillRatingService
 * Description: skill 回答评价 MySQL 存储（skill 管理平台底座的评价统计能力）——按 skillCode 隔离，
 * 一条评价一行 {@code sys_skill_rating}（uk=skill_code+rating_id；同回答重复评价原地覆盖）。
 * 取消评价为软删 {@code status=deleted}（保留数据供运营/回归分析）；过期按 {@code expire_time}
 * 时间筛选（写入时按业务方传入的保留天数计算），不再依赖 Redis TTL 物理删除。
 * <p>
 * 业务维度走 {@link SkillRatingRecord#getExt()}（JSON 落库），筛选走 {@link SkillRatingFilter#getExtEquals()} 精确匹配。
 * 写读异常只记日志，不打断业务交互。
 * </p>
 *
 * @author Sharp
 * @since 2026/8/16
 */
@Slf4j
@Service
public class SkillRatingService {

    /** 快照内提问/回答摘要截断长度（字）——save 前截断，业务方只管传原文 */
    private static final int SNAPSHOT_MAX_CHARS = 200;

    /** 统计返回明细上限（保留天数内的评价量级有限，上限仅防御异常膨胀） */
    private static final int MAX_RECORDS = 1000;

    private static final long DAY_MILLIS = 24L * 3600 * 1000;

    private final SkillRatingRepository ratingRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    public SkillRatingService(SkillRatingRepository ratingRepository) {
        this.ratingRepository = ratingRepository;
    }

    /**
     * 保存评价快照（同 skill+ratingId 覆盖写，取消过的同 id 重新评价会复活为 active）；摘要截断在此统一处理
     */
    public void save(String skillCode, SkillRatingRecord record, int retentionDays) {
        if (!StringUtils.hasText(skillCode) || record == null || !StringUtils.hasText(record.getRatingId())) {
            return;
        }
        if (!"like".equals(record.getRating()) && !"dislike".equals(record.getRating())) {
            throw new IllegalArgumentException("评价取值非法：" + record.getRating());
        }
        if (record.getRatingTime() == null) {
            record.setRatingTime(System.currentTimeMillis());
        }
        record.setQuestion(truncate(record.getQuestion()));
        record.setAnswer(truncate(record.getAnswer()));
        try {
            SkillRatingEntity entity = toEntity(skillCode.trim(), record);
            long expire = retentionDays > 0
                    ? record.getRatingTime() + retentionDays * DAY_MILLIS : 0L;
            entity.setExpireTime(expire);
            entity.setStatus(SkillRatingRepository.STATUS_ACTIVE);
            ratingRepository.saveRating(entity);
        } catch (Exception e) {
            log.warn("保存 skill 评价失败, skill={}, ratingId={}, error={}",
                    skillCode, record.getRatingId(), e.getMessage());
        }
    }

    /**
     * 单条评价读取（前端恢复"已点赞/已点踩"点亮态用）：
     * 未评价、已取消、快照已过保留期一律返回 null，调用方按"未评价"渲染
     */
    public SkillRatingRecord get(String skillCode, String ratingId) {
        if (!StringUtils.hasText(skillCode) || !StringUtils.hasText(ratingId)) {
            return null;
        }
        try {
            SkillRatingEntity entity = ratingRepository.findActive(
                    skillCode.trim(), ratingId.trim(), System.currentTimeMillis());
            return entity == null ? null : toRecord(entity);
        } catch (Exception e) {
            log.warn("读取 skill 评价失败, skill={}, ratingId={}, error={}",
                    skillCode, ratingId, e.getMessage());
            return null;
        }
    }

    /**
     * 取消评价：软删保留行（status=deleted），不再出现在读口/统计
     */
    public void remove(String skillCode, String ratingId) {
        if (!StringUtils.hasText(skillCode) || !StringUtils.hasText(ratingId)) {
            return;
        }
        try {
            ratingRepository.markDeleted(skillCode.trim(), ratingId.trim());
        } catch (Exception e) {
            log.warn("移除 skill 评价失败, skill={}, ratingId={}, error={}",
                    skillCode, ratingId, e.getMessage());
        }
    }

    /**
     * 运营统计：该 skill 生效且未过期的评价按筛选条件过滤（通用维度 + extEquals），汇总随筛选联动
     */
    public SkillRatingStatRes list(String skillCode, SkillRatingFilter filter) {
        SkillRatingStatRes result = new SkillRatingStatRes();
        if (!StringUtils.hasText(skillCode)) {
            return result;
        }
        List<SkillRatingEntity> rows;
        try {
            rows = ratingRepository.listActive(skillCode.trim(), System.currentTimeMillis());
        } catch (Exception e) {
            log.warn("查询 skill 评价列表失败, skill={}, error={}", skillCode, e.getMessage());
            return result;
        }
        if (rows == null || rows.isEmpty()) {
            return result;
        }
        List<SkillRatingRecord> collected = new ArrayList<>();
        for (SkillRatingEntity row : rows) {
            if (row == null) {
                continue;
            }
            SkillRatingRecord record = toRecord(row);
            if (matches(record, filter)) {
                collected.add(record);
            }
        }
        collected.sort(Comparator.comparingLong(
                (SkillRatingRecord r) -> r.getRatingTime() == null ? 0L : r.getRatingTime()).reversed());
        for (SkillRatingRecord record : collected) {
            if (result.getRecords().size() >= MAX_RECORDS) {
                break;
            }
            result.getRecords().add(record);
            result.setTotal(result.getTotal() + 1);
            if ("like".equals(record.getRating())) {
                result.setLikeCount(result.getLikeCount() + 1);
            } else {
                result.setDislikeCount(result.getDislikeCount() + 1);
            }
        }
        return result;
    }

    /**
     * 筛选匹配：通用维度（类型/评价人/时间段/关键词）+ 业务维度（extEquals 精确匹配，空值条件跳过）
     */
    private boolean matches(SkillRatingRecord record, SkillRatingFilter filter) {
        if (filter == null) {
            return true;
        }
        if (StringUtils.hasText(filter.getRating()) && !filter.getRating().equals(record.getRating())) {
            return false;
        }
        if (StringUtils.hasText(filter.getOperator())
                && (record.getOperator() == null || !filter.getOperator().equals(record.getOperator()))) {
            return false;
        }
        if (filter.getStartTime() != null && (record.getRatingTime() == null || record.getRatingTime() < filter.getStartTime())) {
            return false;
        }
        if (filter.getEndTime() != null && (record.getRatingTime() == null || record.getRatingTime() > filter.getEndTime())) {
            return false;
        }
        if (StringUtils.hasText(filter.getKeyword())) {
            String question = record.getQuestion() == null ? "" : record.getQuestion();
            String answer = record.getAnswer() == null ? "" : record.getAnswer();
            if (!question.contains(filter.getKeyword()) && !answer.contains(filter.getKeyword())) {
                return false;
            }
        }
        for (Map.Entry<String, String> entry : filter.getExtEquals().entrySet()) {
            if (!StringUtils.hasText(entry.getValue())) {
                continue;
            }
            String value = record.getExt() == null ? null : record.getExt().get(entry.getKey());
            if (value == null || !entry.getValue().equals(value)) {
                return false;
            }
        }
        return true;
    }

    private SkillRatingEntity toEntity(String skillCode, SkillRatingRecord record) {
        SkillRatingEntity entity = new SkillRatingEntity();
        entity.setRatingId(record.getRatingId());
        entity.setSkillCode(skillCode);
        entity.setConversationId(record.getConversationId());
        entity.setMessageId(record.getMessageId());
        entity.setOperator(record.getOperator());
        entity.setQuestion(record.getQuestion());
        entity.setAnswer(record.getAnswer());
        entity.setRating(record.getRating());
        entity.setMessageTime(record.getMessageTime());
        entity.setRatingTime(record.getRatingTime());
        try {
            entity.setExt(objectMapper.writeValueAsString(
                    record.getExt() == null ? Collections.emptyMap() : record.getExt()));
        } catch (Exception e) {
            log.warn("序列化 skill 评价扩展失败, skill={}, ratingId={}, error={}",
                    skillCode, record.getRatingId(), e.getMessage());
            entity.setExt("{}");
        }
        return entity;
    }

    private SkillRatingRecord toRecord(SkillRatingEntity entity) {
        SkillRatingRecord record = new SkillRatingRecord();
        record.setRatingId(entity.getRatingId());
        record.setConversationId(entity.getConversationId());
        record.setMessageId(entity.getMessageId());
        record.setOperator(entity.getOperator());
        record.setQuestion(entity.getQuestion());
        record.setAnswer(entity.getAnswer());
        record.setRating(entity.getRating());
        record.setMessageTime(entity.getMessageTime());
        record.setRatingTime(entity.getRatingTime());
        if (StringUtils.hasText(entity.getExt())) {
            try {
                Map<String, String> ext = objectMapper.readValue(entity.getExt(),
                        new TypeReference<Map<String, String>>() { });
                if (ext != null) {
                    record.getExt().putAll(ext);
                }
            } catch (Exception e) {
                log.warn("反序列化 skill 评价扩展失败, skill={}, ratingId={}, error={}",
                        entity.getSkillCode(), entity.getRatingId(), e.getMessage());
            }
        }
        return record;
    }

    private String truncate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= SNAPSHOT_MAX_CHARS ? text : text.substring(0, SNAPSHOT_MAX_CHARS) + "…";
    }
}
