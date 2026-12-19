package com.dsh.agent.automation;

import com.dsh.agent.core.Log;
import com.dsh.agent.shizuku.Shell;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 屏幕读取：优先 {@code uiautomator dump}（Shizuku 执行），失败回退到 {@code dumpsys window} +
 * {@code dumpsys activity top} 的文本摘要。
 *
 * <p>为什么要回退：uiautomator 在部分设备/机型上需要无障碍或 system 权限，非 root 的 shelf uid 执行会返回
 * {@code ERROR: could not get idle state} / {@code UiAutomation not connected} / 文件未生成。
 * 这种情况下 dump 仍会返回<b>少量</b>合成节点（窗口焦点、当前 Activity、包名），让模型至少知道现在在哪个界面，
 * 并明确告知不能按 index 精确点击。</p>
 */
public final class ScreenReader {

    /** 本项目使用的 dump 文件路径（shell 可写的公共目录）。 */
    public static final String DUMP_PATH = "/data/local/tmp/dsh_ui.xml";

    /** 上一次成功读取的来源：uiautomator / dumpsys。 */
    private static volatile String sSource = "";
    /** 上一次读取的说明（给 UI / 模型看）。 */
    private static volatile String sNote = "";
    private static volatile long sLastDumpMs = 0L;

    private ScreenReader() {}

    /** 上次 dump 的来源说明，例如「uiautomator dump」或「dumpsys（回退）」。 */
    public static String lastSource() {
        return sSource;
    }

    /** 上次 dump 的补充说明（失败原因等）。 */
    public static String lastNote() {
        return sNote;
    }

    public static long lastDumpMs() {
        return sLastDumpMs;
    }

    // ---------------------------------------------------------------- 公开 API

    /**
     * 读取当前屏幕的结构化节点。必须在后台线程调用。
     *
     * @throws RuntimeException 两条路径都失败时抛出，Message 里带具体原因与建议
     */
    public static List<UiNode> dump(int timeoutSec) {
        long t0 = System.currentTimeMillis();
        try {
            String xml = tryUiAutomator(timeoutSec);
            if (xml != null) {
                List<UiNode> roots;
                try {
                    roots = UiNode.parseDump(xml);
                } catch (Throwable t) {
                    Log.e("ScreenReader", "XML 解析失败", t);
                    roots = UiNode.parseDump(xml);
                    sNote = "uiautomator 有输出但 XML 解析失败：" + msg(t);
                    roots = new ArrayList<>();
                }
                if (!roots.isEmpty()) {
                    sSource = "uiautomator dump";
                    sNote = "节点 " + UiNode.collect(roots).size() + " 个";
                    sLastDumpMs = System.currentTimeMillis() - t0;
                    Log.d("ScreenReader", "dump ok: " + sNote + " / " + sLastDumpMs + "ms");
                    Executor.recordDump(roots);      // 让 Executor 的按 index 取节点复用这次结果
                    return roots;
                }
                if (sNote == null || sNote.indexOf("解析失败") < 0) {
                    sNote = xml.indexOf("<node") >= 0
                            ? "uiautomator 输出的 XML 里没有可用的 node 节点"
                            : "uiautomator 输出不是界面 XML（设备可能不支持该命令）";
                }
                Log.d("ScreenReader", sNote);
            }
        } catch (Throwable t) {
            Log.e("ScreenReader", "uiautomator dump 失败，准备回退 dumpsys", t);
            sNote = "uiautomator 失败：" + msg(t);
        }

        // ---- 回退 1：dumpsys 摘要
        try {
            List<UiNode> fb = dumpsysDump(timeoutSec);
            if (!fb.isEmpty()) {
                sSource = "dumpsys（回退）";
                String prev = sNote;
                sNote = (prev.length() == 0 ? "" : prev + "；") + "已回退 dumpsys 摘要，只能看到窗口/Activity，无法精确点控件";
                sLastDumpMs = System.currentTimeMillis() - t0;
                Log.d("ScreenReader", "dump fallback ok: " + UiNode.flatten(fb));
                Executor.recordDump(fb);
                return fb;
            }
        } catch (Throwable t) {
            Log.e("ScreenReader", "dumpsys 回退也失败", t);
        }

        sSource = "失败";
        String why = sNote.length() == 0 ? "未知原因" : sNote;
        sLastDumpMs = System.currentTimeMillis() - t0;
        throw new RuntimeException("无法读取屏幕结构：" + why
                + "。可能原因：Shizuku 未授权、uiautomator 在当前系统被限制、或界面正处于动画中。"
                + "可尝试：1) 在设置页重新授权 Shizuku；2) 稍等片刻重试；3) 改用截图 + shell 命令。");
    }

