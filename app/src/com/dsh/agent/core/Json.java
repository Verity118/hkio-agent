package com.dsh.agent.core;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 零依赖的 JSON 解析 / 序列化工具（本项目的唯一 JSON 实现）。
 *
 * <p>对外契约见 INTERFACE.md 的 {@code core/Json.java}：</p>
 * <ul>
 *   <li>值类型：null / Boolean / Number(Long 或 Double) / String /
 *       List&lt;Object&gt;(ArrayList) / Map&lt;String,Object&gt;(LinkedHashMap，保留顺序)</li>
 *   <li>parse 错误统一抛 {@link JsonException}，消息里带行、列与偏移</li>
 *   <li>write 紧凑输出、writePretty 两空格缩进；整数值的 Double 不输出 ".0"</li>
 * </ul>
 *
 * <p>纯 Java 8 语法，不依赖 org.json / Gson。</p>
 */
public final class Json {

    private Json() {}

    /** JSON 层面的一切失败（语法错误、类型强转失败、无法序列化的值）。 */
    public static final class JsonException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public JsonException(String m) {
            super(m);
        }
    }

    /** 最大嵌套层数，避免恶意/异常输入把栈打爆。 */
    private static final int MAX_DEPTH = 512;

    // ==================================================================
    // 解析
    // ==================================================================

    /**
     * 解析一段 JSON 文本。
     *
     * @param s JSON 文本（允许首尾空白、允许 BOM）
     * @return null / Boolean / Number(Long 或 Double) / String / List&lt;Object&gt; / Map&lt;String,Object&gt;
     * @throws JsonException 语法错误，消息里带位置
     */
    public static Object parse(String s) {
        if (s == null) throw new JsonException("Json.parse: 输入为 null");
        Parser p = new Parser(s);
        return p.parseDocument();
    }

    /** 递归下降解析器。一次实例只解析一个文档。 */
    private static final class Parser {

        private final String src;
        private final int len;
        private int pos;
        private int depth;

        Parser(String s) {
            this.src = s;
            this.len = s.length();
            this.pos = 0;
            if (len > 0 && s.charAt(0) == '\uFEFF') pos = 1; // 容忍 UTF-8 BOM
        }

        Object parseDocument() {
            skipWs();
            Object v = parseValue();
            skipWs();
            if (pos < len) {
                throw posErr("文档已结束，但后面还有多余字符 '" + printable(src.charAt(pos)) + "'");
            }
            return v;
        }

        private Object parseValue() {
            if (pos >= len) throw posErr("意外结束：期望一个 JSON 值");
            char c = src.charAt(pos);
            switch (c) {
                case '{':
                    return parseObject();
                case '[':
                    return parseArray();
                case '"':
                    return parseString();
                case 't':
                    return parseKeyword("true", Boolean.TRUE);
                case 'f':
                    return parseKeyword("false", Boolean.FALSE);
                case 'n':
                    return parseKeyword("null", null);
                default:
                    return parseNumber();
            }
        }

        private Map<String, Object> parseObject() {
            enter();
            pos++; // '{'
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            skipWs();
            if (pos < len && src.charAt(pos) == '}') {
                pos++;
                exit();
                return m;
            }
            while (true) {
                skipWs();
                if (pos >= len) throw posErr("对象未闭合：期望以 '\"' 开头的键名");
                char c = src.charAt(pos);
                if (c != '"') {
                    throw posErr("对象的键名必须是字符串，实际读到 '" + printable(c) + "'");
                }
                String key = parseString();
                skipWs();
                if (pos >= len || src.charAt(pos) != ':') {
                    throw posErr("键名 \"" + key + "\" 之后缺少 ':'");
                }
                pos++;
                skipWs();
                Object val = parseValue();
                m.put(key, val);
                skipWs();
                if (pos >= len) throw posErr("对象未闭合：期望 ',' 或 '}'");
                char d = src.charAt(pos);
                if (d == ',') {
                    pos++;
                    continue;
                }
                if (d == '}') {
                    pos++;
                    exit();
                    return m;
                }
                throw posErr("对象中期望 ',' 或 '}'，实际读到 '" + printable(d) + "'");
            }
        }

        private List<Object> parseArray() {
            enter();
            pos++; // '['
            ArrayList<Object> a = new ArrayList<Object>();
            skipWs();
            if (pos < len && src.charAt(pos) == ']') {
                pos++;
                exit();
                return a;
            }
            while (true) {
                skipWs();
                a.add(parseValue());
                skipWs();
                if (pos >= len) throw posErr("数组未闭合：期望 ',' 或 ']'");
                char d = src.charAt(pos);
                if (d == ',') {
                    pos++;
                    continue;
                }
                if (d == ']') {
                    pos++;
                    exit();
                    return a;
                }
                throw posErr("数组中期望 ',' 或 ']'，实际读到 '" + printable(d) + "'");
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = null;
            int start = pos;
            while (true) {
                if (pos >= len) throw posErr("字符串未闭合：缺少结束的 '\"'");
                char c = src.charAt(pos);
                if (c == '"') {
                    String out;
                    if (sb == null) {
                        out = src.substring(start, pos);
                    } else {
                        sb.append(src, start, pos);
                        out = sb.toString();
                    }
                    pos++;
                    return out;
                }
                if (c == '\\') {
                    if (sb == null) sb = new StringBuilder();
                    sb.append(src, start, pos);
                    pos++;
                    sb.append(readEscape());
                    start = pos;
                    continue;
                }
                if (c < 0x20) {
                    throw posErr("字符串里出现未转义的控制字符 U+" + hex4(c));
                }
                pos++;
            }
        }

        /** 已消费反斜杠，返回转义后的实际内容。 */
        private String readEscape() {
            if (pos >= len) throw posErr("转义序列不完整");
            char e = src.charAt(pos++);
            switch (e) {
                case '"':
                    return "\"";
                case '\\':
                    return "\\";
                case '/':
                    return "/";
                case 'b':
                    return "\b";
                case 'f':
                    return "\f";
                case 'n':
                    return "\n";
                case 'r':
                    return "\r";
                case 't':
                    return "\t";
                case 'u': {
                    if (pos + 4 > len) throw posErr("\\u 转义需要 4 位十六进制数字");
                    int v = 0;
                    for (int k = 0; k < 4; k++) {
                        int d = hexVal(src.charAt(pos + k));
                        if (d < 0) {
                            throw posErr("\\u 转义里出现非法十六进制字符 '" + printable(src.charAt(pos + k)) + "'");
                        }
                        v = (v << 4) | d;
                    }
                    pos += 4;
                    return String.valueOf((char) v);
                }
                default:
                    throw posErr("非法转义字符 '\\" + printable(e) + "'");
            }
        }

        private Object parseKeyword(String word, Object value) {
            if (pos + word.length() > len || !src.startsWith(word, pos)) {
                String got = pos + word.length() <= len
                        ? src.substring(pos, pos + word.length())
                        : src.substring(pos);
                throw posErr("非法字面量 '" + got + "'，期望 '" + word + "'");
            }
            pos += word.length();
            return value;
        }

        private Object parseNumber() {
            int start = pos;
            if (pos < len && src.charAt(pos) == '-') pos++;
            if (pos >= len) throw posErr("数字不完整：只读到一个 '-'");
            char c = src.charAt(pos);
            if (c == '0') {
                pos++;
            } else if (isDigit(c)) {
                while (pos < len && isDigit(src.charAt(pos))) pos++;
            } else {
                throw posErr("非法字符 '" + printable(c) + "'：期望一个 JSON 值");
            }
            boolean frac = false;
            boolean exp = false;
            if (pos < len && src.charAt(pos) == '.') {
                frac = true;
                pos++;
                if (pos >= len || !isDigit(src.charAt(pos))) throw posErr("小数点后缺少数字");
                while (pos < len && isDigit(src.charAt(pos))) pos++;
            }
            if (pos < len && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                exp = true;
                pos++;
                if (pos < len && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) pos++;
                if (pos >= len || !isDigit(src.charAt(pos))) throw posErr("指数部分缺少数字");
                while (pos < len && isDigit(src.charAt(pos))) pos++;
            }
            String t = src.substring(start, pos);
            if (!frac && !exp) {
                try {
                    return Long.valueOf(Long.parseLong(t));
                } catch (NumberFormatException ignore) {
                    // 超长整数（超过 long 范围）退回 Double
                }
            }
            try {
                return Double.valueOf(Double.parseDouble(t));
            } catch (NumberFormatException e) {
                throw posErr("无法解析的数字 '" + t + "'");
            }
        }

        private void skipWs() {
            while (pos < len) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        private void enter() {
            depth++;
            if (depth > MAX_DEPTH) {
                throw posErr("嵌套层数超过上限 " + MAX_DEPTH);
            }
        }

        private void exit() {
            depth--;
        }

        private JsonException posErr(String msg) {
            return new JsonException("Json: " + msg + "（" + where() + "）");
        }

        private String where() {
            int line = 1;
            int col = 1;
            int end = Math.min(pos, len);
            for (int k = 0; k < end; k++) {
                if (src.charAt(k) == '\n') {
                    line++;
                    col = 1;
                } else {
                    col++;
                }
            }
            return "第 " + line + " 行第 " + col + " 列，偏移 " + pos;
        }
    }

    // ==================================================================
    // 序列化
    // ==================================================================

    /** 序列化为紧凑 JSON。 */
    public static String write(Object o) {
        StringBuilder sb = new StringBuilder(64);
        writeValue(sb, o, -1, 0, 0);
        return sb.toString();
    }

    /** 序列化为缩进 2 空格的易读 JSON。 */
    public static String writePretty(Object o) {
        StringBuilder sb = new StringBuilder(128);
        writeValue(sb, o, 2, 0, 0);
        return sb.toString();
    }

    /**
     * @param indent 每层缩进空格数；小于 0 表示紧凑模式
     * @param level  当前层级
     * @param depth  容器嵌套深度（防环 / 防爆栈）
     */
    private static void writeValue(StringBuilder sb, Object o, int indent, int level, int depth) {
        if (o == null) {
            sb.append("null");
            return;
        }
        if (o instanceof String || o instanceof CharSequence || o instanceof Character) {
            writeString(sb, o.toString());
            return;
        }
        if (o instanceof Boolean) {
            sb.append(((Boolean) o).booleanValue() ? "true" : "false");
            return;
        }
        if (o instanceof Number) {
            writeNumber(sb, (Number) o);
            return;
        }
        if (depth > MAX_DEPTH) {
            throw new JsonException("Json.write: 嵌套层数超过上限 " + MAX_DEPTH + "（可能存在循环引用）");
        }
        if (o instanceof Map) {
            writeMap(sb, (Map<?, ?>) o, indent, level, depth);
            return;
        }
        if (o instanceof Collection) {
            writeCollection(sb, (Collection<?>) o, indent, level, depth);
            return;
        }
        if (o.getClass().isArray()) {
            writeArrayObject(sb, o, indent, level, depth);
            return;
        }
        throw new JsonException("Json.write: 无法序列化的类型 " + o.getClass().getName());
    }

    private static void writeMap(StringBuilder sb, Map<?, ?> m, int indent, int level, int depth) {
        if (m.isEmpty()) {
            sb.append("{}");
            return;
        }
        sb.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> e : m.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            if (indent >= 0) newLine(sb, indent, level + 1);
            writeString(sb, keyString(e.getKey()));
            sb.append(':');
            if (indent >= 0) sb.append(' ');
            writeValue(sb, e.getValue(), indent, level + 1, depth + 1);
        }
        if (indent >= 0) newLine(sb, indent, level);
        sb.append('}');
    }

    private static void writeCollection(StringBuilder sb, Collection<?> c, int indent, int level, int depth) {
        if (c.isEmpty()) {
            sb.append("[]");
            return;
        }
        sb.append('[');
        boolean first = true;
        for (Object v : c) {
            if (!first) sb.append(',');
            first = false;
            if (indent >= 0) newLine(sb, indent, level + 1);
            writeValue(sb, v, indent, level + 1, depth + 1);
        }
        if (indent >= 0) newLine(sb, indent, level);
        sb.append(']');
    }

    private static void writeArrayObject(StringBuilder sb, Object arr, int indent, int level, int depth) {
        int n = Array.getLength(arr);
        if (n == 0) {
            sb.append("[]");
            return;
        }
        sb.append('[');
        for (int k = 0; k < n; k++) {
            if (k > 0) sb.append(',');
            if (indent >= 0) newLine(sb, indent, level + 1);
            writeValue(sb, Array.get(arr, k), indent, level + 1, depth + 1);
        }
        if (indent >= 0) newLine(sb, indent, level);
        sb.append(']');
    }

    private static void newLine(StringBuilder sb, int indent, int level) {
        sb.append('\n');
        int spaces = indent * level;
        for (int k = 0; k < spaces; k++) sb.append(' ');
    }

    private static void writeNumber(StringBuilder sb, Number n) {
        if (n instanceof Integer || n instanceof Long || n instanceof Short || n instanceof Byte) {
            sb.append(n.toString());
            return;
        }
        if (n instanceof Double) {
            writeDouble(sb, ((Double) n).doubleValue());
            return;
        }
        if (n instanceof Float) {
            writeFloat(sb, ((Float) n).floatValue());
            return;
        }
        if (n instanceof java.math.BigDecimal || n instanceof java.math.BigInteger) {
            sb.append(n.toString());
            return;
        }
        writeDouble(sb, n.doubleValue());
    }

    private static void writeDouble(StringBuilder sb, double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            throw new JsonException("Json.write: NaN / Infinity 不是合法的 JSON 数字");
        }
        // 整数值不要写成 "1.0"：在 long 安全范围内直接输出整数
        if (d == Math.rint(d) && Math.abs(d) < 1.0E15) {
            sb.append(Long.toString((long) d));
            return;
        }
        // 超出 long 安全范围的整数值（如 1e20）：保留指数形式，但去掉尾部的 ".0"
        String t = Double.toString(d);
        sb.append(d == Math.rint(d) ? stripDotZero(t) : t);
    }

    private static void writeFloat(StringBuilder sb, float f) {
        if (Float.isNaN(f) || Float.isInfinite(f)) {
            throw new JsonException("Json.write: NaN / Infinity 不是合法的 JSON 数字");
        }
        if (f == (float) Math.rint(f) && Math.abs(f) < 1.0E7f) {
            sb.append(Long.toString((long) f));
            return;
        }
        String t = Float.toString(f);
        sb.append(f == (float) Math.rint(f) ? stripDotZero(t) : t);
    }

    /** "1.0E20" -> "1E20"，"42.0" -> "42"，"1.0E-10" -> "1E-10"。 */
    private static String stripDotZero(String s) {
        int e = s.indexOf('E');
        if (e < 0) e = s.indexOf('e');
        String mant = e < 0 ? s : s.substring(0, e);
        String rest = e < 0 ? "" : s.substring(e);
        if (mant.length() >= 2 && mant.charAt(mant.length() - 2) == '.'
                && mant.charAt(mant.length() - 1) == '0') {
            mant = mant.substring(0, mant.length() - 2);
        }
        return mant + rest;
    }

    /** 按 JSON 规范转义字符串：控制字符走 \\uXXXX，代理对原样保留，孤立代理转义。 */
    private static void writeString(StringBuilder sb, String s) {
        if (s == null) {
            sb.append("null");
            return;
        }
        sb.append('"');
        int n = s.length();
        for (int k = 0; k < n; k++) {
            char c = s.charAt(k);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        escapeUnicode(sb, c);
                    } else if (Character.isHighSurrogate(c)) {
                        if (k + 1 < n && Character.isLowSurrogate(s.charAt(k + 1))) {
                            sb.append(c);
                            sb.append(s.charAt(k + 1));
                            k++;
                        } else {
                            escapeUnicode(sb, c); // 孤立高位代理：转义，保证输出是合法 JSON
                        }
                    } else if (Character.isLowSurrogate(c)) {
                        escapeUnicode(sb, c); // 孤立低位代理
                    } else if (c == '\u2028' || c == '\u2029') {
                        // 合法 JSON，但会把 JS 字符串字面量截断，转义更安全
                        escapeUnicode(sb, c);
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
    }

    private static void escapeUnicode(StringBuilder sb, char c) {
        sb.append("\\u");
        sb.append(HEX[(c >> 12) & 0xF]);
        sb.append(HEX[(c >> 8) & 0xF]);
        sb.append(HEX[(c >> 4) & 0xF]);
        sb.append(HEX[c & 0xF]);
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    // ==================================================================
    // 取值辅助
    // ==================================================================

    /** 强转为 Map&lt;String,Object&gt;；null 视为空对象。失败抛 JsonException。 */
    public static Map<String, Object> obj(Object o) {
        if (o == null) return new LinkedHashMap<String, Object>();
        if (o instanceof Map) {
            Map<?, ?> src = (Map<?, ?>) o;
            boolean stringKeys = true;
            for (Object k : src.keySet()) {
                if (!(k instanceof String)) {
                    stringKeys = false;
                    break;
                }
            }
            if (stringKeys && src instanceof LinkedHashMap) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) src;
                return cast;
            }
            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> e : src.entrySet()) {
                out.put(keyString(e.getKey()), e.getValue());
            }
            return out;
        }
        throw new JsonException("Json.obj: 期望 JSON 对象，实际是 " + typeName(o));
    }

    /** 强转为 List&lt;Object&gt;；null 视为空数组。失败抛 JsonException。 */
    public static List<Object> arr(Object o) {
        if (o == null) return new ArrayList<Object>();
        if (o instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object> cast = (List<Object>) o;
            if (cast instanceof ArrayList) return cast;
            return new ArrayList<Object>(cast);
        }
        if (o.getClass().isArray()) {
            int n = Array.getLength(o);
            ArrayList<Object> out = new ArrayList<Object>(n);
            for (int k = 0; k < n; k++) out.add(Array.get(o, k));
            return out;
        }
        throw new JsonException("Json.arr: 期望 JSON 数组，实际是 " + typeName(o));
    }

    /** 取字符串；缺省或 null 返回 def。数字按 JSON 形状输出（2.0 -> "2"）。 */
    public static String str(Map<String, Object> m, String k, String def) {
        Object v = get(m, k);
        if (v == null) return def;
        if (v instanceof String) return (String) v;
        if (v instanceof Number) return write(v);
        if (v instanceof Boolean || v instanceof Character) return v.toString();
        return write(v); // 对象 / 数组 -> 紧凑 JSON 文本
    }

    /** 取整数；缺省、null、非数字转换失败时返回 def。 */
    public static int i(Map<String, Object> m, String k, int def) {
        Object v = get(m, k);
        if (v instanceof Number) {
            Number n = (Number) v;
            if (v instanceof Double || v instanceof Float) {
                double d = n.doubleValue();
                if (Double.isNaN(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) return def;
                return (int) d;
            }
            long lv = n.longValue();
            if (lv < Integer.MIN_VALUE || lv > Integer.MAX_VALUE) return def;
            return (int) lv;
        }
        if (v instanceof Boolean) return ((Boolean) v).booleanValue() ? 1 : 0;
        String s = scalarText(v);
        if (s == null) return def;
        s = s.trim();
        if (s.isEmpty()) return def;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            try {
                double d = Double.parseDouble(s);
                if (Double.isNaN(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) return def;
                return (int) d;
            } catch (NumberFormatException e2) {
                return def;
            }
        }
    }

    /** 取 long；规则同 {@link #i}。 */
    public static long l(Map<String, Object> m, String k, long def) {
        Object v = get(m, k);
        if (v instanceof Number) {
            Number n = (Number) v;
            if (v instanceof Double || v instanceof Float) {
                double d = n.doubleValue();
                if (Double.isNaN(d) || d < Long.MIN_VALUE || d > Long.MAX_VALUE) return def;
                return (long) d;
            }
            return n.longValue();
        }
        if (v instanceof Boolean) return ((Boolean) v).booleanValue() ? 1L : 0L;
        String s = scalarText(v);
        if (s == null) return def;
        s = s.trim();
        if (s.isEmpty()) return def;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            try {
                double d = Double.parseDouble(s);
                if (Double.isNaN(d) || d < Long.MIN_VALUE || d > Long.MAX_VALUE) return def;
                return (long) d;
            } catch (NumberFormatException e2) {
                return def;
            }
        }
    }

    /** 取布尔；接受 true/false、"true"/"false"、"1"/"0"、非零数字。 */
    public static boolean b(Map<String, Object> m, String k, boolean def) {
        Object v = get(m, k);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof Number) return ((Number) v).doubleValue() != 0.0;
        String s = scalarText(v);
        if (s == null) return def;
        s = s.trim();
        if (s.isEmpty()) return def;
        if (s.equalsIgnoreCase("true") || s.equals("1")
                || s.equalsIgnoreCase("yes") || s.equalsIgnoreCase("on")) {
            return true;
        }
        if (s.equalsIgnoreCase("false") || s.equals("0")
                || s.equalsIgnoreCase("no") || s.equalsIgnoreCase("off")) {
            return false;
        }
        return def;
    }

    // ==================================================================
    // 内部小工具
    // ==================================================================

    private static Object get(Map<String, Object> m, String k) {
        if (m == null || k == null) return null;
        return m.get(k);
    }

    /** 仅标量能转成文本；对象 / 数组返回 null（避免把 JSON 文本当数字解析）。 */
    private static String scalarText(Object v) {
        if (v instanceof String) return (String) v;
        if (v instanceof Number) return v.toString();
        if (v instanceof Character) return v.toString();
        return null;
    }

    private static String keyString(Object k) {
        if (k == null) return "null";
        if (k instanceof String) return (String) k;
        return String.valueOf(k);
    }

    private static String typeName(Object o) {
        if (o == null) return "null";
        if (o instanceof Map) return "Map";
        if (o instanceof List) return "List";
        if (o instanceof String) return "String";
        if (o instanceof Boolean) return "Boolean";
        if (o instanceof Number) return "Number";
        return o.getClass().getName();
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static int hexVal(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static String hex4(char c) {
        return ""
                + HEX[(c >> 12) & 0xF]
                + HEX[(c >> 8) & 0xF]
                + HEX[(c >> 4) & 0xF]
                + HEX[c & 0xF];
    }

    /** 把字符渲染成适合放进错误信息的样子。 */
    private static String printable(char c) {
        if (c < 0x20 || c == 0x7F) return "\\u" + hex4(c);
        return String.valueOf(c);
    }
}
