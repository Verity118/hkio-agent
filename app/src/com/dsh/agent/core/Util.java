package com.dsh.agent.core;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.util.UUID;

/** 通用小工具。纯 Java8 + framework API。 */
public final class Util {

    private Util() {}

    public static int dp(float v) {
        return Math.round(v * App.ctx().getResources().getDisplayMetrics().density);
    }

    public static void toast(final String s) {
        if (s == null) return;
        ui(new Runnable() {
            public void run() {
                try {
                    Toast.makeText(App.ctx(), s, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {}
            }
        });
    }

    public static void toastLong(final String s) {
        if (s == null) return;
        ui(new Runnable() {
            public void run() {
                try {
                    Toast.makeText(App.ctx(), s, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {}
            }
        });
    }

    public static void copyToClipboard(String s) {
        try {
            ClipboardManager cm = (ClipboardManager) App.ctx().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("text", s == null ? "" : s));
        } catch (Throwable t) {
            Log.e("Util", "clipboard set failed", t);
        }
    }

    public static String readClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) App.ctx().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return "";
            ClipData d = cm.getPrimaryClip();
            if (d == null || d.getItemCount() == 0) return "";
            CharSequence cs = d.getItemAt(0).coerceToText(App.ctx());
            return cs == null ? "" : cs.toString();
        } catch (Throwable t) {
            Log.e("Util", "clipboard get failed", t);
            return "";
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public static void ui(Runnable r) {
        if (r == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else MAIN.post(r);
    }

    public static String uuid() {
        return UUID.randomUUID().toString();
    }

    public static String humanTime(long ms) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd HH:mm:ss");
        return f.format(new java.util.Date(ms));
    }

    public static String humanTimeShort(long ms) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm:ss");
        return f.format(new java.util.Date(ms));
    }

    public static String ellipsize(String s, int n) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ');
        if (s.length() <= n) return s;
        return s.substring(0, Math.max(0, n)) + "…";
    }

    public static String bytes(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(java.util.Locale.US, "%.1f KB", n / 1024.0);
        if (n < 1024L * 1024 * 1024) return String.format(java.util.Locale.US, "%.1f MB", n / 1048576.0);
        return String.format(java.util.Locale.US, "%.2f GB", n / 1073741824.0);
    }

    public static boolean atLeast(int api) {
        return Build.VERSION.SDK_INT >= api;
    }

    public static String sdkName() {
        return "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")";
    }

    /** 主线程安全地设置文本。 */
    public static void setText(final android.widget.TextView tv, final String s) {
        if (tv == null) return;
        ui(new Runnable() {
            public void run() { tv.setText(s == null ? "" : s); }
        });
    }
}
