package com.dsh.agent.automation;

import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.shizuku.ShizukuGateway;

import java.util.Locale;

/**
 * 输入执行器：全部通过 Shizuku shell 调 Android 自带的 {@code input} / {@code am} / {@code screencap}。
 *
 * <p><b>线程</b>：所有方法都可能阻塞数百毫秒，必须在 {@code App.io()} 里调；
 * 误在 UI 线程调用会抛 IllegalStateException（{@link Cmd#assertBackground()}）。</p>
 *
 * <p><b>中文输入限制</b>：{@code input text} 只能可靠输入 ASCII。非 ASCII 字符在多数系统上会被
 * 静默丢弃或变成问号。本机未打包 helper App，因此：
 * 1) 先尝试 ADBKeyboard（若用户自行装过 {@code com.android.adbkeyboard}，走广播输入，支持中文）；
 * 2) 否则只做 {@code input text} 转义输入，并明确返回失败原因，由上层提示用户。</p>
 */
public final class InputController {

    /** ADBKeyboard 的包名（可选依赖，用户自行安装后中文输入可用）。 */
    public static final String ADB_KEYBOARD_PKG = "com.android.adbkeyboard";

    private static volatile Boolean sAdbKeyboard;
    private static final int T = 15;

    private InputController() {}

    // ---------------------------------------------------------------- 基础点击

    /** 点击绝对坐标。 */
    public static boolean click(int x, int y) {
        return clickDetail(x, y).startsWith("成功");
    }

    static String clickDetail(int x, int y) {
        if (x <= 0 || y <= 0) return Cmd.fail("坐标无效 (" + x + "," + y + ")");
        try {
            return run("input tap " + x + " " + y, "已点击 (" + x + "," + y + ")");
        } catch (Throwable t) {
            return Cmd.fail("点击失败：" + msg(t));
        }
    }

    /** 长按（用同点 swipe，时长为 ms；input 没有独立的 long press 命令）。 */
    public static boolean longClick(int x, int y, int ms) {
        return longClickDetail(x, y, ms).startsWith("成功");
    }

    static String longClickDetail(int x, int y, int ms) {
        if (x <= 0 || y <= 0) return Cmd.fail("坐标无效 (" + x + "," + y + ")");
        int dur = ms <= 0 ? 800 : Math.min(Math.max(ms, 300), 10000);
        try {
            return run("input swipe " + x + " " + y + " " + x + " " + y + " " + dur,
                    "已长按 (" + x + "," + y + ") " + dur + "ms");
        } catch (Throwable t) {
            return Cmd.fail("长按失败：" + msg(t));
        }
    }

    /** 滑动 / 拖动。 */
    public static boolean swipe(int x1, int y1, int x2, int y2, int ms) {
        return swipeDetail(x1, y1, x2, y2, ms).startsWith("成功");
    }

    static String swipeDetail(int x1, int y1, int x2, int y2, int ms) {
        int dur = ms <= 0 ? 300 : Math.min(Math.max(ms, 50), 20000);
        try {
            return run("input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + dur,
                    "已滑动 (" + x1 + "," + y1 + ") → (" + x2 + "," + y2 + ") " + dur + "ms");
        } catch (Throwable t) {
            return Cmd.fail("滑动失败：" + msg(t));
        }
    }

    /** 点节点中心；bounds 无效时返回 false。 */
    public static boolean tapNode(UiNode n) {
        return tapNodeDetail(n).startsWith("成功");
    }

