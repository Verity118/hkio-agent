package com.dsh.agent.automation;

import com.dsh.agent.core.Log;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 界面上的一个节点（uiautomator dump / dumpsys 回退产生的屏幕元素）。
 *
 * <p>字段与 INTERFACE.md 契约一致，额外提供 x1/y1/x2/y2 方便点击；
 * index 在 {@link #flatten(List)} 与 {@link ScreenReader#find(List, int)} 中保持一致（深度优先，从 0 开始）。</p>
 */
public class UiNode {

    public int index = -1;
    public String text = "";
    public String desc = "";
    public String viewId = "";
    public String cls = "";
    public String pkg = "";
    /** 原始 bounds 字符串：[x1,y1][x2,y2] */
    public String bounds = "";
    public boolean clickable;
    public boolean editable;
    public boolean scrollable;
    public boolean enabled = true;
    public boolean checked;
    public boolean focused;
    public boolean selected;
    public int depth;
    public List<UiNode> children = Collections.emptyList();

    /** 由 bounds 解析出来的矩形（像素），未解析到时全为 0 */
    public int x1, y1, x2, y2;

    /**
     * 是否为「合成节点」：dumpsys 回退路径没有真实控件，只有窗口/Activity 文本摘要。
     * 合成节点不能点击（坐标不可信），{@link InputController#tapNodeDetail(UiNode)} 会拒绝。
     */
    public boolean synthetic;

    public UiNode() {}

    // ---------------------------------------------------------------- 几何

    /** 中心点 x。解析不到 bounds 时返回 0（调用方需自己判断 valid()）。 */
    public int cx() {
        return x1 + (x2 - x1) / 2;
    }

    public int cy() {
        return y1 + (y2 - y1) / 2;
    }

    public int width() {
        return Math.max(0, x2 - x1);
    }

    public int height() {
        return Math.max(0, y2 - y1);
    }

    /** bounds 是否可用（有面积且中心点为正）。 */
    public boolean valid() {
        return x2 > x1 && y2 > y1 && cx() > 0 && cy() > 0;
    }

    // ---------------------------------------------------------------- 文本

    public boolean hasText() {
        return len(text) > 0 || len(desc) > 0;
    }

    /** 用于检索的合并文本：text + desc + viewId。 */
    public String label() {
        StringBuilder sb = new StringBuilder();
        if (len(text) > 0) sb.append(text);
        if (len(desc) > 0) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(desc);
        }
        return sb.toString();
    }

    private static int len(String s) {
        return s == null ? 0 : s.length();
    }

    /** 一行简短描述，给模型/日志看，形如：{@code 12 text=确定 desc=… id=com.x:id/ok clickable}。 */
    public String oneLine() {
        return buildLine(true);
    }

    private String buildLine(boolean withIndex) {
        StringBuilder sb = new StringBuilder(96);
        if (withIndex) sb.append(index >= 0 ? String.valueOf(index) : "?").append(' ');
        if (len(text) > 0) sb.append("text=").append(shortText(text)).append(' ');
        if (len(desc) > 0) sb.append("desc=").append(shortText(desc)).append(' ');
        if (len(viewId) > 0) sb.append("id=").append(viewId).append(' ');
        if (len(cls) > 0) sb.append("cls=").append(simpleClass(cls)).append(' ');
        // 状态标记
        if (clickable) sb.append("clickable ");
        if (editable) sb.append("editable ");
        if (scrollable) sb.append("scrollable ");
        if (checked) sb.append("checked ");
        if (selected) sb.append("selected ");
        if (focused) sb.append("focused ");
        if (!enabled) sb.append("disabled ");
        if (valid()) sb.append('(').append(cx()).append(',').append(cy()).append(')');
        return trimEnd(sb.toString());
    }

    private static String shortText(String s) {
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() <= 40 ? t : t.substring(0, 40) + "…";
    }

    private static String simpleClass(String c) {
        int i = c.lastIndexOf('.');
        return i >= 0 && i + 1 < c.length() ? c.substring(i + 1) : c;
    }

    private static String trimEnd(String s) {
        int e = s.length();
        while (e > 0 && s.charAt(e - 1) == ' ') e--;
        return s.substring(0, e);
    }

    @Override
    public String toString() {
        return oneLine();
    }

    // ---------------------------------------------------------------- 扁平化

    /**
     * 递归扁平化，每行一个节点，带 [index]；同时重排 index（深度优先，从 0 开始）。
     * 空列表返回 "(空)"。
     */
    public static String flatten(List<UiNode> nodes) {
        if (nodes == null || nodes.isEmpty()) return "(空)";
        StringBuilder sb = new StringBuilder(1024);
        int[] seq = new int[]{0};
        for (UiNode n : nodes) appendFlatten(n, sb, seq);
        return trimEnd(sb.toString());
    }

    private static void appendFlatten(UiNode n, StringBuilder sb, int[] seq) {
        if (n == null) return;
        n.index = seq[0]++;
        sb.append('[').append(n.index).append("] ");
        for (int i = 0; i < n.depth; i++) sb.append("  ");
        sb.append(n.oneLineNoIndex()).append('\n');
        if (n.children != null) {
            for (UiNode c : n.children) appendFlatten(c, sb, seq);
        }
    }

    /** 不带 index 前缀的一行（flatten 内部用，避免重复编号）。 */
    String oneLineNoIndex() {
        return buildLine(false);
    }

    /** 深度优先收集全部节点（含自身），index 会按遍历顺序重排。 */
    public static List<UiNode> collect(List<UiNode> roots) {
        List<UiNode> all = new ArrayList<>();
        int[] seq = new int[]{0};
        if (roots != null) {
            for (UiNode n : roots) collectInto(n, all, seq);
        }
        return all;
    }

    private static void collectInto(UiNode n, List<UiNode> out, int[] seq) {
        if (n == null) return;
        n.index = seq[0]++;
        out.add(n);
        if (n.children != null) {
            for (UiNode c : n.children) collectInto(c, out, seq);
        }
    }

    // ---------------------------------------------------------------- 解析

    /**
     * 解析 {@code uiautomator dump} 产生的 XML。
     *
     * <p>根节点是 {@code <hierarchy>}，通常只有一个 {@code <node>} 子节点代表整个窗口；
     * 这里返回 hierarchy 的顶层 node 列表。XML 残缺时会尽量返回已解析到的部分（不抛异常）。</p>
     */
    public static List<UiNode> parseDump(String xml) {
        List<UiNode> roots = new ArrayList<>();
        if (xml == null || xml.trim().length() == 0) return roots;
        String src = xml;
        int p = src.indexOf("<hierarchy");
        if (p > 0) src = src.substring(p);           // 去掉 dump 前的杂音
        int end = src.lastIndexOf('>');
        if (end >= 0 && end + 1 < src.length()) src = src.substring(0, end + 1);

        XmlPullParser parser;
        try {
            XmlPullParserFactory f = XmlPullParserFactory.newInstance();
            f.setNamespaceAware(false);
            parser = f.newPullParser();
            parser.setInput(new StringReader(src));
        } catch (Throwable t) {
            Log.e("UiNode", "创建 XmlPullParser 失败", t);
            return roots;
        }

        List<UiNode> stack = new ArrayList<>();
        try {
            int ev = parser.getEventType();
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    if ("node".equals(tag)) {
                        UiNode n = readNode(parser);
                        n.depth = stack.size();
                        if (stack.isEmpty()) {
                            roots.add(n);
                        } else {
                            UiNode parent = stack.get(stack.size() - 1);
                            if (parent.children.isEmpty()) {
                                parent.children = new ArrayList<>();
                            }
                            parent.children.add(n);
                        }
                        stack.add(n);
                    }
                } else if (ev == XmlPullParser.END_TAG) {
                    if ("node".equals(parser.getName()) && !stack.isEmpty()) {
                        stack.remove(stack.size() - 1);
                    }
                }
                ev = parser.next();
            }
        } catch (Throwable t) {
            // dump 被截断时常见：保留已解析部分
            Log.e("UiNode", "XML 解析中断（保留已解析节点 " + roots.size() + " 棵）", t);
        }
        int[] seq = new int[]{0};
        for (UiNode r : roots) reindex(r, seq);
        return roots;
    }

    private static void reindex(UiNode n, int[] seq) {
        if (n == null) return;
        n.index = seq[0]++;
        if (n.children != null) for (UiNode c : n.children) reindex(c, seq);
    }

    private static UiNode readNode(XmlPullParser p) {
        UiNode n = new UiNode();
        n.text = clean(attr(p, "text"));
        n.desc = clean(attr(p, "content-desc"));
        if (n.desc.length() == 0) n.desc = clean(attr(p, "content-description"));
        n.viewId = attr(p, "resource-id");
        n.cls = attr(p, "class");
        n.pkg = attr(p, "package");
        n.bounds = attr(p, "bounds");
        parseBounds(n);
        n.clickable = bool(attr(p, "clickable"));
        n.scrollable = bool(attr(p, "scrollable"));
        n.checked = bool(attr(p, "checked"));
        n.focused = bool(attr(p, "focused"));
        n.selected = bool(attr(p, "selected"));
        String en = attr(p, "enabled");
        n.enabled = en.length() == 0 || bool(en);
        // editable：新版 dump 有 editable 属性，老版没有 → 按类名推断
        String ed = attr(p, "editable");
        n.editable = ed.length() > 0 ? bool(ed) : isEditClass(n.cls);
        // 内容描述常承载按钮语义（图标按钮），作为可点击的补充判断
        return n;
    }

    static boolean isEditClass(String cls) {
        if (cls == null) return false;
        return cls.contains("EditText") || cls.contains("AutoCompleteTextView")
                || cls.contains("SearchView") || cls.contains("WebView");
    }

    private static String attr(XmlPullParser p, String name) {
        try {
            String v = p.getAttributeValue(null, name);
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean bool(String v) {
        return "true".equalsIgnoreCase(v == null ? "" : v.trim());
    }

    private static String clean(String s) {
        if (s == null) return "";
        String t = s.replace('\u00a0', ' ');
        t = t.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        while (t.contains("  ")) t = t.replace("  ", " ");
        return t.trim();
    }

    /** 解析 "[x1,y1][x2,y2]" → x1,y1,x2,y2；兼容带空格的写法。 */
    static void parseBounds(UiNode n) {
        String b = n.bounds;
        if (b == null) return;
        int[] vals = new int[4];
        int cnt = 0;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < b.length(); i++) {
            char c = b.charAt(i);
            if (c >= '0' && c <= '9') {
                cur.append(c);
            } else if (cur.length() > 0) {
                if (cnt < 4) vals[cnt++] = parseIntSafe(cur.toString());
                cur.setLength(0);
            }
            if (cnt >= 4) break;
        }
        if (cur.length() > 0 && cnt < 4) vals[cnt++] = parseIntSafe(cur.toString());
        if (cnt >= 4) {
            n.x1 = Math.min(vals[0], vals[2]);
            n.y1 = Math.min(vals[1], vals[3]);
            n.x2 = Math.max(vals[0], vals[2]);
            n.y2 = Math.max(vals[1], vals[3]);
        }
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return 0;
        }
    }
}
