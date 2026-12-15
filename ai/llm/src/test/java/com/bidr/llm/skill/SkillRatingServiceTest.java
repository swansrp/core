package com.bidr.llm.skill;

import com.bidr.llm.skill.dao.entity.SkillRatingEntity;
import com.bidr.llm.skill.dao.repository.SkillRatingRepository;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Title: SkillRatingServiceTest
 * Description: 评价单条读口（get）与列表口径：MySQL 迁移后行为锁——写读对称、点亮态回显，
 * 取消评价软删（行保留、读口不可见），过期按 expire_time 时间筛选（不清库），不同 skill 隔离。
 */
public class SkillRatingServiceTest {

    private static final String SKILL = "inkhub-check";

    private static final String OTHER_SKILL = "chatbi-route";

    private static final String RATING_ID = "sess-001";

    private static String key(String skill, String ratingId) {
        return skill + "|" + ratingId;
    }

    private static SkillRatingService service(Map<String, SkillRatingEntity> backing) {
        SkillRatingRepository repo = mock(SkillRatingRepository.class);
        when(repo.saveRating(any())).thenAnswer(inv -> {
            SkillRatingEntity entity = inv.getArgument(0);
            backing.put(key(entity.getSkillCode(), entity.getRatingId()), entity);
            return true;
        });
        when(repo.findActive(anyString(), anyString(), anyLong())).thenAnswer(inv -> {
            String skill = inv.getArgument(0);
            String ratingId = inv.getArgument(1);
            long now = inv.getArgument(2);
            SkillRatingEntity e = backing.get(key(skill, ratingId));
            if (e == null || !SkillRatingRepository.STATUS_ACTIVE.equals(e.getStatus())) {
                return null;
            }
            return e.getExpireTime() != null && e.getExpireTime() > now ? e : null;
        });
        when(repo.markDeleted(anyString(), anyString())).thenAnswer(inv -> {
            SkillRatingEntity e = backing.get(key(inv.getArgument(0), inv.getArgument(1)));
            if (e != null) {
                e.setStatus(SkillRatingRepository.STATUS_DELETED);
                return true;
            }
            return false;
        });
        when(repo.listActive(anyString(), anyLong())).thenAnswer(inv -> {
            String skill = inv.getArgument(0);
            long now = inv.getArgument(1);
            List<SkillRatingEntity> out = new ArrayList<>();
            for (SkillRatingEntity e : backing.values()) {
                if (skill.equals(e.getSkillCode())
                        && SkillRatingRepository.STATUS_ACTIVE.equals(e.getStatus())
                        && e.getExpireTime() != null && e.getExpireTime() > now) {
                    out.add(e);
                }
            }
            return out.stream()
                    .sorted(Comparator.comparingLong((SkillRatingEntity e) ->
                            e.getRatingTime() == null ? 0L : e.getRatingTime()).reversed())
                    .collect(Collectors.toList());
        });
        return new SkillRatingService(repo);
    }

    private static SkillRatingRecord record(String rating) {
        SkillRatingRecord record = new SkillRatingRecord();
        record.setRatingId(RATING_ID);
        record.setConversationId(RATING_ID);
        record.setMessageId(RATING_ID);
        record.setOperator("000001");
        record.setQuestion("张某是不是财务部经理");
        record.setAnswer("是，依据任命文件第 2 页");
        record.setRating(rating);
        record.getExt().put("subject", "39");
        record.getExt().put("agentKey", SKILL);
        return record;
    }

    @Test
    public void 写入后按同口径读回评价与业务维度() {
        Map<String, SkillRatingEntity> backing = new ConcurrentHashMap<>();
        SkillRatingService service = service(backing);
        service.save(SKILL, record("dislike"), 30);

        SkillRatingRecord read = service.get(SKILL, RATING_ID);
        Assert.assertNotNull("写读须同口径命中", read);
        Assert.assertEquals("dislike", read.getRating());
        Assert.assertEquals("000001", read.getOperator());
        Assert.assertEquals("39", read.getExt().get("subject"));
        Assert.assertNotNull(read.getRatingTime());
        SkillRatingEntity row = backing.get(key(SKILL, RATING_ID));
        Assert.assertEquals(SkillRatingRepository.STATUS_ACTIVE, row.getStatus());
        Assert.assertTrue("过期时间按保留天数计算",
                row.getExpireTime() - row.getRatingTime() == 30L * 24 * 3600 * 1000);
    }