    static String tapNodeDetail(UiNode n) {
        if (n == null) return Cmd.fail("节点不存在");
        if (n.synthetic) return Cmd.fail("这是 dumpsys 回退产生的摘要节点，坐标不代表真实控件，不能点击；请改用截图或 shell");
        if (!n.valid()) return Cmd.fail("节点没有可用的 bounds：" + n.oneLine());
        String label = n.hasText() ? "「" + Cmd.truncate(n.label(), 30) + "」" : "(控件 #" + n.index + ")";
        try {
            String r = run("input tap " + n.cx() + " " + n.cy(), "已点击 " + label + " (" + n.cx() + "," + n.cy() + ")");
            if (r.startsWith("成功")) return r;
            // 坐标点击被拒时再试一次补间略慢的点击（个别 ROM 对瞬时 tap 不响应）
            return run("input swipe " + n.cx() + " " + n.cy() + " " + n.cx() + " " + n.cy() + " 60",
                    "已点击 " + label + " (" + n.cx() + "," + n.cy() + ")");
        } catch (Throwable t) {
            return Cmd.fail("点击节点失败：" + msg(t));
        }
    }

    // ---------------------------------------------------------------- 文本输入

    /**
     * 输入文本（当前焦点输入框）。
     *
     * @return 是否成功；失败原因见 {@link #lastTypeMessage()}
     */
    public static boolean type(String text) {
        return typeDetail(text).startsWith("成功");
    }

    private static volatile String sLastTypeMsg = "";

    /** 最近一次 {@link #type(String)} 的详细说明，供 UI 展示限制（中文输入等）。 */
    public static String lastTypeMessage() {
        return sLastTypeMsg;
    }

    static String typeDetail(String text) {
        if (text == null || text.length() == 0) {
            sLastTypeMsg = "输入文本为空";
            return Cmd.fail(sLastTypeMsg);
        }
        // 1) 中文等非 ASCII：若装过 ADBKeyboard 就广播输入
        if (!isAscii(text)) {
            if (hasAdbKeyboard()) {
                String r = typeViaAdbKeyboard(text);
                if (r.startsWith("成功")) {
                    sLastTypeMsg = r;
                    return r;
                }
            }
            // 半角英数字母数字部分仍可尝试（纯中文时会全丢，不如直接报错）
            if (!hasAsciiLettersOrDigits(text)) {
                sLastTypeMsg = "当前文本含中文/非 ASCII 字符，系统 input 命令无法输入。"
                        + "可选方案：1) 安装 ADBKeyboard（包名 " + ADB_KEYBOARD_PKG + "）后重试；"
                        + "2) 用「写入剪贴板 + 长按粘贴」；3) 改由用户在界面上自行输入。";
                return Cmd.fail(sLastTypeMsg);
            }
            Log.d("InputController", "文本含非 ASCII，input text 可能丢字符：" + text);
        }
        // 1) 主路径：空格 → %s，整串用单引号交给 shell
        try {
            String r = run("input text " + Cmd.quote(encodeInputText(text)),
                    "已输入 " + text.length() + " 个字符：" + Cmd.truncate(text, 40));
            if (r.startsWith("成功")) {
                sLastTypeMsg = r;
                return r;
            }
        } catch (Throwable t) {
            Log.e("InputController", "input text 失败", t);
        }
        // 2) 兜底：反斜杠转义，不加引号
        try {
            String r = run("input text " + escapeInputText(text),
                    "已输入 " + text.length() + " 个字符：" + Cmd.truncate(text, 40));
            if (r.startsWith("成功")) {
                sLastTypeMsg = r;
                return r;
            }
        } catch (Throwable t) {
            Log.e("InputController", "input text 兜底失败", t);
        }
        sLastTypeMsg = "输入失败：系统 input 命令不可用（可能缺少 Shizuku 授权）";
        return Cmd.fail(sLastTypeMsg);
    }

    /** 给指定输入框输入：先点它，再输入。 */
    public static boolean setText(UiNode n, String text) {
        return setTextDetail(n, text).startsWith("成功");
    }

    static String setTextDetail(UiNode n, String text) {
        if (n == null) return Cmd.fail("输入框不存在");
        if (!n.valid()) return Cmd.fail("输入框没有可用的 bounds");
        String tap = tapNodeDetail(n);
        if (!tap.startsWith("成功")) return tap;
        ScreenReader.sleep(180);
        String typed = typeDetail(text);
        return typed;
    }

