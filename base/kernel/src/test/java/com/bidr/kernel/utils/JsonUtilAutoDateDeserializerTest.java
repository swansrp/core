package com.bidr.kernel.utils;

import org.junit.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * Title: JsonUtilAutoDateDeserializerTest
 * Description: {@link JsonUtil.AutoDateDeserializer} 加法兜底单测（2026-12-09）——
 * MDM 组织同步实测属性值自带一层 JSON 引号（""2021-08-16T13:54:19""），整条解析链被
 * 首尾引号打崩（InvalidFormatException × 6616/轮）。加法两件：①剥首尾成对引号；
 * ②FORMATTERS 队尾追加 ISO-8601 无时区形态。纯 JUnit4，不起 Spring。
 *
 * @author sharp
 * @since 2026-12-09
 */
public class JsonUtilAutoDateDeserializerTest {

    private static final ZoneId ZONE_CN = ZoneId.of("Asia/Shanghai");

    private static long millisOf(int year, int month, int day, int hour, int minute, int second) {
        return LocalDateTime.of(year, month, day, hour, minute, second)
                .atZone(ZONE_CN).toInstant().toEpochMilli();
    }

    private static Date readDate(String jsonDoc) throws Exception {
        return JsonUtil.readDateJsonOrThrow(jsonDoc, null, Date.class);
    }

    @Test
    public void quotedIsoTValueStillParses() throws Exception {
        // MDM 实测形态：值自带一层引号（JSON 转义后内容为 "2021-08-16T13:54:19"）
        Date date = readDate("\"\\\"2021-08-16T13:54:19\\\"\"");
        assertEquals(millisOf(2021, 8, 16, 13, 54, 19), date.getTime());
    }

    @Test
    public void plainIsoTParses() throws Exception {
        Date date = readDate("\"2021-08-16T13:54:19\"");
        assertEquals(millisOf(2021, 8, 16, 13, 54, 19), date.getTime());
    }

    @Test
    public void isoTWithMillisParses() throws Exception {
        Date date = readDate("\"2021-08-16T13:54:19.123\"");
        assertEquals(millisOf(2021, 8, 16, 13, 54, 19) + 123, date.getTime());
    }

    @Test
    public void legacyFormatsUnchanged() throws Exception {
        assertEquals(millisOf(2021, 8, 16, 13, 54, 19),
                readDate("\"2021-08-16 13:54:19\"").getTime());
        assertEquals(millisOf(2021, 8, 16, 0, 0, 0),
                readDate("\"2021/08/16\"").getTime());
        assertEquals(millisOf(2021, 8, 16, 0, 0, 0),
                readDate("\"20210816\"").getTime());
    }

    @Test
    public void offsetIsoStillWins() throws Exception {
        // 带 Offset 的 ISO-8601 走既有 2.1 腿：2021-08-16T05:54:19Z ＝ 东八区 13:54:19
        Date date = readDate("\"2021-08-16T05:54:19Z\"");
        assertEquals(millisOf(2021, 8, 16, 13, 54, 19), date.getTime());
    }

    @Test
    public void quotedEmptyStringIsNull() throws Exception {
        assertNull(readDate("\"\\\"\\\"\""));
        assertNull(readDate("\"\""));
    }
}
