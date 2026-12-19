package com.dsh.agent.automation;

import com.dsh.agent.core.Log;

import java.io.File;
import java.util.List;
import java.util.Locale;

/**
 * 单个动作的执行器：把 {@link Action} 翻译成一次 shell / 读屏操作，返回给模型看的简短结果文本。
 *
 * <p>结果文本约定：成功以「成功：」开头，失败以「失败：」开头，便于上层判定并回填给模型。
 * 只在后台线程调用（{@link Cmd#assertBackground()} 会拦住 UI 线程误用）。</p>
 */
public final class Executor {

    /** 单步执行后的默认等待（毫秒），让界面有时间响应。 */
    private static final int AFTER_MS = 250;

    private Executor() {}

    // ---------------------------------------------------------------- 核心

    /**
     * 执行单个动作，返回简短结果文本（中文）。
     * 不抛异常：任何异常都转成「失败：…」返回，避免一次失败终止整个 Agent 循环。
     */
    public static String run(Action a) {
        if (a == null) return Cmd.fail("动作为空");
        try {
            Cmd.assertBackground();
        } catch (IllegalStateException e) {
            return Cmd.fail(e.getMessage());
        }
        long t0 = System.currentTimeMillis();
        String result;
        try {
            result = dispatch(a);
        } catch (Throwable t) {
            Log.e("Executor", "执行 " + a.kind + " 抛出异常", t);
            result = Cmd.fail(a.kind + " 执行异常：" + msg(t));
        }
        long ms = System.currentTimeMillis() - t0;
        // 会改变界面的动作执行后立刻让屏幕缓存失效，避免下一步按旧 index 点错地方
        if (changesScreen(a.kind)) clearCache();
        Log.d("Executor", a.kind + " -> " + Cmd.truncate(result, 300) + " (" + ms + "ms)");
        return result;
    }

    /** 这个动作执行后界面是否可能已变化（需要让读屏缓存失效）。 */
    private static boolean changesScreen(Action.Kind k) {
        switch (k) {
            case DUMP_UI:
            case WAIT:
            case READ_CLIPBOARD:
            case WRITE_CLIPBOARD:
            case ASK_USER:
            case FINISH:
            case UNKNOWN:
                return false;
            default:
                return true;
        }
    }