    /**
     * 原始 XML 文本（调试用）。走 uiautomator 成功时返回 XML；
     * 回退时返回 dumpsys 摘要把节点合成后的 XML（可被 {@link UiNode#parseDump(String)} 解析）。
     */
    public static String dumpRaw(int timeoutSec) {
        try {
            String xml = tryUiAutomator(timeoutSec);
            if (xml != null && xml.contains("<hierarchy")) return xml;
        } catch (Throwable t) {
            Log.e("ScreenReader", "dumpRaw: uiautomator 失败", t);
        }
        try {
            List<UiNode> fb = dumpsysDump(timeoutSec);
            return synthesizeXml(fb);
        } catch (Throwable t) {
            Log.e("ScreenReader", "dumpRaw: dumpsys 失败", t);
            return "";
        }
    }

    /** 按 index 在树里找节点（index 与 {@link UiNode#flatten(List)} 输出一致）。找不到返回 null。 */
    public static UiNode find(List<UiNode> roots, int index) {
        if (roots == null || roots.isEmpty() || index < 0) return null;
        List<UiNode> all = UiNode.collect(roots);
        for (UiNode n : all) {
            if (n.index == index) return n;
        }
        return null;
    }

    /**
     * 在当前屏幕里按文本 / 描述 / viewId 搜索节点。
     *
     * @param textOrDesc 查找串
     * @param exact      true 完全相等（忽略大小写），false 包含即可
     */
    public static List<UiNode> search(List<UiNode> roots, String textOrDesc, boolean exact) {
        List<UiNode> hits = new ArrayList<>();
        if (roots == null || roots.isEmpty()) return hits;
        String q = textOrDesc == null ? "" : textOrDesc.trim();
        if (q.length() == 0) return hits;
        String ql = q.toLowerCase(java.util.Locale.US);
        List<UiNode> all = UiNode.collect(roots);
        for (UiNode n : all) {
            if (match(n, ql, exact)) hits.add(n);
        }
        return hits;
    }

    private static boolean match(UiNode n, String ql, boolean exact) {
        String[] fields = new String[]{n.text, n.desc, n.viewId};
        for (String f : fields) {
            if (f == null || f.length() == 0) continue;
            String fl = f.toLowerCase(java.util.Locale.US);
            if (exact ? fl.equals(ql) : fl.contains(ql)) return true;
        }
        return false;
    }