    /**
     * 主路径：把文本编码成 {@code input text} 的参数——只做空格 → {@code %s}
     * （这是 input 命令自身的约定），其余字符原样保留，再由 {@link Cmd#quote(String)}
     * 整体单引号包裹，避免 &lt; &amp; $ ' " 等被 shell 解释。
     */
    public static String encodeInputText(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                sb.append("%s");           // input 不支持换行，退化成空格；行首行尾空格靠 %s 保留
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * 兜底路径：反斜杠转义 shell 元字符（不依赖单引号，个别 toybox 版本对引号包裹的参数处理有差异）。
     * 注意 {@code %} 不转义——input 只认 {@code %s}，单独一个 % 会原样输入。
     */
    public static String escapeInputText(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case ' ':
                case '\n':
                case '\r':
                case '\t':
                    sb.append("%s");
                    break;
                case '&': case '<': case '>': case '(': case ')':
                case '|': case ';': case '$': case '`': case '\\':
                case '"': case '\'': case '*': case '?': case '[':
                case ']': case '{': case '}': case '~': case '#':
                case '!': case '=':
                    sb.append('\\').append(c);
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    static boolean isAscii(String s) {
        if (s == null) return true;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 126 || s.charAt(i) < 32) return false;
        }
        return true;
    }

    private static boolean hasAsciiLettersOrDigits(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- ADBKeyboard（可选）

    /** 系统里是否装了 ADBKeyboard（缓存结果）。 */
    public static boolean hasAdbKeyboard() {
        Boolean c = sAdbKeyboard;
        if (c != null) return c.booleanValue();
        boolean found = false;
        try {
            com.dsh.agent.shizuku.Shell.Result r = Cmd.sh("pm list packages " + ADB_KEYBOARD_PKG, 8, false);
            found = Cmd.all(r).toLowerCase(Locale.US).contains(ADB_KEYBOARD_PKG);
        } catch (Throwable t) {
            Log.e("InputController", "检测 ADBKeyboard 失败", t);
        }
        sAdbKeyboard = Boolean.valueOf(found);
        return found;
    }

    public static void resetAdbKeyboardCache() {
        sAdbKeyboard = null;
    }

    /** 通过 ADBKeyboard 广播输入（支持中文）。文本以 hex 传输，避免引号/编码问题。 */
    private static String typeViaAdbKeyboard(String text) {
        try {
            String hex = toHex(text);
            String cmd = "am broadcast -a ADB_INPUT_HEX --es msg " + hex;
            String r = run(cmd, "已通过 ADBKeyboard 输入：" + Cmd.truncate(text, 40));
            return r;
        } catch (Throwable t) {
            return Cmd.fail("ADBKeyboard 输入失败：" + msg(t));
        }
    }

    static String toHex(String s) {
        byte[] b = s.getBytes(java.nio.charset.Charset.forName("UTF-8"));
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16));
            sb.append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 按键

    /** 按键名 → keyevent code。支持 back/home/recents/enter/delete/tab/escape/volume_up/down/power 等。 */
    public static int keyCode(String name) {
        if (name == null) return -1;
        String s = name.trim().toLowerCase(Locale.US).replace('-', '_').replace(' ', '_');
        if (s.length() == 0) return -1;
        // 直接给数字
        if (s.matches("\\d{1,4}")) {
            try {
                return Integer.parseInt(s);
            } catch (Throwable ignored) {
                return -1;
            }
        }
        if (s.equals("back")) return 4;
        if (s.equals("home")) return 3;
        if (s.equals("recents") || s.equals("app_switch") || s.equals("overview")) return 187;
        if (s.equals("menu")) return 82;
        if (s.equals("enter") || s.equals("return")) return 66;
        if (s.equals("delete") || s.equals("del") || s.equals("backspace")) return 67;
        if (s.equals("tab")) return 61;
        if (s.equals("escape") || s.equals("esc")) return 111;
        if (s.equals("space")) return 62;
        if (s.equals("volume_up")) return 24;
        if (s.equals("volume_down")) return 25;
        if (s.equals("volume_mute")) return 164;
        if (s.equals("power")) return 26;
        if (s.equals("notifications")) return 83;
        if (s.equals("search")) return 84;
        if (s.equals("camera")) return 27;
        if (s.equals("wakeup")) return 224;
        if (s.equals("sleep")) return 223;
        if (s.equals("paste")) return 279;
        if (s.equals("copy")) return 278;
        if (s.equals("cut")) return 277;
        if (s.equals("select_all")) return 29;
        if (s.equals("move_home")) return 122;
        if (s.equals("move_end")) return 123;
        if (s.startsWith("media_")) {
            if (s.equals("media_play_pause") || s.equals("media_play")) return 85;
            if (s.equals("media_next")) return 87;
            if (s.equals("media_previous")) return 88;
            if (s.equals("media_stop")) return 86;
        }
        if (s.equals("plus")) return 81;
        return -1;
    }