    private static String dispatch(Action a) {
        switch (a.kind) {
            case TAP_XY:
                return InputController.clickDetail(a.i("x", 0), a.i("y", 0));

            case CLICK:
                return doClick(a);

            case LONG_CLICK:
                return doLongClick(a);

            case SWIPE: {
                int x1 = a.i("x", a.i("x1", 0));
                int y1 = a.i("y", a.i("y1", 0));
                int x2 = a.i("x2", a.i("to_x", 0));
                int y2 = a.i("y2", a.i("to_y", 0));
                int ms = a.i("ms", a.i("duration", 300));
                if (x2 == 0 && y2 == 0) return Cmd.fail("swipe 需要 x1/y1/x2/y2");
                return InputController.swipeDetail(x1, y1, x2, y2, ms);
            }

            case SCROLL: {
                String dir = a.str("direction", a.str("dir", "down"));
                return InputController.scrollDetail(dir);
            }

            case TYPE: {
                String text = a.str("text", "");
                if (text.length() == 0) return Cmd.fail("type 需要 text 参数");
                return InputController.typeDetail(text);
            }

            case SET_TEXT: {
                String text = a.str("text", "");
                int idx = a.i("index", -1);
                if (idx < 0) {
                    // 没有 index 时按「先点坐标、再输入」
                    int x = a.i("x", 0);
                    int y = a.i("y", 0);
                    if (x > 0 && y > 0) {
                        String tap = InputController.clickDetail(x, y);
                        if (!tap.startsWith("成功")) return tap;
                        ScreenReader.sleep(180);
                        return InputController.typeDetail(text);
                    }
                    return InputController.typeDetail(text);
                }
                UiNode n = nodeAt(idx);
                if (n == null) return Cmd.fail("找不到第 " + idx + " 个输入框（请先 dump 屏幕）");
                return InputController.setTextDetail(n, text);
            }

            case KEY: {
                String key = a.str("key", a.str("code", a.str("name", "")));
                if (key.length() == 0) return Cmd.fail("key 需要 key 参数");
                return InputController.keyDetail(key);
            }

            case BACK:
                return InputController.keyDetail("back");
            case HOME:
                return InputController.keyDetail("home");
            case RECENTS:
                return InputController.keyDetail("recents");
            case NOTIFICATIONS:
                return InputController.expandNotifications()
                        ? Cmd.success("已展开通知栏") : Cmd.fail("展开通知栏失败");

            case LAUNCH_APP: {
                String pkg = a.str("package", a.str("pkg", ""));
                if (pkg.length() == 0) return Cmd.fail("launch 需要 package");
                return InputController.launchDetail(pkg, a.str("activity", ""));
            }
            case KILL_APP: {
                String pkg = a.str("package", a.str("pkg", ""));
                if (pkg.length() == 0) return Cmd.fail("kill 需要 package");
                return InputController.forceStopDetail(pkg);
            }
            case OPEN_URL: {
                String url = a.str("url", "");
                if (url.length() == 0) return Cmd.fail("open_url 需要 url");
                return InputController.openUrlDetail(url);
            }

            case WAIT: {
                int ms = a.i("ms", a.i("seconds", 0) > 0 ? a.i("seconds", 1) * 1000 : 1000);
                if (ms < 0) ms = 0;
                if (ms > 60000) ms = 60000;
                ScreenReader.sleep(ms);
                return Cmd.success("已等待 " + ms + "ms");
            }
            case WAIT_TEXT:
                return doWaitText(a);

            case DUMP_UI:
                return doDump(a);

            case SCREENSHOT: {
                String path = a.str("path", "");
                String r = InputController.screenshotDetail(path);
                return r;
            }

            case SHELL:
                return doShell(a);

            case READ_CLIPBOARD: {
                String s = InputController.readClipboard();
                return Cmd.success("剪贴板内容：" + (s.length() == 0 ? "(空，Android 10+ 需要 App 在前台才能读)" : Cmd.truncate(s, 300)));
            }
            case WRITE_CLIPBOARD: {
                String text = a.str("text", "");
                return InputController.writeClipboardDetail(text);
            }

            case ASK_USER: {
                String q = a.str("message", a.str("question", a.str("text", "")));
                return Cmd.fail("需要用户确认：" + (q.length() == 0 ? "(未提供问题)" : q)
                        + "｜执行器不会弹窗，请由 UI 层展示并等待用户回答");
            }

            case FINISH: {
                boolean ok = a.b("success", true);
                String m = a.str("message", a.str("summary", ""));
                return (ok ? Cmd.success("任务宣告完成") : Cmd.fail("任务宣告结束"))
                        + (m.length() == 0 ? "" : "：" + m);
            }

            default:
                return Cmd.fail("不支持的动作：" + a.kind + "（原始：" + Cmd.truncate(a.raw, 120) + "）");
        }
    }

    // ---------------------------------------------------------------- 各动作实现

    /** CLICK：有 index 就点节点，否则用 text 检索，再否则用坐标。 */
    private static String doClick(Action a) {
        int idx = a.i("index", -1);
        if (idx >= 0) {
            UiNode n = nodeAt(idx);
            if (n == null) return Cmd.fail("找不到第 " + idx + " 个元素（界面可能已变化，请重新 dump）");
            String r = InputController.tapNodeDetail(n);
            if (r.startsWith("成功")) ScreenReader.sleep(AFTER_MS);
            return r;
        }
        String text = a.str("text", a.str("target", ""));
        if (text.length() > 0) {
            List<UiNode> roots = safeDump(12);
            if (roots == null) return Cmd.fail("点击「" + text + "」失败：无法读取屏幕结构");
            List<UiNode> hits = ScreenReader.search(roots, text, a.b("exact", false));
            if (hits.isEmpty()) return Cmd.fail("屏幕上找不到「" + text + "」（共 " + UiNode.collect(roots).size() + " 个元素）");
            UiNode best = pickBest(hits);
            String r = InputController.tapNodeDetail(best);
            if (r.startsWith("成功")) ScreenReader.sleep(AFTER_MS);
            return r;
        }
        int x = a.i("x", 0);
        int y = a.i("y", 0);
        if (x > 0 && y > 0) {
            String r = InputController.clickDetail(x, y);
            if (r.startsWith("成功")) ScreenReader.sleep(AFTER_MS);
            return r;
        }
        return Cmd.fail("click 需要 index / text / x+y 其中之一");
    }

