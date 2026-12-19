package com.dsh.agent.update;

import android.content.Context;
import android.content.SharedPreferences;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Json;
import com.dsh.agent.core.Log;
import com.dsh.agent.store.SecureStore;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 更新检查的本地配置：
 * <ul>
 *   <li>{@code mirror}：GitHub 下载镜像（默认 {@code https://cdn.gh-proxy.org/}）。</li>
 *   <li>{@code accept_prerelease}：是否接受预发布版更新。</li>
 *   <li>{@code update.github_tokens}：可选的 GitHub 令牌列表（经典 PAT / 细粒度 PAT 均可），
 *       按列表轮换使用以提高 GitHub API 的每小时调用上限。密钥放 {@link SecureStore}。</li>
 * </ul>
 */
public final class UpdateConfig {

    private static final String TAG = "UpdateConfig";
    private static final String PREF = "update";
    private static final String K_MIRROR = "mirror";
    private static final String K_PRERELEASE = "accept_prerelease";
    private static final String K_TOKEN_INDEX = "token_index";
    /** SecureStore 里 GitHub 令牌列表的键名（JSON 数组）。 */
    private static final String K_TOKENS = "update.github_tokens";
    /** 旧版单令牌键名，仅用于迁移。 */
    private static final String K_TOKEN_LEGACY = "update.github_token";

    /** 默认下载镜像。 */
    public static final String DEFAULT_MIRROR = "https://cdn.gh-proxy.org/";

    private UpdateConfig() {}

    private static SharedPreferences prefs() {
        try {
            Context c = App.ctx();
            if (c == null) return null;
            return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            Log.e(TAG, "打开 SharedPreferences 失败", t);
            return null;
        }
    }

    /** 当前配置的镜像地址；未设置时返回默认值。 */
    public static String mirror() {
        SharedPreferences p = prefs();
        if (p == null) return DEFAULT_MIRROR;
        try {
            String m = p.getString(K_MIRROR, DEFAULT_MIRROR);
            return m == null ? "" : m.trim();
        } catch (Throwable t) {
            return DEFAULT_MIRROR;
        }
    }

    /** 设置镜像地址；传空串表示不使用镜像（直连 GitHub）。 */
    public static void setMirror(String mirror) {
        SharedPreferences p = prefs();
        if (p == null) return;
        try {
            p.edit().putString(K_MIRROR, mirror == null ? "" : mirror.trim()).apply();
        } catch (Throwable t) {
            Log.e(TAG, "保存镜像地址失败", t);
        }
    }

    public static boolean acceptPrerelease() {
        SharedPreferences p = prefs();
        if (p == null) return false;
        try {
            return p.getBoolean(K_PRERELEASE, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setAcceptPrerelease(boolean accept) {
        SharedPreferences p = prefs();
        if (p == null) return;
        try {
            p.edit().putBoolean(K_PRERELEASE, accept).apply();
        } catch (Throwable t) {
            Log.e(TAG, "保存预发布设置失败", t);
        }
    }

    // ------------------------------------------------------------------ GitHub 令牌（可多个）

    /**
     * 读取令牌列表（去重、保持顺序）。兼容迁移旧的单令牌键。
     * 没有设置时返回空列表。
     */
    public static List<String> tokens() {
        List<String> out = new ArrayList<String>();
        try {
            String raw = SecureStore.get(K_TOKENS, "");
            if (raw != null && raw.trim().length() > 0) {
                try {
                    List<Object> arr = Json.arr(Json.parse(raw));
                    for (int i = 0; i < arr.size(); i++) {
                        Object o = arr.get(i);
                        if (o == null) continue;
                        String t = String.valueOf(o).trim();
                        if (t.length() > 0 && !out.contains(t)) out.add(t);
                    }
                } catch (Throwable ignored) {}
            }
            if (out.isEmpty()) {
                String legacy = SecureStore.get(K_TOKEN_LEGACY, "");
                if (legacy != null && legacy.trim().length() > 0) {
                    out.add(legacy.trim());
                    // 迁移到新键
                    SecureStore.put(K_TOKENS, Json.write(new ArrayList<Object>(out)));
                    SecureStore.remove(K_TOKEN_LEGACY);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "读取 GitHub 令牌失败", t);
        }
        return out;
    }

    /** 覆盖保存令牌列表（自动去重去空）。 */
    public static void setTokens(List<String> tokens) {
        LinkedHashSet<String> clean = new LinkedHashSet<String>();
        if (tokens != null) {
            for (int i = 0; i < tokens.size(); i++) {
                String t = tokens.get(i);
                if (t == null) continue;
                t = t.trim();
                if (t.length() > 0) clean.add(t);
            }
        }
        try {
            if (clean.isEmpty()) {
                SecureStore.remove(K_TOKENS);
            } else {
                List<Object> arr = new ArrayList<Object>(clean);
                SecureStore.put(K_TOKENS, Json.write(arr));
            }
            SecureStore.remove(K_TOKEN_LEGACY);
            setTokenIndex(0);
        } catch (Throwable t) {
            Log.e(TAG, "保存 GitHub 令牌失败", t);
        }
    }

    /** 追加一个令牌（已存在则不变）。 */
    public static void addToken(String token) {
        if (token == null || token.trim().length() == 0) return;
        List<String> list = tokens();
        list.add(token.trim());
        setTokens(list);
    }

    /** 删除指定下标的令牌。 */
    public static void removeToken(int index) {
        List<String> list = tokens();
        if (index < 0 || index >= list.size()) return;
        list.remove(index);
        setTokens(list);
    }

    /** 清空全部令牌。 */
    public static void clearTokens() {
        setTokens(null);
    }

    public static int tokenCount() {
        return tokens().size();
    }

    public static boolean hasToken() {
        return tokenCount() > 0;
    }

    /** 兼容旧 API：返回第一个令牌；没有则空串。 */
    public static String token() {
        List<String> list = tokens();
        return list.isEmpty() ? "" : list.get(0);
    }

    /** 兼容旧 API：用单令牌覆盖列表。 */
    public static void setToken(String token) {
        List<String> list = new ArrayList<String>();
        if (token != null && token.trim().length() > 0) list.add(token.trim());
        setTokens(list);
    }

    /** 当前轮换下标（下次请求从这个令牌开始）。 */
    public static int tokenIndex() {
        SharedPreferences p = prefs();
        if (p == null) return 0;
        try {
            int i = p.getInt(K_TOKEN_INDEX, 0);
            int n = tokenCount();
            if (n <= 0) return 0;
            return i % n;
        } catch (Throwable t) {
            return 0;
        }
    }

    public static void setTokenIndex(int index) {
        SharedPreferences p = prefs();
        if (p == null) return;
        try {
            p.edit().putInt(K_TOKEN_INDEX, Math.max(0, index)).apply();
        } catch (Throwable t) {
            Log.e(TAG, "保存令牌轮换下标失败", t);
        }
    }

    /** 打码显示一个令牌（例如 ghp_ab…wxyz）。 */
    public static String mask(String t) {
        if (t == null || t.trim().length() == 0) return "(空)";
        t = t.trim();
        if (t.length() <= 10) return "…";
        return t.substring(0, 4) + "…" + t.substring(t.length() - 4);
    }

    /** 令牌列表的打码摘要（给 UI 显示）。 */
    public static String maskedTokens() {
        List<String> list = tokens();
        if (list.isEmpty()) return "(未设置，使用匿名请求 60 次/小时)";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) b.append("\n");
            b.append("令牌 ").append(i + 1).append("：").append(mask(list.get(i)));
        }
        return b.toString();
    }
}