    public static boolean key(String keyName) {
        return keyDetail(keyName).startsWith("成功");
    }

    static String keyDetail(String keyName) {
        int code = keyCode(keyName);
        if (code < 0) return Cmd.fail("不认识的按键：" + keyName);
        try {
            return run("input keyevent " + code, "已按键 " + keyName + "(" + code + ")");
        } catch (Throwable t) {
            return Cmd.fail("按键失败：" + msg(t));
        }
    }

    // ---------------------------------------------------------------- 应用与链接

    /** 启动应用：优先 am start -n pkg/activity；只知道包名时用 monkey 拉 LAUNCHER。 */
    public static boolean launch(String pkg, String activity) {
        return launchDetail(pkg, activity).startsWith("成功");
    }

    static String launchDetail(String pkg, String activity) {
        if (pkg == null || pkg.trim().length() == 0) return Cmd.fail("包名为空");
        String p = pkg.trim();
        if (activity != null && activity.trim().length() > 0) {
            String a = activity.trim();
            if (a.startsWith(".")) a = p + a;
            if (a.indexOf('/') < 0) a = p + "/" + a;
            try {
                String r = run("am start -n " + Cmd.quote(a), "已启动 " + a);
                if (r.startsWith("成功")) return r;
            } catch (Throwable t) {
                Log.e("InputController", "am start -n 失败，退回 monkey", t);
            }
        }
        try {
            String r = run("monkey -p " + p + " -c android.intent.category.LAUNCHER 1", "已启动 " + p);
            if (r.startsWith("成功")) return r;
        } catch (Throwable t) {
            Log.e("InputController", "monkey 启动失败", t);
        }
        // 最后一招：用系统包管理查启动 Activity 再 am start
        try {
            String act = resolveLauncher(p);
            if (act.length() > 0) {
                return run("am start -n " + Cmd.quote(act), "已启动 " + act);
            }
        } catch (Throwable t) {
            Log.e("InputController", "解析启动 Activity 失败", t);
        }
        return Cmd.fail("无法启动 " + p + "（包名可能不对，或应用被禁用）");
    }

