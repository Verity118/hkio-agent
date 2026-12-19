package com.dsh.agent.automation;

import android.os.Looper;

import com.dsh.agent.core.Log;
import com.dsh.agent.shizuku.Shell;
import com.dsh.agent.shizuku.ShizukuGateway;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 包内辅助类：所有 Shizuku shell 调用的统一入口。
 *
 * <p>约束：绝不能在 UI 线程里跑命令（uiautomator dump / input 都可能卡几百毫秒到几秒），
 * 因此这里统一做线程检查，误用直接抛 IllegalStateException，调用方在 App.io() 里执行即可。</p>
 */
final class Cmd {

    private Cmd() {}

    /** 屏幕尺寸缓存：{w, h}，未知时为 null。 */
    private static volatile int[] sScreen;
    private static final Pattern SIZE = Pattern.compile("(\\d{2,5})\\s*x\\s*(\\d{2,5})");

    // ---------------------------------------------------------------- 执行

    /** 同步执行一条 shell 命令；Shizuku 未就绪直接抛异常（带中文说明）。 */
    static Shell.Result sh(String cmd, int timeoutSec) {
        return sh(cmd, timeoutSec, true);
    }

    /**
     * 同步执行一条 shell 命令。
     *
     * @param requireAlive 是否要求 Shizuku 已连接；读剪贴板之类不依赖它的地方可以传 false
     */
    static Shell.Result sh(String cmd, int timeoutSec, boolean requireAlive) {
        assertBackground();
        if (requireAlive && !shizukuReady()) {
            throw new RuntimeException("Shizuku 未连接（当前模式：" + modeName()
                    + "），请先在「设置」页完成 Shizuku / ADB 授权");
        }
        if (cmd == null || cmd.length() == 0) {
            throw new RuntimeException("命令为空");
        }
        int t = timeoutSec <= 0 ? 15 : timeoutSec;
        Log.d("Cmd", "exec(" + t + "s): " + truncate(cmd, 300));
        Shell.Result r = null;
        try {
            r = Shell.exec(cmd, t);
        } catch (Throwable e) {
            Log.e("Cmd", "Shell.exec 抛异常: " + cmd, e);
            throw new RuntimeException("执行命令失败：" + e.getMessage(), e);
        }
        if (r == null) {
            Log.e("Cmd", "Shell.exec 返回 null: " + cmd, null);
            throw new RuntimeException("执行命令失败：Shell 返回空结果（Shizuku 服务可能已断开）");
        }
        if (r.code != 0) {
            Log.d("Cmd", "exit=" + r.code + " cmd=" + truncate(cmd, 120) + " err=" + truncate(r.err, 300));
        }
        return r;
    }

    static boolean ok(Shell.Result r) {
        return r != null && r.code == 0;
    }

    /** 退出码为 0 且输出里不含常见的失败关键字。 */
    static boolean okAndClean(Shell.Result r, String... failureMarkers) {
        if (!ok(r)) return false;
        return !hasAny(all(r), failureMarkers);
    }

    static String all(Shell.Result r) {
        if (r == null) return "";
        try {
            String s = r.all();
            if (s != null) return s;
        } catch (Throwable ignored) {}
        return (r.out == null ? "" : r.out) + (r.err == null ? "" : ("\n" + r.err));
    }

    static String out(Shell.Result r) {
        return r == null || r.out == null ? "" : r.out;
    }

    // ---------------------------------------------------------------- 环境

    static boolean shizukuReady() {
        try {
            if (!ShizukuGateway.isAlive()) return false;
            return ShizukuGateway.mode() != ShizukuGateway.Mode.NONE;
        } catch (Throwable t) {
            Log.e("Cmd", "读取 Shizuku 状态失败", t);
            return false;
        }
    }

    static String modeName() {
        try {
            ShizukuGateway.Mode m = ShizukuGateway.mode();
            return m == null ? "UNKNOWN" : m.name();
        } catch (Throwable t) {
            return "UNKNOWN";
        }
    }

    /** 当前是否在 UI 线程。Looper 不可用（极少数异常环境）时按「不是 UI 线程」处理。 */
    static boolean isUiThread() {
        try {
            android.os.Looper cur = Looper.myLooper();
            return cur != null && cur == Looper.getMainLooper();
        } catch (Throwable t) {
            return false;
        }
    }

    static void assertBackground() {
        if (isUiThread()) {
            IllegalStateException e = new IllegalStateException(
                    "不能在 UI 线程执行 shell / 界面自动化命令，请放到 App.io() 里执行");
            Log.e("Cmd", "UI 线程调用", e);
            throw e;
        }
    }

    // ---------------------------------------------------------------- 屏幕尺寸

    /** 屏幕像素尺寸 {w, h}；读取失败回退 1080x2160。 */
    static int[] screenSize() {
        int[] s = sScreen;
        if (s != null) return s;
        synchronized (Cmd.class) {
            if (sScreen != null) return sScreen;
            int[] v = readWmSize();
            if (v == null) v = new int[]{1080, 2160};
            sScreen = v;
            return v;
        }
    }

    static void refreshScreenSize() {
        synchronized (Cmd.class) {
            sScreen = null;
        }
    }

    private static int[] readWmSize() {
        try {
            Shell.Result r = sh("wm size", 8, false);
            String text = all(r);
            int[] best = null;
            Matcher m = SIZE.matcher(text);
            while (m.find()) {
                int w = Integer.parseInt(m.group(1));
                int h = Integer.parseInt(m.group(2));
                if (w > 0 && h > 0) best = new int[]{w, h};
            }
            if (best != null) return best;
        } catch (Throwable t) {
            Log.e("Cmd", "wm size 失败", t);
        }
        // 退路：应用自己的显示指标
        try {
            android.util.DisplayMetrics dm = com.dsh.agent.core.App.ctx().getResources().getDisplayMetrics();
            if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
                return new int[]{dm.widthPixels, dm.heightPixels};
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // ---------------------------------------------------------------- 文本工具

    /** shell 单引号转义（URL、路径、任意文本都可用）。 */
    static String quote(String s) {
        if (s == null) return "''";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('\'');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') sb.append("'\\''");
            else sb.append(c);
        }
        sb.append('\'');
        return sb.toString();
    }

    /** XML 属性值转义（给 dumpsys 回退时合成 XML 用）。 */
    static String xmlEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '"': sb.append("&quot;"); break;
                case '\'': sb.append("&apos;"); break;
                default:
                    if (c < 0x20 && c != '\t' && c != '\n') sb.append(' ');
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    static String truncate(String s, int n) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ');
        if (s.length() <= n) return s;
        return s.substring(0, Math.max(0, n)) + "…";
    }

    static boolean hasAny(String s, String... keys) {
        if (s == null || keys == null) return false;
        String low = s.toLowerCase(java.util.Locale.US);
        for (String k : keys) {
            if (k != null && low.contains(k.toLowerCase(java.util.Locale.US))) return true;
        }
        return false;
    }

    /** 给结果文本加统一前缀，避免各处格式不一致。 */
    static String success(String msg) {
        return "成功：" + (msg == null ? "" : msg);
    }

    static String fail(String msg) {
        return "失败：" + (msg == null ? "" : msg);
    }
}