    /** 把节点树恢复成 XML（回退路径 / 缓存回放时用）。 */
    public static String synthesizeXml(List<UiNode> roots) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>\n<hierarchy rotation=\"0\">\n");
        if (roots != null) {
            for (UiNode n : roots) appendXml(sb, n, 1);
        }
        sb.append("</hierarchy>\n");
        return sb.toString();
    }

    private static void appendXml(StringBuilder sb, UiNode n, int pad) {
        if (n == null) return;
        for (int i = 0; i < pad; i++) sb.append("  ");
        sb.append("<node index=\"").append(n.index >= 0 ? n.index : 0).append('"')
                .append(" text=\"").append(Cmd.xmlEscape(n.text)).append('"')
                .append(" resource-id=\"").append(Cmd.xmlEscape(n.viewId)).append('"')
                .append(" class=\"").append(Cmd.xmlEscape(n.cls)).append('"')
                .append(" package=\"").append(Cmd.xmlEscape(n.pkg)).append('"')
                .append(" content-desc=\"").append(Cmd.xmlEscape(n.desc)).append('"')
                .append(" clickable=\"").append(n.clickable).append('"')
                .append(" enabled=\"").append(n.enabled).append('"')
                .append(" checked=\"").append(n.checked).append('"')
                .append(" focused=\"").append(n.focused).append('"')
                .append(" selected=\"").append(n.selected).append('"')
                .append(" scrollable=\"").append(n.scrollable).append('"')
                .append(" bounds=\"").append(Cmd.xmlEscape(n.bounds)).append('"');
        if (n.children == null || n.children.isEmpty()) {
            sb.append(" />\n");
            return;
        }
        sb.append(">\n");
        for (UiNode c : n.children) appendXml(sb, c, pad + 1);
        for (int i = 0; i < pad; i++) sb.append("  ");
        sb.append("</node>\n");
    }

    // ---------------------------------------------------------------- uiautomator

    /**
     * 依次尝试：普通 dump → 等待后重试 → --compressed。全部失败返回 null（不抛异常）。
     */
    /**
     * 已知 uiautomator 不可用时，在这个时间点之前直接走回退，
     * 避免每步都白跑两三次失败命令（Agent 循环里一回合要 dump 十几次）。
     */
    private static volatile long sUiaSkipUntil = 0L;
    private static final long UIA_COOLDOWN_MS = 30000L;

    private static String tryUiAutomator(int timeoutSec) {
        if (System.currentTimeMillis() < sUiaSkipUntil) return null;
        int t = Math.max(5, Math.min(timeoutSec <= 0 ? 15 : timeoutSec, 60));
        for (int attempt = 0; attempt < 2; attempt++) {
            // 第 1 次普通 dump；第 2 次 --compressed（WebView / 复杂界面更容易成功）
            String cmd = attempt == 0
                    ? "uiautomator dump " + DUMP_PATH
                    : "uiautomator dump --compressed " + DUMP_PATH;
            try {
                Shell.Result r = Cmd.sh("rm -f " + DUMP_PATH + " ; " + cmd, t, false);
                String text = Cmd.all(r);
                Log.d("ScreenReader", "uiautomator attempt " + (attempt + 1) + ": " + Cmd.truncate(text, 200));
                if (!Cmd.hasAny(text, "ERROR", "could not get idle state", "not connected", "Exception")) {
                    String xml = readFile(DUMP_PATH);
                    if (xml != null && xml.contains("<hierarchy") && xml.contains("<node")) {
                        sUiaSkipUntil = 0L;
                        return xml;
                    }
                }
            } catch (Throwable e) {
                Log.e("ScreenReader", "uiautomator 第 " + (attempt + 1) + " 次失败", e);
            }
            sleep(300);         // 界面动画未结束时 uiautomator 会报 could not get idle state
        }
        sUiaSkipUntil = System.currentTimeMillis() + UIA_COOLDOWN_MS;
        Log.d("ScreenReader", "uiautomator 连续失败，回退 dumpsys；" + (UIA_COOLDOWN_MS / 1000) + " 秒内不再尝试");
        return null;
    }

    /** 强制立刻重新尝试 uiautomator（用户手动刷新时用）。 */
    public static void resetUiaCooldown() {
        sUiaSkipUntil = 0L;
    }

    /** cat 一个 shell 可读文件；失败返回 null。 */
    static String readFile(String path) {
        try {
            Shell.Result r = Cmd.sh("cat " + Cmd.quote(path), 10, false);
            String text = Cmd.all(r);
            if (text == null || text.trim().length() == 0) return null;
            if (Cmd.hasAny(text, "No such file", "Permission denied", "Not a directory")) return null;
            int p = text.indexOf("<?xml");
            if (p < 0) p = text.indexOf("<hierarchy");
            if (p > 0) text = text.substring(p);
            return text;
        } catch (Throwable t) {
            Log.e("ScreenReader", "读取 " + path + " 失败", t);
            return null;
        }
    }

    // ---------------------------------------------------------------- dumpsys 回退

    /**
     * 用 dumpsys 合成一个极简节点树：
     * 根节点（包名）→ 当前窗口 / Activity / 尺寸 等文本子节点。
     * 这些节点 bounds 覆盖全屏但不可点击，模型应据此判断界面，再考虑截图或 shell。
     */
    private static List<UiNode> dumpsysDump(int timeoutSec) {
        int t = Math.max(6, Math.min(timeoutSec <= 0 ? 12 : timeoutSec, 30));
        String win = "";
        String top = "";
        try {
            Shell.Result r = Cmd.sh("dumpsys window", t, false);
            win = Cmd.out(r);
        } catch (Throwable e) {
            Log.e("ScreenReader", "dumpsys window 失败", e);
        }
        try {
            Shell.Result r = Cmd.sh("dumpsys activity top", t, false);
            top = Cmd.out(r);
        } catch (Throwable e) {
            Log.e("ScreenReader", "dumpsys activity top 失败", e);
        }
        if (isEmpty(win) && isEmpty(top)) return Collections.emptyList();

        String pkg = "";
        String activity = "";
        String focus = "";

        // dumpsys window：mCurrentFocus=Window{xxxx u0 com.pkg/com.pkg.Activity}
        int i = win.indexOf("mCurrentFocus=");
        if (i < 0) i = win.indexOf("mFocusedWindow=");
        if (i >= 0) {
            int e = win.indexOf('\n', i);
            focus = (e > i ? win.substring(i, e) : win.substring(i)).trim();
            focus = focus.replace("mCurrentFocus=", "").replace("mFocusedWindow=", "").trim();
            String p = extractToken(focus);
            if (p.length() > 0) {
                int slash = p.indexOf('/');
                pkg = slash > 0 ? p.substring(0, slash) : p;
                if (slash > 0 && slash + 1 < p.length()) activity = p.substring(slash + 1);
            }
        }
        // dumpsys activity top：ACTIVITY com.pkg/.MainActivity ...
        if (activity.length() == 0) {
            int a = top.indexOf("ACTIVITY ");
            if (a >= 0) {
                int e = top.indexOf('\n', a);
                String line = (e > a ? top.substring(a, e) : top.substring(a)).trim();
                String[] parts = line.split("\\s+");
                if (parts.length >= 2) {
                    String p = parts[1];
                    int slash = p.indexOf('/');
                    if (slash > 0) {
                        if (pkg.length() == 0) pkg = p.substring(0, slash);
                        activity = p.substring(slash + 1);
                        if (activity.startsWith(".")) activity = pkg + activity;
                    }
                }
            }
        }
        if (pkg.length() == 0) pkg = guessPkgFromTop(top);

        int[] size = Cmd.screenSize();
        UiNode root = new UiNode();
        root.index = 0;
        root.pkg = pkg;
        root.cls = "android.widget.FrameLayout";
        root.bounds = "[0,0][" + size[0] + "," + size[1] + "]";
        UiNode.parseBounds(root);
        root.enabled = true;
        root.synthetic = true;
        root.children = new ArrayList<>();

        addText(root, 1, pkg, "当前窗口", focus);
        if (activity.length() > 0) addText(root, 2, pkg, "当前 Activity", activity);
        addText(root, 3, pkg, "屏幕尺寸", size[0] + "x" + size[1]);
        addText(root, 4, pkg, "提示", "uiautomator 不可用，仅能读取窗口信息；请用截图或 shell 辅助判断");

        List<UiNode> roots = new ArrayList<>();
        roots.add(root);
        // 统一编号：root=0, 子节点 1..n（与 flatten / find 一致）
        renumber(root, new int[]{0});
        return roots;
    }

    private static void addText(UiNode parent, int depth, String pkg, String label, String value) {
        UiNode n = new UiNode();
        n.depth = depth;
        n.pkg = pkg;
        n.cls = "android.widget.TextView";
        n.text = label + "：" + (value == null ? "" : value);
        n.desc = "";
        n.enabled = true;
        n.synthetic = true;
        n.bounds = parent.bounds;
        UiNode.parseBounds(n);
        parent.children.add(n);
    }

    private static void renumber(UiNode n, int[] seq) {
        n.index = seq[0]++;
        if (n.children != null) for (UiNode c : n.children) renumber(c, seq);
    }

    /** 从 "Window{abc u0 com.pkg/com.pkg.Main}" 里抽出 "com.pkg/com.pkg.Main"。 */
    private static String extractToken(String focus) {
        if (focus == null) return "";
        String[] parts = focus.split("\\s+");
        for (String p : parts) {
            if (p.indexOf('/') > 0 && p.indexOf('.') > 0) {
                String clean = p;
                int brace = clean.indexOf('}');
                if (brace > 0) clean = clean.substring(0, brace);
                return clean;
            }
        }
        return "";
    }

    private static String guessPkgFromTop(String top) {
        if (top == null) return "";
        int i = top.indexOf("packageName=");
        if (i >= 0) {
            int e = top.indexOf(' ', i);
            String s = e > i ? top.substring(i + 10, e) : top.substring(i + 10);
            return s.trim();
        }
        return "";
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().length() == 0;
    }

    private static String msg(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        return m == null ? t.getClass().getSimpleName() : m;
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
