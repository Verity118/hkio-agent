package com.dsh.agent.commander;

import android.content.Context;
import android.content.SharedPreferences;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Json;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 命令历史（持久化到 SharedPreferences，最多 {@link #MAX} 条）。
 *
 * <ul>
 *   <li>新的在前（index 0 最新）。</li>
 *   <li>去重：同一条命令再次执行时，删掉旧记录、放到最前面并刷新时间与退出码，
 *       不会出现两条一样的命令。</li>
 *   <li>所有公开方法 synchronized，任何线程可调；Context 未就绪时静默降级为空操作
 *       （只写 Log，不抛异常）。</li>
 *   <li>存的是 JSON 数组（{@code core/Json}，不用 android org.json）。</li>
 * </ul>
 */
public final class CommandHistory {

    private static final String TAG = "CommandHistory";

    /** SharedPreferences 文件名。 */
    private static final String PREFS = "cmd_history";
    /** JSON 数组所在的键。 */
    private static final String KEY = "items";

    /** 最多保留多少条。 */
    public static final int MAX = 200;
    /** 单条命令最多存多少字符（防止有人粘一整段脚本进来）。 */
    private static final int MAX_CMD_CHARS = 4000;

    /** 一条历史记录。 */
    public static final class Entry {
        public final String id;
        public final String cmd;
        public final long ts;
        public final int exitCode;

        Entry(String id, String cmd, long ts, int exitCode) {
            this.id = id == null ? "" : id;
            this.cmd = cmd == null ? "" : cmd;
            this.ts = ts;
            this.exitCode = exitCode;
        }

        /** 给列表展示的一行。 */
        public String oneLine() {
            String c = cmd.replace('\n', ' ').replace('\r', ' ');
            if (c.length() > 80) c = c.substring(0, 80) + "…";
            return c;
        }

        @Override
        public String toString() {
            return oneLine() + "  [" + exitCode + "]";
        }
    }

    private CommandHistory() {}

    // ------------------------------------------------------------------ 写

    /**
     * 记一条命令（退出码未知记 -1）。同命令会去重并提到最前面。
     *
     * @return 写入的记录；命令为空时返回 null
     */
    public static synchronized Entry add(String cmd) {
        return add(cmd, -1);
    }

    /** 记一条命令并带上退出码。命令为空时返回 null（不写）。 */
    public static synchronized Entry add(String cmd, int exitCode) {
        if (cmd == null) return null;
        String c = cmd.trim();
        if (c.length() == 0) return null;
        if (c.length() > MAX_CMD_CHARS) c = c.substring(0, MAX_CMD_CHARS);

        List<Entry> list = load();
        // 去重：先删旧的同命令记录
        for (Iterator<Entry> it = list.iterator(); it.hasNext(); ) {
            Entry e = it.next();
            if (e.cmd.equals(c)) it.remove();
        }
        Entry ne = new Entry(Util.uuid(), c, System.currentTimeMillis(), exitCode);
        list.add(0, ne);
        while (list.size() > MAX) list.remove(list.size() - 1);
        save(list);
        return ne;
    }

    /** 更新一条记录的退出码（执行完成时回填）；找不到就算了。 */
    public static synchronized void setExitCode(String id, int exitCode) {
        if (id == null || id.length() == 0) return;
        List<Entry> list = load();
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            Entry e = list.get(i);
            if (e.id.equals(id)) {
                list.set(i, new Entry(e.id, e.cmd, e.ts, exitCode));
                changed = true;
                break;
            }
        }
        if (changed) save(list);
    }

    /** 删除一条。 */
    public static synchronized boolean remove(String id) {
        if (id == null || id.length() == 0) return false;
        List<Entry> list = load();
        boolean removed = false;
        for (Iterator<Entry> it = list.iterator(); it.hasNext(); ) {
            if (it.next().id.equals(id)) {
                it.remove();
                removed = true;
                break;
            }
        }
        if (removed) save(list);
        return removed;
    }

    /** 清空全部。 */
    public static synchronized void clear() {
        SharedPreferences p = prefs();
        if (p == null) return;
        try {
            p.edit().remove(KEY).apply();
        } catch (Throwable t) {
            Log.e(TAG, "clear failed", t);
        }
        Log.d(TAG, "history cleared");
    }

    // ------------------------------------------------------------------ 读

    /** 全部记录，新的在前（副本，可安全修改）。 */
    public static synchronized List<Entry> list() {
        return new ArrayList<Entry>(load());
    }

    /** 最多 n 条，新的在前。 */
    public static synchronized List<Entry> list(int n) {
        List<Entry> all = load();
        if (n <= 0) return new ArrayList<Entry>();
        if (all.size() <= n) return new ArrayList<Entry>(all);
        return new ArrayList<Entry>(all.subList(0, n));
    }

    /** 按 id 取一条，找不到返回 null。 */
    public static synchronized Entry get(String id) {
        if (id == null) return null;
        for (Entry e : load()) {
            if (e.id.equals(id)) return e;
        }
        return null;
    }

    /** 条数。 */
    public static synchronized int size() {
        return load().size();
    }

    /** 简单的包含匹配（大小写不敏感），新的在前。 */
    public static synchronized List<Entry> search(String keyword) {
        List<Entry> out = new ArrayList<Entry>();
        if (keyword == null) return out;
        String k = keyword.trim().toLowerCase(java.util.Locale.US);
        if (k.length() == 0) return out;
        for (Entry e : load()) {
            if (e.cmd.toLowerCase(java.util.Locale.US).indexOf(k) >= 0) out.add(e);
        }
        return out;
    }

    // ------------------------------------------------------------------ 内部

    private static SharedPreferences prefs() {
        try {
            Context c = App.ctx();
            if (c == null) return null;
            return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            Log.e(TAG, "prefs() failed", t);
            return null;
        }
    }

    private static List<Entry> load() {
        List<Entry> out = new ArrayList<Entry>();
        SharedPreferences p = prefs();
        if (p == null) return out;
        String s;
        try {
            s = p.getString(KEY, "");
        } catch (Throwable t) {
            Log.e(TAG, "load: getString failed", t);
            return out;
        }
        if (s == null || s.length() == 0) return out;
        try {
            Object root = Json.parse(s);
            List<Object> arr = Json.arr(root);
            for (Object o : arr) {
                Map<String, Object> m = Json.obj(o);
                String cmd = Json.str(m, "cmd", "");
                if (cmd == null || cmd.length() == 0) continue;
                String id = Json.str(m, "id", "");
                long ts = Json.l(m, "ts", 0L);
                int code = Json.i(m, "code", -1);
                if (id == null || id.length() == 0) id = Util.uuid();
                out.add(new Entry(id, cmd, ts, code));
            }
        } catch (Throwable t) {
            // 数据损坏：不炸，返回空表，下次写入会覆盖
            Log.e(TAG, "load: 历史数据解析失败，已忽略", t);
            return new ArrayList<Entry>();
        }
        if (out.size() > MAX) {
            return new ArrayList<Entry>(out.subList(0, MAX));
        }
        return out;
    }

    private static void save(List<Entry> list) {
        SharedPreferences p = prefs();
        if (p == null) return;
        List<Object> arr = new ArrayList<Object>();
        int n = Math.min(list.size(), MAX);
        for (int i = 0; i < n; i++) {
            Entry e = list.get(i);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", e.id);
            m.put("cmd", e.cmd);
            m.put("ts", Long.valueOf(e.ts));
            m.put("code", Integer.valueOf(e.exitCode));
            arr.add(m);
        }
        String s;
        try {
            s = Json.write(arr);
        } catch (Throwable t) {
            Log.e(TAG, "save: Json.write failed", t);
            return;
        }
        try {
            p.edit().putString(KEY, s).apply();
        } catch (Throwable t) {
            Log.e(TAG, "save: putString failed", t);
        }
    }

    /** 便于调试：只读导出。 */
    static String dumpForLog() {
        List<Entry> all = list();
        StringBuilder sb = new StringBuilder();
        for (Entry e : all) sb.append(e.ts).append(' ').append(e.oneLine()).append('\n');
        return sb.length() == 0 ? "" : sb.toString();
    }

    /** 不许外部改的空表（内部用）。 */
    static List<Entry> empty() {
        return Collections.emptyList();
    }
}
