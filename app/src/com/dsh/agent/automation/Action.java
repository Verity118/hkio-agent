package com.dsh.agent.automation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 模型要执行的一个动作。
 *
 * <p>枚举在 INTERFACE 契约基础上扩展了 {@link Kind#ASK_USER} 和 {@link Kind#FINISH}：
 * GUI Agent 循环需要「向用户提问」和「宣告任务结束」两个非界面动作。</p>
 */
public class Action {

    public enum Kind {
        CLICK, LONG_CLICK, SWIPE, TAP_XY, TYPE, KEY, LAUNCH_APP, KILL_APP,
        OPEN_URL, WAIT, WAIT_TEXT, SCREENSHOT, DUMP_UI, SCROLL,
        BACK, HOME, RECENTS, NOTIFICATIONS, SHELL, SET_TEXT,
        READ_CLIPBOARD, WRITE_CLIPBOARD,
        /** 扩展：向用户提问（执行器只返回「需要用户回答」，实际弹窗由 UI 层决定）。 */
        ASK_USER,
        /** 扩展：任务结束（成功或失败，由 args.success / args.message 决定）。 */
        FINISH,
        UNKNOWN
    }

    public Kind kind = Kind.UNKNOWN;
    public Map<String, Object> args = new LinkedHashMap<>();
    /** 模型原始返回（tool call 的 arguments 原文或整段 JSON），用于日志与回放。 */
    public String raw = "";

    public Action() {}

    public Action(Kind k) {
        this.kind = k == null ? Kind.UNKNOWN : k;
    }

    public Action(Kind k, Map<String, Object> a) {
        this.kind = k == null ? Kind.UNKNOWN : k;
        if (a != null) this.args = a;
    }

    // ---------------------------------------------------------------- 参数访问

    public String str(String key, String def) {
        Object v = args == null ? null : args.get(key);
        if (v == null) return def;
        if (v instanceof String) return (String) v;
        if (v instanceof Number) return numText((Number) v);
        return String.valueOf(v);
    }

    public int i(String key, int def) {
        Object v = args == null ? null : args.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try {
                return (int) Double.parseDouble(((String) v).trim());
            } catch (Throwable ignored) {}
        }
        return def;
    }

    public boolean b(String key, boolean def) {
        Object v = args == null ? null : args.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) {
            String s = ((String) v).trim().toLowerCase(Locale.US);
            if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) return true;
            if ("false".equals(s) || "0".equals(s) || "no".equals(s)) return false;
        }
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        return def;
    }

    private static String numText(Number n) {
        double d = n.doubleValue();
        if (d == Math.rint(d) && !Double.isInfinite(d)) return String.valueOf((long) d);
        return String.valueOf(d);
    }

    // ---------------------------------------------------------------- 解析

    /**
     * 从 JSON 对象解析：{@code {"action":"tap","x":100,"y":200}}。
     *
     * <p>兼容的键名：动作名 {@code action / tool / name / type / kind}；
     * 参数可以平铺在同一层，也可以放在 {@code args / arguments / params / input} 子对象里。</p>
     */
    public static Action fromJson(Map<String, Object> m) {
        Action a = new Action();
        if (m == null) return a;
        a.raw = safeWrite(m);

        String name = firstString(m, "action", "tool", "name", "type", "kind", "op", "tool_name");
        Map<String, Object> inner = firstMap(m, "args", "arguments", "params", "input", "parameters", "payload");

        // 模型有时把参数整体塞进字符串化的 "args"
        Object rawArgs = m.get("args");
        if (inner == null && rawArgs instanceof String && ((String) rawArgs).trim().startsWith("{")) {
            inner = tryParseObj((String) rawArgs);
        }

        Map<String, Object> merged = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : m.entrySet()) {
            String k = e.getKey();
            if ("action".equals(k) || "tool".equals(k) || "name".equals(k) || "type".equals(k)
                    || "kind".equals(k) || "op".equals(k) || "tool_name".equals(k)
                    || "args".equals(k) || "arguments".equals(k) || "params".equals(k)
                    || "input".equals(k) || "parameters".equals(k) || "payload".equals(k)) {
                continue;
            }
            merged.put(k, e.getValue());
        }
        if (inner != null) merged.putAll(inner);
        a.args = merged;

        a.kind = parseKind(name);
        // 动作名缺失时从参数推断，避免整步作废
        if (a.kind == Kind.UNKNOWN) a.kind = inferKind(merged);
        return a;
    }

    /** 契约里的别名，语义同 {@link #fromJson(Map)}。 */
    public static Action parse(Map<String, Object> m) {
        return fromJson(m);
    }

    /** 宽松解析动作名：容忍大小写、空格、横线、常见别名。 */
    public static Kind parseKind(String name) {
        if (name == null) return Kind.UNKNOWN;
        String s = name.trim().toUpperCase(Locale.US).replace('-', '_').replace(' ', '_');
        if (s.length() == 0) return Kind.UNKNOWN;
        Kind direct = byName(s);
        if (direct != null) return direct;
        // 常见同义词。注意顺序：press_key 要在 press(点击) 之前判断
        if (s.contains("KEY") || s.contains("BUTTON") || s.equals("PRESS_BACK")
                || s.equals("PRESS_HOME") || s.equals("PRESS_ENTER")) {
            return Kind.KEY;
        }
        if (s.contains("TAP") || s.contains("CLICK") || s.contains("PRESS")) {
            if (s.contains("LONG")) return Kind.LONG_CLICK;
            if (s.contains("XY") || s.contains("COORD")) return Kind.TAP_XY;
            return Kind.CLICK;
        }
        if (s.contains("SWIPE") || s.contains("DRAG")) return Kind.SWIPE;
        if (s.contains("SCROLL") || s.contains("FLING")) return Kind.SCROLL;
        if (s.contains("DUMP") || s.contains("SCREENSHOT_SCREEN") || s.contains("READ_SCREEN")) return Kind.DUMP_UI;
        if (s.contains("TEXT") && (s.contains("TYPE") || s.contains("INPUT") || s.contains("ENTER"))) return Kind.TYPE;
        if (s.contains("SET_TEXT") || s.equals("SETTEXT")) return Kind.SET_TEXT;
        if (s.contains("LAUNCH") || s.equals("OPEN_APP") || s.equals("START_APP")) return Kind.LAUNCH_APP;
        if (s.contains("KILL") || s.contains("FORCE_STOP") || s.contains("STOP_APP")) return Kind.KILL_APP;
        if (s.contains("URL") || s.contains("BROWSE")) return Kind.OPEN_URL;
        if (s.contains("WAIT_TEXT") || s.contains("WAIT_FOR_TEXT")) return Kind.WAIT_TEXT;
        if (s.contains("WAIT") || s.contains("SLEEP")) return Kind.WAIT;
        if (s.contains("SCREENSHOT") || s.contains("CAPTURE")) return Kind.SCREENSHOT;
        if (s.contains("NOTIFICATION")) return Kind.NOTIFICATIONS;
        if (s.contains("CLIPBOARD") || s.contains("PASTE")) {
            return s.contains("WRITE") || s.contains("SET") || s.contains("COPY") ? Kind.WRITE_CLIPBOARD : Kind.READ_CLIPBOARD;
        }
        if (s.equals("BACK") || s.contains("GO_BACK")) return Kind.BACK;
        if (s.equals("HOME")) return Kind.HOME;
        if (s.contains("RECENT")) return Kind.RECENTS;
        if (s.contains("SHELL") || s.contains("EXEC") || s.contains("RUN_COMMAND")) return Kind.SHELL;
        if (s.contains("ASK")) return Kind.ASK_USER;
        if (s.contains("FINISH") || s.contains("DONE") || s.contains("COMPLETE")) return Kind.FINISH;
        return Kind.UNKNOWN;
    }

    private static Kind byName(String s) {
        for (Kind k : Kind.values()) {
            if (k.name().equals(s)) return k;
        }
        return null;
    }

    /** 没有动作名时，按参数形状猜一个。 */
    private static Kind inferKind(Map<String, Object> m) {
        if (m == null) return Kind.UNKNOWN;
        if (m.containsKey("index")) return Kind.CLICK;
        if (m.containsKey("x") && m.containsKey("y")) {
            return m.containsKey("text") || m.containsKey("to_x") || m.containsKey("x2") ? Kind.SWIPE : Kind.TAP_XY;
        }
        if (m.containsKey("text")) return Kind.TYPE;
        if (m.containsKey("key")) return Kind.KEY;
        if (m.containsKey("command") || m.containsKey("cmd")) return Kind.SHELL;
        if (m.containsKey("url")) return Kind.OPEN_URL;
        if (m.containsKey("package") || m.containsKey("pkg")) return Kind.LAUNCH_APP;
        if (m.containsKey("direction")) return Kind.SCROLL;
        if (m.containsKey("message") || m.containsKey("question")) return Kind.ASK_USER;
        if (m.containsKey("path")) return Kind.SCREENSHOT;
        return Kind.UNKNOWN;
    }

    private static String firstString(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v instanceof String && ((String) v).trim().length() > 0) return ((String) v).trim();
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstMap(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v instanceof Map) return (Map<String, Object>) v;
            if (v instanceof String) {
                Map<String, Object> parsed = tryParseObj((String) v);
                if (parsed != null) return parsed;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> tryParseObj(String s) {
        try {
            Object o = com.dsh.agent.core.Json.parse(s);
            if (o instanceof Map) return (Map<String, Object>) o;
        } catch (Throwable ignored) {}
        return null;
    }

    private static String safeWrite(Object o) {
        try {
            return com.dsh.agent.core.Json.write(o);
        } catch (Throwable t) {
            return String.valueOf(o);
        }
    }

    // ---------------------------------------------------------------- 描述

    /** 给 UI 展示的中文一句话描述。 */
    public String describe() {
        switch (kind) {
            case CLICK: {
                int idx = i("index", -1);
                String t = str("text", str("target", ""));
                if (t.length() > 0) return "点击「" + t + "」";
                if (idx >= 0) return "点击第 " + idx + " 个元素";
                if (args.containsKey("x") && args.containsKey("y")) {
                    return "点击坐标 (" + i("x", 0) + "," + i("y", 0) + ")";
                }
                return "点击";
            }
            case LONG_CLICK: {
                int idx = i("index", -1);
                String t = str("text", str("target", ""));
                if (t.length() > 0) return "长按「" + t + "」";
                if (idx >= 0) return "长按第 " + idx + " 个元素";
                if (args.containsKey("x")) return "长按 (" + i("x", 0) + "," + i("y", 0) + ")";
                return "长按";
            }
            case TAP_XY:
                return "点击坐标 (" + i("x", 0) + "," + i("y", 0) + ")";
            case SWIPE:
                return "滑动 (" + i("x", 0) + "," + i("y", 0) + ") → (" + i("x2", i("to_x", 0)) + "," + i("y2", i("to_y", 0)) + ")"
                        + (args.containsKey("ms") ? "，" + i("ms", 300) + "ms" : "");
            case SCROLL: {
                String d = str("direction", str("dir", "down"));
                String extra = args.containsKey("signal") ? "，脉冲式" : "";
                return "滚动" + dirCn(d) + (extra.length() == 0 ? "" : "（" + extra.substring(1) + "）");
            }
            case TYPE: {
                String t = str("text", "");
                return "输入文本：" + Cmd.truncate(t, 40);
            }
            case SET_TEXT: {
                String t = str("text", "");
                int idx = i("index", -1);
                return (idx >= 0 ? "给第 " + idx + " 个输入框输入：" : "设置文本：") + Cmd.truncate(t, 40);
            }
            case KEY:
                return "按键：" + keyCn(str("key", str("code", "")));
            case LAUNCH_APP: {
                String pkg = str("package", str("pkg", ""));
                String act = str("activity", "");
                return "打开应用 " + pkg + (act.length() > 0 ? "/" + act : "");
            }
            case KILL_APP:
                return "强制停止 " + str("package", str("pkg", ""));
            case OPEN_URL:
                return "打开链接 " + Cmd.truncate(str("url", ""), 60);
            case WAIT:
                return "等待 " + i("ms", 1000) + "ms";
            case WAIT_TEXT:
                return "等待文字出现：" + Cmd.truncate(str("text", str("target", "")), 30);
            case SCREENSHOT:
                return "截图" + (str("path", "").length() > 0 ? " → " + str("path", "") : "");
            case DUMP_UI:
                return "读取屏幕结构";
            case BACK:
                return "返回键";
            case HOME:
                return "回到桌面";
            case RECENTS:
                return "打开最近任务";
            case NOTIFICATIONS:
                return "下拉通知栏";
            case SHELL:
                return "执行命令：" + Cmd.truncate(str("command", str("cmd", "")), 60);
            case READ_CLIPBOARD:
                return "读取剪贴板";
            case WRITE_CLIPBOARD:
                return "写入剪贴板：" + Cmd.truncate(str("text", ""), 30);
            case ASK_USER:
                return "询问用户：" + Cmd.truncate(str("message", str("question", str("text", ""))), 60);
            case FINISH:
                return (b("success", true) ? "完成任务" : "结束任务（失败）")
                        + (str("message", "").length() > 0 ? "：" + Cmd.truncate(str("message", ""), 60) : "");
            default:
                return "未知动作" + (raw.length() > 0 ? "：" + Cmd.truncate(raw, 40) : "");
        }
    }

    private static String dirCn(String d) {
        String s = d == null ? "" : d.toLowerCase(Locale.US);
        if (s.startsWith("up")) return "向上";
        if (s.startsWith("down")) return "向下";
        if (s.startsWith("left")) return "向左";
        if (s.startsWith("right")) return "向右";
        if (s.startsWith("top")) return "到顶部";
        if (s.startsWith("bottom")) return "到底部";
        return "（" + d + "）";
    }

    private static String keyCn(String k) {
        String s = k == null ? "" : k.toLowerCase(Locale.US);
        if (s.equals("back")) return "返回";
        if (s.equals("home")) return "桌面";
        if (s.equals("recents") || s.equals("app_switch")) return "最近任务";
        if (s.equals("enter")) return "回车";
        if (s.equals("delete") || s.equals("del")) return "删除";
        if (s.equals("tab")) return "Tab";
        if (s.equals("escape") || s.equals("esc")) return "Esc";
        if (s.equals("volume_up")) return "音量+";
        if (s.equals("volume_down")) return "音量-";
        if (s.equals("power")) return "电源";
        if (s.equals("notifications")) return "通知栏";
        return k == null ? "" : k;
    }

    @Override
    public String toString() {
        return kind + " " + (args == null ? "{}" : args.toString());
    }

    // ---------------------------------------------------------------- 工具

    /** 参数的浅拷贝（执行器里改参数不影响原对象）。 */
    public Map<String, Object> copyArgs() {
        Map<String, Object> m = new LinkedHashMap<>();
        if (args != null) m.putAll(args);
        return m;
    }

    /** 便于拼接 UI 列表：动作名 + 描述。 */
    public String title() {
        return kind.name() + " · " + describe();
    }

    public static List<String> describeAll(List<Action> list) {
        List<String> out = new ArrayList<>();
        if (list == null) return out;
        for (Action a : list) {
            if (a != null) out.add(a.describe());
        }
        return out;
    }
}
