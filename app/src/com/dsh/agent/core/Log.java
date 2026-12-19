package com.dsh.agent.core;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 全局环形日志缓冲：内存里保留最近 {@link #MAX} 条，同时写 android.util.Log。
 *
 * <p>行格式：{@code [HH:mm:ss] D/Tag 正文}。多行正文（异常栈等）原样保留，
 * 一条日志算一个槽位。</p>
 *
 * <p>全程线程安全：缓冲由一把私有锁保护，时间戳格式走 ThreadLocal。
 * 除了写 logcat，也会回调调用方传入的 {@link Sink}（供「实时日志」面板用）。</p>
 */
public final class Log {

    /** 环形缓冲最多保留的条数。 */
    public static final int MAX = 3000;

    /** 实时日志输出口；由调用方提供，可为 null。 */
    public interface Sink {
        void onLog(String line);
    }

    private static final Object LOCK = new Object();
    private static final ArrayDeque<String> RING = new ArrayDeque<String>(256);

    /** 单条日志正文上限，防止把超大 payload 塞进内存。 */
    private static final int MAX_ENTRY_CHARS = 8000;
    /** logcat 单条上限约 4K，超了就切片写。 */
    private static final int LOGCAT_CHUNK = 3500;

    private static final ThreadLocal<SimpleDateFormat> FMT = new ThreadLocal<SimpleDateFormat>() {
        @Override
        protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("HH:mm:ss", Locale.US);
        }
    };

    private Log() {}

    // ------------------------------------------------------------------ 写入

    /**
     * 追加一条 INFO 日志，并回调 sink。
     * sink 抛异常不影响主流程。
     */
    public static void add(Sink sink, String tag, String msg) {
        append('I', sink, tag, msg, null);
    }

    /** 调试日志。 */
    public static void d(String tag, String msg) {
        append('D', null, tag, msg, null);
    }

    /** 错误日志；t 可为 null。 */
    public static void e(String tag, String msg, Throwable t) {
        append('E', null, tag, msg, t);
    }

    // ------------------------------------------------------------------ 读取

    /** 全量导出（按时间顺序，每行一条），给「导出日志」用。 */
    public static String dump() {
        List<String> all = snapshot(0);
        StringBuilder sb = new StringBuilder(64 * all.size());
        for (int i = 0; i < all.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(all.get(i));
        }
        return sb.toString();
    }

    /** 清空缓冲（不影响 logcat）。 */
    public static void clear() {
        synchronized (LOCK) {
            RING.clear();
        }
    }

    /** 最近 n 条（按时间顺序，最旧的在前）。 */
    public static List<String> recent(int n) {
        if (n <= 0) return Collections.emptyList();
        return snapshot(n);
    }

    // ------------------------------------------------------------------ 内部

    /** 取最后 keep 条；keep<=0 表示全量。返回的是副本，可安全在锁外使用。 */
    private static List<String> snapshot(int keep) {
        synchronized (LOCK) {
            int size = RING.size();
            int skip = (keep <= 0 || keep >= size) ? 0 : (size - keep);
            int cap = size - skip;
            ArrayList<String> out = new ArrayList<String>(Math.max(cap, 0));
            int i = 0;
            for (String line : RING) {
                if (i++ < skip) continue;
                out.add(line);
            }
            return out;
        }
    }

    private static void append(char level, Sink sink, String tag, String msg, Throwable t) {
        final String tg = (tag == null || tag.length() == 0) ? "App" : tag;
        String body = msg == null ? "" : msg;
        if (t != null) {
            String st = stackTrace(t);
            if (body.length() > 0) body = body + '\n' + st;
            else body = st;
        }
        int rawLen = body.length();
        if (rawLen > MAX_ENTRY_CHARS) {
            body = body.substring(0, MAX_ENTRY_CHARS) + "…(已截断 " + (rawLen - MAX_ENTRY_CHARS) + " 字)";
        }

        String line = stamp() + " " + level + "/" + tg + " " + body;

        synchronized (LOCK) {
            RING.addLast(line);
            while (RING.size() > MAX) RING.removeFirst();
        }

        toLogcat(level, tg, msg == null ? "" : msg, t);

        if (sink != null) {
            try {
                sink.onLog(line);
            } catch (Throwable ignored) {
                // sink 是外部代码，不能影响日志写入
            }
        }
    }

    private static String stamp() {
        SimpleDateFormat f = FMT.get();
        return "[" + (f == null ? "" : f.format(new Date())) + "]";
    }

    private static String stackTrace(Throwable t) {
        try {
            StringWriter sw = new StringWriter(512);
            PrintWriter pw = new PrintWriter(sw);
            t.printStackTrace(pw);
            pw.flush();
            return sw.toString().trim();
        } catch (Throwable ignored) {
            return t.getClass().getName() + ": " + t.getMessage();
        }
    }

    private static void toLogcat(char level, String tag, String msg, Throwable t) {
        try {
            String body = msg == null ? "" : msg;
            int n = body.length();
            int i = 0;
            do {
                int end = Math.min(n, i + LOGCAT_CHUNK);
                String chunk = body.substring(i, end);
                Throwable first = (i == 0) ? t : null;
                switch (level) {
                    case 'D':
                        android.util.Log.d(tag, chunk);
                        break;
                    case 'E':
                        android.util.Log.e(tag, chunk, first);
                        break;
                    default:
                        android.util.Log.i(tag, chunk);
                        break;
                }
                i = end;
            } while (i < n);
        } catch (Throwable ignored) {
            // android.jar 桩 / logcat 不可用时静默降级，内存缓冲仍然有效
        }
    }
}
