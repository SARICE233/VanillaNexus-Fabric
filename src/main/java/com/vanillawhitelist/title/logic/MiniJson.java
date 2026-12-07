package com.vanillawhitelist.title.logic;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 极简 JSON 读写器（只依赖 java.*）。
 *
 * <p>模组里不能用外部 JSON 库（logic 包只允许 java.*），配置又必须可读可写，
 * 所以这里实现一个严格但够用的子集：对象、数组、字符串、数字、布尔、null。</p>
 *
 * <p>解析结果使用标准 JDK 类型：{@code Map<String,Object>}（保持插入顺序）、
 * {@code List<Object>}、{@code String}、{@code Long}（整数）/ {@code Double}（小数）、
 * {@code Boolean}、{@code null}。</p>
 *
 * <p>严格性：拒绝尾随内容、重复键、非法转义、裸控制字符、超深嵌套与 NaN/Infinity。</p>
 */
public final class MiniJson {
    /** 允许的最大嵌套深度，防止恶意配置造成栈溢出。 */
    public static final int MAX_DEPTH = 64;

    private MiniJson() {
    }

    /** JSON 解析失败。继承 IllegalArgumentException，调用方可以统一按“配置非法”处理。 */
    public static final class ParseException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public ParseException(String message) {
            super(message);
        }
    }

    /**
     * 解析 JSON 文本。
     *
     * @throws ParseException 文本为 null、为空、语法错误、重复键、深度超限时
     */
    public static Object parse(String text) {
        if (text == null) {
            throw new ParseException("JSON 文本不能为 null");
        }
        Parser parser = new Parser(text);
        Object value = parser.parseValue(0);
        parser.skipWhitespace();
        if (!parser.atEnd()) {
            throw new ParseException("JSON 结尾存在多余内容，位置 " + parser.position());
        }
        return value;
    }

    /**
     * 解析并断言顶层是对象。
     *
     * @throws ParseException 顶层不是对象时
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object value = parse(text);
        if (!(value instanceof Map)) {
            throw new ParseException("JSON 顶层必须是对象，实际为 " + typeName(value));
        }
        return (Map<String, Object>) value;
    }

    /**
     * 序列化为紧凑 JSON。
     *
     * @throws IllegalArgumentException 值类型不受支持、含 NaN/Infinity、或字符串含裸控制字符时
     */
    public static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        writeValue(sb, value, 0);
        return sb.toString();
    }

    /** 序列化为带两空格缩进的可读 JSON（配置文件用）。 */
    public static String writePretty(Object value) {
        StringBuilder sb = new StringBuilder();
        writePrettyValue(sb, value, 0);
        return sb.toString();
    }

    // ---------------------------------------------------------------- 读取辅助

    /**
     * 取字符串字段。
     *
     * @param fallback 字段缺失或为 null 时的返回值
     * @throws ParseException 字段存在但不是字符串时
     */
    public static String getString(Map<String, Object> map, String key, String fallback) {
        Object value = requireMap(map, key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof String)) {
            throw new ParseException("字段 '" + key + "' 必须是字符串，实际为 " + typeName(value));
        }
        return (String) value;
    }

    /**
     * 取必需字符串字段。
     *
     * @throws ParseException 字段缺失、为 null 或不是字符串时
     */
    public static String requireString(Map<String, Object> map, String key) {
        Object value = requireMap(map, key);
        if (!(value instanceof String)) {
            throw new ParseException("字段 '" + key + "' 必须存在且为字符串，实际为 " + typeName(value));
        }
        return (String) value;
    }

    /** 取整数字段；接受整数值的 Double。 */
    public static long getLong(Map<String, Object> map, String key, long fallback) {
        Object value = requireMap(map, key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Long) {
            return (Long) value;
        }
        if (value instanceof Double) {
            double d = (Double) value;
            if (d == Math.rint(d) && !Double.isInfinite(d)) {
                return (long) d;
            }
            throw new ParseException("字段 '" + key + "' 必须是整数，实际为 " + d);
        }
        throw new ParseException("字段 '" + key + "' 必须是数字，实际为 " + typeName(value));
    }

    /** 取 int 字段并做范围检查。 */
    public static int getInt(Map<String, Object> map, String key, int fallback) {
        long value = getLong(map, key, fallback);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new ParseException("字段 '" + key + "' 超出 int 范围: " + value);
        }
        return (int) value;
    }

    /** 取布尔字段。 */
    public static boolean getBoolean(Map<String, Object> map, String key, boolean fallback) {
        Object value = requireMap(map, key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Boolean)) {
            throw new ParseException("字段 '" + key + "' 必须是布尔值，实际为 " + typeName(value));
        }
        return (Boolean) value;
    }

    /**
     * 取数组字段。
     *
     * @return 缺失或 null 时返回 null
     * @throws ParseException 字段存在但不是数组时
     */
    @SuppressWarnings("unchecked")
    public static List<Object> getList(Map<String, Object> map, String key) {
        Object value = requireMap(map, key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof List)) {
            throw new ParseException("字段 '" + key + "' 必须是数组，实际为 " + typeName(value));
        }
        return (List<Object>) value;
    }

    /**
     * 取对象字段。
     *
     * @return 缺失或 null 时返回 null
     * @throws ParseException 字段存在但不是对象时
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> getObject(Map<String, Object> map, String key) {
        Object value = requireMap(map, key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map)) {
            throw new ParseException("字段 '" + key + "' 必须是对象，实际为 " + typeName(value));
        }
        return (Map<String, Object>) value;
    }

    private static Object requireMap(Map<String, Object> map, String key) {
        if (map == null) {
            throw new ParseException("对象不能为 null");
        }
        if (key == null) {
            throw new ParseException("字段名不能为 null");
        }
        return map.get(key);
    }

    /** 类型名（错误信息用）。 */
    public static String typeName(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Map) {
            return "object";
        }
        if (value instanceof List) {
            return "array";
        }
        if (value instanceof String) {
            return "string";
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        if (value instanceof Number) {
            return "number";
        }
        return value.getClass().getSimpleName();
    }

    // ---------------------------------------------------------------- 写

    private static void writeValue(StringBuilder sb, Object value, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("JSON 嵌套超过 " + MAX_DEPTH + " 层");
        }
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String) {
            appendString(sb, (String) value);
        } else if (value instanceof Boolean) {
            sb.append(((Boolean) value) ? "true" : "false");
        } else if (value instanceof Long || value instanceof Integer || value instanceof Short
                || value instanceof Byte) {
            sb.append(((Number) value).longValue());
        } else if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException("JSON 不支持 NaN/Infinity");
            }
            if (d == Math.rint(d) && Math.abs(d) < 9.0E15) {
                sb.append((long) d);
            } else {
                sb.append(d);
            }
        } else if (value instanceof Map) {
            appendObject(sb, (Map<?, ?>) value, depth);
        } else if (value instanceof List) {
            appendArray(sb, (List<?>) value, depth);
        } else if (value instanceof int[]) {
            int[] array = (int[]) value;
            sb.append('[');
            for (int i = 0; i < array.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(array[i]);
            }
            sb.append(']');
        } else {
            throw new IllegalArgumentException("不支持的 JSON 值类型: " + value.getClass().getName());
        }
    }

    private static void appendObject(StringBuilder sb, Map<?, ?> map, int depth) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String)) {
                throw new IllegalArgumentException("JSON 对象的键必须是字符串: " + entry.getKey());
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            appendString(sb, (String) entry.getKey());
            sb.append(':');
            writeValue(sb, entry.getValue(), depth + 1);
        }
        sb.append('}');
    }

    private static void appendArray(StringBuilder sb, List<?> list, int depth) {
        sb.append('[');
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            writeValue(sb, list.get(i), depth + 1);
        }
        sb.append(']');
    }

    private static void writePrettyValue(StringBuilder sb, Object value, int depth) {
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            if (map.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                indent(sb, depth + 1);
                appendString(sb, String.valueOf(entry.getKey()));
                sb.append(": ");
                writePrettyValue(sb, entry.getValue(), depth + 1);
                if (++i < map.size()) {
                    sb.append(',');
                }
                sb.append('\n');
            }
            indent(sb, depth);
            sb.append('}');
        } else if (value instanceof List) {
            List<?> list = (List<?>) value;
            if (list.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                indent(sb, depth + 1);
                writePrettyValue(sb, list.get(i), depth + 1);
                if (i + 1 < list.size()) {
                    sb.append(',');
                }
                sb.append('\n');
            }
            indent(sb, depth);
            sb.append(']');
        } else {
            writeValue(sb, value, depth);
        }
    }

    private static void indent(StringBuilder sb, int depth) {
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
    }

    private static void appendString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20 || c == 0x7F) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ---------------------------------------------------------------- 解析

    private static final class Parser {
        private final String text;
        private int pos;

        Parser(String text) {
            this.text = text;
        }

        int position() {
            return pos;
        }

        boolean atEnd() {
            return pos >= text.length();
        }

        void skipWhitespace() {
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue(int depth) {
            if (depth > MAX_DEPTH) {
                throw new ParseException("JSON 嵌套超过 " + MAX_DEPTH + " 层");
            }
            skipWhitespace();
            if (atEnd()) {
                throw new ParseException("JSON 意外结束，位置 " + pos);
            }
            char c = text.charAt(pos);
            return switch (c) {
                case '{' -> parseObject(depth);
                case '[' -> parseArray(depth);
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObject(int depth) {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (peek() == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (peek() != '"') {
                    throw new ParseException("对象的键必须是字符串，位置 " + pos);
                }
                String key = parseString();
                if (map.containsKey(key)) {
                    throw new ParseException("重复的键: '" + key + "'，位置 " + pos);
                }
                skipWhitespace();
                expect(':');
                Object value = parseValue(depth + 1);
                map.put(key, value);
                skipWhitespace();
                char c = peek();
                if (c == ',') {
                    pos++;
                    continue;
                }
                if (c == '}') {
                    pos++;
                    return map;
                }
                throw new ParseException("对象缺少 ',' 或 '}'，位置 " + pos);
            }
        }

        private List<Object> parseArray(int depth) {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (peek() == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue(depth + 1));
                skipWhitespace();
                char c = peek();
                if (c == ',') {
                    pos++;
                    continue;
                }
                if (c == ']') {
                    pos++;
                    return list;
                }
                throw new ParseException("数组缺少 ',' 或 ']'，位置 " + pos);
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (atEnd()) {
                    throw new ParseException("字符串未闭合，位置 " + pos);
                }
                char c = text.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (atEnd()) {
                        throw new ParseException("转义未完成，位置 " + pos);
                    }
                    char esc = text.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > text.length()) {
                                throw new ParseException("\\u 转义不完整，位置 " + pos);
                            }
                            String hex = text.substring(pos, pos + 4);
                            pos += 4;
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                            } catch (NumberFormatException e) {
                                throw new ParseException("非法的 \\u 转义: " + hex);
                            }
                        }
                        default -> throw new ParseException("非法的转义字符: \\" + esc + "，位置 " + (pos - 1));
                    }
                } else if (c < 0x20) {
                    throw new ParseException("字符串里不允许裸控制字符（0x" + Integer.toHexString(c) + "），位置 " + (pos - 1));
                } else {
                    sb.append(c);
                }
            }
        }

        private Object parseNumber() {
            int start = pos;
            if (peek() == '-' || peek() == '+') {
                pos++;
            }
            boolean digits = false;
            while (!atEnd() && isDigit(text.charAt(pos))) {
                pos++;
                digits = true;
            }
            boolean decimal = false;
            if (!atEnd() && text.charAt(pos) == '.') {
                decimal = true;
                pos++;
                while (!atEnd() && isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            if (!atEnd() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
                decimal = true;
                pos++;
                if (!atEnd() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (!atEnd() && isDigit(text.charAt(pos))) {
                    pos++;
                }
                if (expStart == pos) {
                    throw new ParseException("指数部分缺少数字，位置 " + pos);
                }
            }
            if (!digits) {
                throw new ParseException("非法的 JSON 值，位置 " + start);
            }
            String raw = text.substring(start, pos);
            if (decimal) {
                double d;
                try {
                    d = Double.parseDouble(raw);
                } catch (NumberFormatException e) {
                    throw new ParseException("非法的数字: " + raw);
                }
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new ParseException("数字越界: " + raw);
                }
                return d;
            }
            // 整数写法（没有 '.' / 'e'）必须是 long 能表示的值：
            // 早先的实现在溢出时退化成 Double，会让 99999999999999999999 静默变成 1.0E20。
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException e) {
                throw new ParseException("整数越界（超出 long 范围）: " + raw);
            }
        }

        private Object parseLiteral(String literal, Object value) {
            if (!text.startsWith(literal, pos)) {
                throw new ParseException("非法的 JSON 字面量，位置 " + pos);
            }
            pos += literal.length();
            return value;
        }

        private char peek() {
            if (atEnd()) {
                throw new ParseException("JSON 意外结束，位置 " + pos);
            }
            return text.charAt(pos);
        }

        private void expect(char expected) {
            if (atEnd() || text.charAt(pos) != expected) {
                throw new ParseException("期望 '" + expected + "'，位置 " + pos);
            }
            pos++;
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }
    }
}