    @Test
    public void 未评价返回空而非异常() {
        SkillRatingService service = service(new ConcurrentHashMap<>());
        Assert.assertNull(service.get(SKILL, "never-rated"));
    }

    @Test
    public void 快照已过期返回空且行仍保留() {
        Map<String, SkillRatingEntity> backing = new ConcurrentHashMap<>();
        SkillRatingService service = service(backing);
        service.save(SKILL, record("like"), 30);
        SkillRatingEntity row = backing.get(key(SKILL, RATING_ID));
        row.setExpireTime(System.currentTimeMillis() - 1);
        Assert.assertNull("过期后读口按未评价返回", service.get(SKILL, RATING_ID));
        Assert.assertTrue("过期行保留在库里供分析", backing.containsKey(key(SKILL, RATING_ID)));
        Assert.assertTrue("过期后不进入运营统计", service.list(SKILL, null).getRecords().isEmpty());
    }

    @Test
    public void 仓库异常时读口降级为空() {
        SkillRatingRepository repo = mock(SkillRatingRepository.class);
        when(repo.findActive(anyString(), anyString(), anyLong())).thenThrow(new RuntimeException("db down"));
        SkillRatingService service = new SkillRatingService(repo);
        Assert.assertNull(service.get(SKILL, RATING_ID));
    }

    @Test
    public void 参数空白按未评价处理() {
        SkillRatingService service = service(new ConcurrentHashMap<>());
        Assert.assertNull(service.get(null, RATING_ID));
        Assert.assertNull(service.get("", RATING_ID));
        Assert.assertNull(service.get(SKILL, null));
        Assert.assertNull(service.get(SKILL, "  "));
    }

    @Test
    public void 同ratingId在不同skill下互不串() {
        Map<String, SkillRatingEntity> backing = new ConcurrentHashMap<>();
        SkillRatingService service = service(backing);
        service.save(SKILL, record("dislike"), 30);
        service.save(OTHER_SKILL, record("like"), 30);

        Assert.assertEquals("dislike", service.get(SKILL, RATING_ID).getRating());
        Assert.assertEquals("like", service.get(OTHER_SKILL, RATING_ID).getRating());
    }

    @Test
    public void 重复评价原地覆盖读回最新态且取消为软删() {
        Map<String, SkillRatingEntity> backing = new ConcurrentHashMap<>();
        SkillRatingService service = service(backing);
        service.save(SKILL, record("like"), 30);
        service.save(SKILL, record("dislike"), 30);
        Assert.assertEquals("dislike", service.get(SKILL, RATING_ID).getRating());

        service.remove(SKILL, RATING_ID);
        Assert.assertNull("取消评价后不得残留点亮态", service.get(SKILL, RATING_ID));
        Assert.assertEquals("取消评价为软删，行保留", SkillRatingRepository.STATUS_DELETED,
                backing.get(key(SKILL, RATING_ID)).getStatus());

        // 重新评价复活为 active
        service.save(SKILL, record("like"), 30);
        Assert.assertEquals("like", service.get(SKILL, RATING_ID).getRating());
        Assert.assertEquals(SkillRatingRepository.STATUS_ACTIVE,
                backing.get(key(SKILL, RATING_ID)).getStatus());
    }

    @Test
    public void 列表按筛选与extEquals过滤() {
        Map<String, SkillRatingEntity> backing = new ConcurrentHashMap<>();
        SkillRatingService service = service(backing);
        service.save(SKILL, record("like"), 30);
        SkillRatingRecord other = record("dislike");
        other.setRatingId("sess-002");
        other.getExt().put("subject", "40");
        service.save(SKILL, other, 30);

        SkillRatingFilter filter = new SkillRatingFilter();
        filter.getExtEquals().put("subject", "39");
        SkillRatingStatRes stat = service.list(SKILL, filter);
        Assert.assertEquals(1, stat.getTotal());
        Assert.assertEquals(1, stat.getLikeCount());
        Assert.assertEquals(0, stat.getDislikeCount());
        Assert.assertEquals(RATING_ID, stat.getRecords().get(0).getRatingId());
    }
}