    /** LONG_CLICK：同 CLICK，但走长按时长。 */
    private static String doLongClick(Action a) {
        int ms = a.i("ms", 800);
        int idx = a.i("index", -1);
        if (idx >= 0) {
            UiNode n = nodeAt(idx);
            if (n == null) return Cmd.fail("找不到第 " + idx + " 个元素");
            if (!n.valid()) return Cmd.fail("该元素没有可用位置");
            String r = InputController.longClickDetail(n.cx(), n.cy(), ms);
            if (r.startsWith("成功")) ScreenReader.sleep(AFTER_MS);
            return r;
        }
        String text = a.str("text", a.str("target", ""));
        if (text.length() > 0) {
            List<UiNode> roots = safeDump(12);
            if (roots == null) return Cmd.fail("长按「" + text + "」失败：无法读取屏幕结构");
            List<UiNode> hits = ScreenReader.search(roots, text, a.b("exact", false));
            if (hits.isEmpty()) return Cmd.fail("屏幕上找不到「" + text + "」");
            UiNode n = pickBest(hits);
            String r = InputController.longClickDetail(n.cx(), n.cy(), ms);
            if (r.startsWith("成功")) ScreenReader.sleep(AFTER_MS);
            return r;
        }
        int x = a.i("x", 0);
        int y = a.i("y", 0);
        if (x > 0 && y > 0) {
            String r = InputController.longClickDetail(x, y, ms);
            if (r.startsWith("成功")) ScreenReader.sleep(AFTER_MS);
            return r;
        }
        return Cmd.fail("long_press 需要 index / text / x+y");
    }

    /** WAIT_TEXT：轮询 dump 直到出现目标文本或超时。 */
    private static String doWaitText(Action a) {
        String text = a.str("text", a.str("target", ""));
        if (text.length() == 0) return Cmd.fail("wait_text 需要 text");
        int timeout;
        if (a.args.containsKey("timeoutMs")) {
            timeout = a.i("timeoutMs", 8000);
        } else if (a.args.containsKey("timeout")) {
            timeout = a.i("timeout", 8) * 1000;      // 秒
        } else {
            timeout = 8000;
        }
        if (timeout <= 0) timeout = 8000;
        if (timeout > 60000) timeout = 60000;
        boolean exact = a.b("exact", false);
        long deadline = System.currentTimeMillis() + timeout;
        int rounds = 0;
        while (System.currentTimeMillis() < deadline) {
            rounds++;
            List<UiNode> roots = safeDump(12);
            if (roots != null && !ScreenReader.search(roots, text, exact).isEmpty()) {
                return Cmd.success("已出现「" + text + "」（第 " + rounds + " 次检查）");
            }
            ScreenReader.sleep(500);
        }
        return Cmd.fail("等待 " + timeout + "ms 后仍未出现「" + text + "」（检查 " + rounds + " 次）");
    }

    /** DUMP_UI：读屏并返回带编号的摘要。 */
    private static String doDump(Action a) {
        int maxLines = a.i("maxLines", 0);
        long t0 = System.currentTimeMillis();
        try {
            List<UiNode> roots = ScreenReader.dump(15);
            String flat = UiNode.flatten(roots);
            if (maxLines > 0) flat = headLines(flat, maxLines);
            return Cmd.success(flat.length() == 0
                    ? "屏幕为空"
                    : "屏幕（" + ScreenReader.lastSource() + "，"
                    + (System.currentTimeMillis() - t0) + "ms）：\n" + flat
                    + (ScreenReader.lastNote().length() > 0 ? "\n备注：" + ScreenReader.lastNote() : ""));
        } catch (Throwable t) {
            return Cmd.fail("读取屏幕失败：" + msg(t));
        }
    }

    /** SHELL：执行任意命令（危险命令由上层确认），输出截断。 */
    private static String doShell(Action a) {
        String cmd = a.str("command", a.str("cmd", ""));
        if (cmd.length() == 0) return Cmd.fail("shell 需要 command");
        int timeout = a.i("timeoutSec", 20);
        if (timeout <= 0) timeout = 20;
        if (timeout > 120) timeout = 120;
        try {
            com.dsh.agent.shizuku.Shell.Result r = Cmd.sh(cmd, timeout);
            String out = Cmd.all(r);
            String shown = out.length() == 0 ? "(无输出)" : Cmd.truncate(out.replaceAll("\\n{2,}", "\n").trim(), 2000);
            return (Cmd.ok(r) ? Cmd.success("exit=0\n") : Cmd.fail("exit=" + r.code + "\n")) + shown;
        } catch (Throwable t) {
            return Cmd.fail("命令执行失败：" + msg(t));
        }
    }

