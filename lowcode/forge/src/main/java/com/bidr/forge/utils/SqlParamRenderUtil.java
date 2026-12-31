package com.bidr.forge.utils;

import com.bidr.kernel.utils.FuncUtil;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.Date;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 命名参数 SQL 回显工具。
 * <p>
 * 动态 Portal 的 SQL 一律以 {@code :param_N} 绑定参数值，直接回显对排查不直观；
 * 本工具只在「查看查询 SQL」时把参数内联成字面量，便于复制到数据库客户端直接执行。
 * 仅匹配本框架生成的 param 占位符，并跳过字符串字面量、反引号标识符与注释，不触碰 SQL 中的其它冒号内容。
 * </p>
 *
 * @author Sharp
 * @since 2025-12-31
 */
public final class SqlParamRenderUtil {

    private static final Pattern NAMED_PARAM = Pattern.compile("param_\\d+(?:_[A-Za-z0-9_]+)?");

    private static final DateTimeFormatter DATE_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private SqlParamRenderUtil() {
    }

    /**
     * 将 SQL 中的 :param_N 占位符替换为参数字面量；参数缺失时保留原占位符
     */
    public static String inlineNamedParams(String sql, Map<String, Object> parameters) {
        if (FuncUtil.isEmpty(sql) || FuncUtil.isEmpty(parameters)) {
            return sql;
        }
        StringBuilder out = new StringBuilder(sql.length());
        int len = sql.length();
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            // 跳过单引号字符串 / 双引号标识符 / 反引号标识符（内部不绑定参数）
            if (c == '\'' || c == '"' || c == '`') {
                int end = skipQuoted(sql, i, c);
                out.append(sql, i, end);
                i = end;
                continue;
            }
            // 跳过行注释 -- （MySQL 要求后随空白）与 #
            if ((c == '-' && i + 1 < len && sql.charAt(i + 1) == '-'
                    && (i + 2 >= len || Character.isWhitespace(sql.charAt(i + 2)))) || c == '#') {
                int end = skipLineComment(sql, i);
                out.append(sql, i, end);
                i = end;
                continue;
            }
            // 跳过块注释 /* ... */
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                int end = skipBlockComment(sql, i);
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == ':' && (i == 0 || (sql.charAt(i - 1) != ':' && !isIdentChar(sql.charAt(i - 1))))) {
                Matcher matcher = NAMED_PARAM.matcher(sql);
                matcher.region(i + 1, len);
                if (matcher.lookingAt()) {
                    String key = matcher.group();
                    int end = matcher.end();
                    // 右侧须为边界，避免把 :param_0abc 误判为 :param_0
                    boolean rightBoundary = end >= len || !isIdentChar(sql.charAt(end));
                    if (rightBoundary && parameters.containsKey(key)) {
                        out.append(renderValue(parameters.get(key)));
                        i = end;
                        continue;
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /**
     * 跳过一个引号包裹的字面量/标识符，返回结束引号之后的下标（未闭合时返回串尾）
     */
    private static int skipQuoted(String sql, int start, char quote) {
        int i = start + 1;
        int len = sql.length();
        while (i < len) {
            char c = sql.charAt(i);
            if (c == '\\' && quote != '`' && i + 1 < len) {
                // MySQL 默认模式下的反斜杠转义
                i += 2;
                continue;
            }
            if (c == quote) {
                if (i + 1 < len && sql.charAt(i + 1) == quote) {
                    // 双写转义（'' / "" / ``）
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return len;
    }

    private static int skipLineComment(String sql, int start) {
        int idx = sql.indexOf('\n', start);
        return idx < 0 ? sql.length() : idx + 1;
    }

    private static int skipBlockComment(String sql, int start) {
        int idx = sql.indexOf("*/", start + 2);
        return idx < 0 ? sql.length() : idx + 2;
    }

    private static String renderValue(Object value) {
        if (value == null) {
            return "NULL";
        }
        if (value instanceof Collection) {
            // IN 占位符在 SQL 里已带括号（IN (:param_N)），集合只展开为逗号分隔的值
            StringBuilder sb = new StringBuilder();
            boolean first = true;
            for (Object item : (Collection<?>) value) {
                if (!first) {
                    sb.append(", ");
                }
                sb.append(renderScalar(item));
                first = false;
            }
            return sb.toString();
        }
        if (value.getClass().isArray()) {
            StringBuilder sb = new StringBuilder();
            int length = Array.getLength(value);
            for (int i = 0; i < length; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(renderScalar(Array.get(value, i)));
            }
            return sb.toString();
        }
        return renderScalar(value);
    }

    private static String renderScalar(Object value) {
        if (value == null) {
            return "NULL";
        }
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).toPlainString();
        }
        if (value instanceof Number || value instanceof Boolean) {
            return value.toString();
        }
        if (value instanceof java.sql.Date) {
            return quote(((java.sql.Date) value).toLocalDate().format(DATE_FMT));
        }
        if (value instanceof Timestamp) {
            Timestamp ts = (Timestamp) value;
            String text = ts.toLocalDateTime().format(DATE_TIME_FMT);
            if (ts.getNanos() % 1_000_000_000 != 0) {
                text = text + "." + String.format("%03d", ts.getNanos() / 1_000_000);
            }
            return quote(text);
        }
        if (value instanceof Date) {
            return quote(((Date) value).toInstant().atZone(ZoneId.systemDefault()).format(DATE_TIME_FMT));
        }
        if (value instanceof LocalDateTime) {
            return quote(((LocalDateTime) value).format(DATE_TIME_FMT));
        }
        if (value instanceof LocalDate) {
            return quote(((LocalDate) value).format(DATE_FMT));
        }
        if (value instanceof LocalTime) {
            return quote(((LocalTime) value).format(TIME_FMT));
        }
        if (value instanceof ZonedDateTime) {
            return quote(((ZonedDateTime) value).format(DATE_TIME_FMT));
        }
        if (value instanceof OffsetDateTime) {
            return quote(((OffsetDateTime) value).format(DATE_TIME_FMT));
        }
        if (value instanceof Instant) {
            return quote(((Instant) value).atZone(ZoneId.systemDefault()).format(DATE_TIME_FMT));
        }
        return quote(String.valueOf(value));
    }

    private static String quote(String text) {
        return "'" + text.replace("\\", "\\\\").replace("'", "''") + "'";
    }
}
