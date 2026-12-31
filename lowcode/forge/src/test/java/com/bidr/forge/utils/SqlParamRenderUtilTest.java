package com.bidr.forge.utils;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Title: SqlParamRenderUtilTest
 * Description: {@link SqlParamRenderUtil} 命名参数内联单测（「查看查询 SQL」回显用）。
 * <p>
 * 期望口径：只替换普通 SQL 区的 :param_N 占位符；字符串加单引号并转义，集合展开为逗号分隔的值
 * （括号由 IN (:param_N) 自带），null 落 NULL，参数缺失保留占位符；
 * 字符串字面量、引号标识符、注释中的 :param_N 以及 :: / :param_0abc 等非占位符内容不受影响。
 *
 * @author Sharp
 * @since 2025-12-31
 */
public class SqlParamRenderUtilTest {

    @Test
    public void testInlineScalarAndCollection() {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("param_0", "O'Reilly");
        parameters.put("param_1", 12);
        parameters.put("param_2", Arrays.asList("A", "B"));
        parameters.put("param_3", null);

        String sql = "SELECT * FROM t WHERE name = :param_0 AND age > :param_1 AND type IN (:param_2) AND x IS :param_3";

        Assert.assertEquals(
                SqlParamRenderUtil.inlineNamedParams(sql, parameters),
                "SELECT * FROM t WHERE name = 'O''Reilly' AND age > 12 AND type IN ('A', 'B') AND x IS NULL");
    }

    @Test
    public void testSuffixedAndMissingParams() {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("param_0_start", "2026-01-01");
        parameters.put("param_0_end", "2026-12-31");

        String sql = "d BETWEEN :param_0_start AND :param_0_end AND other = :param_9";

        Assert.assertEquals(
                SqlParamRenderUtil.inlineNamedParams(sql, parameters),
                "d BETWEEN '2026-01-01' AND '2026-12-31' AND other = :param_9");
    }

    @Test
    public void testNonParamColonUntouched() {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("param_0", "x");

        String sql = "SELECT '12:30:00' AS t, a::int AS b WHERE c = :param_0";

        Assert.assertEquals(
                SqlParamRenderUtil.inlineNamedParams(sql, parameters),
                "SELECT '12:30:00' AS t, a::int AS b WHERE c = 'x'");
    }

    @Test
    public void testLiteralAndCommentSkipped() {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("param_0", 2026);

        String sql = "SELECT ':param_0' AS a, `:param_0` AS b FROM t "
                + "WHERE dy = :param_0 AND remark = ':param_0' "
                + "AND flag = 1 -- :param_0\n"
                + "/* :param_0 */ AND c = 'it''s :param_0' AND d = 'esc\\':param_0'";

        Assert.assertEquals(
                SqlParamRenderUtil.inlineNamedParams(sql, parameters),
                "SELECT ':param_0' AS a, `:param_0` AS b FROM t "
                        + "WHERE dy = 2026 AND remark = ':param_0' "
                        + "AND flag = 1 -- :param_0\n"
                        + "/* :param_0 */ AND c = 'it''s :param_0' AND d = 'esc\\':param_0'");
    }

    @Test
    public void testBoundaryRejectsLongerIdentAndDoubleColon() {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("param_0", 7);

        String sql = "SELECT :param_0abc, ::param_0, x::param_0 WHERE y = :param_0";

        Assert.assertEquals(
                SqlParamRenderUtil.inlineNamedParams(sql, parameters),
                "SELECT :param_0abc, ::param_0, x::param_0 WHERE y = 7");
    }

    @Test
    public void testDateAndDecimalFormatting() {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("param_0", new BigDecimal("1E+3"));
        parameters.put("param_1", LocalDate.of(2026, 1, 2));
        parameters.put("param_2", LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        parameters.put("param_3", Timestamp.valueOf("2026-01-02 03:04:05"));

        String sql = "SELECT :param_0, :param_1, :param_2, :param_3";

        Assert.assertEquals(
                SqlParamRenderUtil.inlineNamedParams(sql, parameters),
                "SELECT 1000, '2026-01-02', '2026-01-02 03:04:05', '2026-01-02 03:04:05'");
    }
}