    // ---------------------------------------------------------------- 辅助

    /** 最近一次 dump 的节点树（Executor 内部缓存，避免同一动作里重复 dump）。 */
    private static List<UiNode> sCache;
    private static long sCacheMs;
    private static final long CACHE_TTL = 1200L;

    /**
     * 由 {@link ScreenReader#dump(int)} 回调：任何一次读屏结果都登记为最近一次屏幕，
     * 这样按 index 取节点时不必再 dump 一遍（AgentEngine 直接调 ScreenReader.dump 时也受益）。
     */
    public static void recordDump(List<UiNode> roots) {
        if (roots == null) return;
        setCache(roots);
    }

    static synchronized void setCache(List<UiNode> roots) {
        sCache = roots;
        sCacheMs = System.currentTimeMillis();
    }

    static synchronized void clearCache() {
        sCache = null;
        sCacheMs = 0;
    }

    /** 取缓存的屏幕节点；过期则 dump 一次（失败返回 null）。 */
    private static List<UiNode> safeDump(int timeoutSec) {
        synchronized (Executor.class) {
            if (sCache != null && System.currentTimeMillis() - sCacheMs < CACHE_TTL) return sCache;
        }
        try {
            List<UiNode> roots = ScreenReader.dump(timeoutSec);
            setCache(roots);
            return roots;
        } catch (Throwable t) {
            Log.e("Executor", "dump 失败", t);
            return null;
        }
    }

    /** 按 index 取节点：优先缓存，必要时强制重新 dump。 */
    private static UiNode nodeAt(int index) {
        synchronized (Executor.class) {
            if (sCache != null) {
                UiNode n = ScreenReader.find(sCache, index);
                if (n != null && System.currentTimeMillis() - sCacheMs < 5000) return n;
            }
        }
        try {
            List<UiNode> roots = ScreenReader.dump(15);
            setCache(roots);
            return ScreenReader.find(roots, index);
        } catch (Throwable t) {
            Log.e("Executor", "按 index 取节点失败", t);
            return null;
        }
    }

    /** 多个命中里挑最可能的目标：可点击 > 有文本且面积小 > 靠前。 */
    private static UiNode pickBest(List<UiNode> hits) {
        if (hits == null || hits.isEmpty()) return null;
        UiNode best = hits.get(0);
        for (UiNode n : hits) {
            if (n.clickable && !best.clickable) {
                best = n;
                continue;
            }
            if (n.clickable == best.clickable && n.valid() && best.valid()) {
                long areaN = (long) n.width() * n.height();
                long areaB = (long) best.width() * best.height();
                if (areaN > 0 && (areaB == 0 || areaN < areaB)) best = n;
            }
        }
        return best;
    }

    private static String headLines(String s, int n) {
        String[] lines = s.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length && i < n; i++) {
            sb.append(lines[i]).append('\n');
        }
        if (lines.length > n) sb.append("…（还有 ").append(lines.length - n).append(" 行）");
        return sb.toString().trim();
    }

    private static String msg(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.getClass().getSimpleName() : m;
    }

    /** 危险命令粗筛（上层可用来弹确认，或在自动执行里拒绝）。 */
    public static boolean isDangerous(String cmd) {
        if (cmd == null) return false;
        String s = cmd.toLowerCase(Locale.US);
        String[] bad = {"rm -rf /", "rm -rf /*", "mkfs", "dd if=", "dd of=", "> /dev/block",
                "chmod -r 777 /", ":(){", "reboot", "shutdown", "pm uninstall", "pm clear"};
        for (String b : bad) {
            if (s.contains(b)) return true;
        }
        return false;
    }

    /** 执行后清理（Agent 循环结束时调一次）。 */
    public static void cleanup() {
        clearCache();
        try {
            Cmd.sh("rm -f " + ScreenReader.DUMP_PATH, 5, false);
        } catch (Throwable ignored) {}
    }

    /** 供 UI 显示：把动作与结果拼成一行。 */
    public static String summary(Action a, String result) {
        if (a == null) return result == null ? "" : result;
        return a.describe() + " → " + Cmd.truncate(result == null ? "" : result, 160);
    }

    /** 截图的文件是否可读（多模态回传时用）。 */
    public static boolean shotExists(String path) {
        if (path == null || path.length() == 0) return false;
        try {
            File f = new File(path);
            return f.exists() && f.length() > 0;
        } catch (Throwable t) {
            return false;
        }
    }
}