    /** 用 cmd package resolve-activity 找 LAUNCHER Activity，返回 "pkg/activity"。 */
    static String resolveLauncher(String pkg) {
        try {
            com.dsh.agent.shizuku.Shell.Result r = Cmd.sh(
                    "cmd package resolve-activity --brief -c android.intent.category.LAUNCHER " + pkg, 10, false);
            String out = Cmd.out(r);
            String[] lines = out.split("\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                if (line.indexOf('/') > 0 && !line.startsWith("priority=") && !line.startsWith("No activity")) {
                    return line;
                }
            }
        } catch (Throwable t) {
            Log.e("InputController", "resolveLauncher 失败", t);
        }
        return "";
    }

    /** 强制停止应用。 */
    public static boolean forceStop(String pkg) {
        return forceStopDetail(pkg).startsWith("成功");
    }

    static String forceStopDetail(String pkg) {
        if (pkg == null || pkg.trim().length() == 0) return Cmd.fail("包名为空");
        try {
            return run("am force-stop " + pkg.trim(), "已停止 " + pkg.trim());
        } catch (Throwable t) {
            return Cmd.fail("停止应用失败：" + msg(t));
        }
    }

    /** 用 VIEW intent 打开链接。 */
    public static boolean openUrl(String url) {
        return openUrlDetail(url).startsWith("成功");
    }

    static String openUrlDetail(String url) {
        if (url == null || url.trim().length() == 0) return Cmd.fail("链接为空");
        String u = url.trim();
        if (!u.startsWith("http://") && !u.startsWith("https://") && !u.contains("://")) {
            u = "https://" + u;
        }
        try {
            // 引号包裹避免 & 等被 shell 吃掉
            return run("am start -a android.intent.action.VIEW -d " + Cmd.quote(u), "已打开链接 " + Cmd.truncate(u, 80));
        } catch (Throwable t) {
            return Cmd.fail("打开链接失败：" + msg(t));
        }
    }

    // ---------------------------------------------------------------- 滚动

    /**
     * 按屏幕比例滚动。direction：up/down/left/right（还有 top/bottom 表示滚到顶部/底部）。
     */
    public static boolean scroll(int direction) {
        return scrollDetail(dirName(direction)).startsWith("成功");
    }

    public static boolean scroll(String direction) {
        return scrollDetail(direction).startsWith("成功");
    }

    /** 兼容契约里的 int 版本：0=up 1=down 2=left 3=right。 */
    static String dirName(int d) {
        switch (d) {
            case 0: return "up";
            case 1: return "down";
            case 2: return "left";
            case 3: return "right";
            default: return "down";
        }
    }

    static String scrollDetail(String direction) {
        String d = direction == null ? "down" : direction.trim().toLowerCase(Locale.US);
        int[] size = Cmd.screenSize();
        int w = size[0];
        int h = size[1];
        int cx = w / 2;
        int cy = h / 2;
        int dx = (int) (w * 0.30);
        int dy = (int) (h * 0.30);
        int x1, y1, x2, y2;
        if (d.startsWith("up")) {
            x1 = cx; y1 = cy; x2 = cx; y2 = cy + dy;
        } else if (d.startsWith("down")) {
            x1 = cx; y1 = cy; x2 = cx; y2 = cy - dy;
        } else if (d.startsWith("left")) {
            x1 = cx; y1 = cy; x2 = cx + dx; y2 = cy;
        } else if (d.startsWith("right")) {
            x1 = cx; y1 = cy; x2 = cx - dx; y2 = cy;
        } else if (d.startsWith("top")) {
            // 连续下滑 3 次回到顶部
            for (int i = 0; i < 3; i++) {
                swipeDetail(w / 2, (int) (h * 0.25), w / 2, (int) (h * 0.85), 220);
                ScreenReader.sleep(120);
            }
            return Cmd.success("已滚动到顶部");
        } else if (d.startsWith("bottom")) {
            for (int i = 0; i < 3; i++) {
                swipeDetail(w / 2, (int) (h * 0.85), w / 2, (int) (h * 0.25), 220);
                ScreenReader.sleep(120);
            }
            return Cmd.success("已滚动到底部");
        } else {
            x1 = cx; y1 = cy; x2 = cx; y2 = cy - dy;
        }
        String dirCn = d.startsWith("up") ? "向上" : d.startsWith("down") ? "向下"
                : d.startsWith("left") ? "向左" : d.startsWith("right") ? "向右" : d;
        return swipeDetail(x1, y1, x2, y2, 300).replace("已滑动", "已滚动" + dirCn);
    }

    // ---------------------------------------------------------------- 截图

    /** 截图到指定路径；返回路径（成功）或 null（失败）。 */
    public static String screenshotTo(String path) {
        String r = screenshotDetail(path);
        return r.startsWith("成功") ? path : null;
    }

    static String screenshotDetail(String path) {
        String p = path == null || path.trim().length() == 0
                ? defaultShotPath() : path.trim();
        try {
            com.dsh.agent.shizuku.Shell.Result r = Cmd.sh("screencap -p " + Cmd.quote(p), 20);
            if (!Cmd.ok(r)) {
                return Cmd.fail("截图命令失败：" + Cmd.truncate(Cmd.all(r), 120));
            }
            // 校验文件是否存在且有内容
            com.dsh.agent.shizuku.Shell.Result chk = Cmd.sh("ls -l " + Cmd.quote(p), 8, false);
            String ls = Cmd.all(chk);
            if (Cmd.hasAny(ls, "No such file", "Permission denied")) {
                return Cmd.fail("截图文件未生成（可能没有写权限）：" + p);
            }
            return Cmd.success("截图已保存 " + p);
        } catch (Throwable t) {
            return Cmd.fail("截图失败：" + msg(t));
        }
    }

    /** 默认截图路径：优先 App 外部目录，不行用 /data/local/tmp。 */
    public static String defaultShotPath() {
        try {
            java.io.File dir = com.dsh.agent.core.App.ctx().getExternalFilesDir("shots");
            if (dir != null) {
                if (!dir.exists()) dir.mkdirs();
                return dir.getAbsolutePath() + "/shot_" + System.currentTimeMillis() + ".png";
            }
        } catch (Throwable t) {
            Log.e("InputController", "外部目录不可用", t);
        }
        return "/data/local/tmp/dsh_shot_" + System.currentTimeMillis() + ".png";
    }

    // ---------------------------------------------------------------- 剪贴板

    /** 写入剪贴板：优先 App 自身 ClipData；失败再试 shell 侧 cmd clipboard（多数系统不允许）。 */
    public static boolean writeClipboard(String text) {
        return writeClipboardDetail(text).startsWith("成功");
    }

    static String writeClipboardDetail(String text) {
        String s = text == null ? "" : text;
        try {
            Util.copyToClipboard(s);
            return Cmd.success("已写入剪贴板（" + s.length() + " 字）");
        } catch (Throwable t) {
            Log.e("InputController", "写剪贴板失败", t);
            return Cmd.fail("写剪贴板失败：" + msg(t));
        }
    }

    /** 读剪贴板（需 App 在前台，Android 10+ 仅前台可读）。 */
    public static String readClipboard() {
        try {
            String s = Util.readClipboard();
            return s == null ? "" : s;
        } catch (Throwable t) {
            Log.e("InputController", "读剪贴板失败", t);
            return "";
        }
    }

    // ---------------------------------------------------------------- 通知栏

    /** 展开通知栏（下拉手势）。 */
    public static boolean expandNotifications() {
        int[] size = Cmd.screenSize();
        int w = size[0];
        int h = size[1];
        String a = swipeDetail(w / 2, 5, w / 2, (int) (h * 0.75), 400);
        return a.startsWith("成功");
    }

    // ---------------------------------------------------------------- 内部

    /** 执行并判定：退出码 0 且没有常见失败字样即算成功。 */
    private static String run(String cmd, String successMsg) {
        com.dsh.agent.shizuku.Shell.Result r = Cmd.sh(cmd, T);
        String text = Cmd.all(r);
        if (!Cmd.ok(r) || Cmd.hasAny(text, "Error:", "Exception", "Permission denied", "Unknown command",
                "unable to", "not found", "SecurityException")) {
            return Cmd.fail(Cmd.truncate(text.trim().length() == 0 ? ("exit=" + (r == null ? -1 : r.code)) : text, 200));
        }
        return Cmd.success(successMsg);
    }

    private static String msg(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.getClass().getSimpleName() : m;
    }

    /** 当前环境是否具备执行条件（给 UI 提前禁用按钮）。 */
    public static boolean ready() {
        try {
            return ShizukuGateway.isAlive() && ShizukuGateway.mode() != ShizukuGateway.Mode.NONE;
        } catch (Throwable t) {
            return false;
        }
    }
}
