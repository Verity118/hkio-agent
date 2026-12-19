package com.dsh.agent.ui;

import android.content.Context;
import android.content.SharedPreferences;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Log;

/**
 * 「连接服务器」卡片里两个地址的持久化：
 * <ul>
 *   <li>{@code codespace_url}：用户码空间里 DSH WebUI 的地址（GitHub 端口转发，端口 3080）；</li>
 *   <li>{@code public_dsh_url}：公共 DSH WebUI 的地址（默认为空，需要在卡片里填写）。</li>
 * </ul>
 */
public final class ConnectionConfig {

    private static final String TAG = "ConnectionConfig";
    private static final String PREF = "connection";
    private static final String K_CODESPACE = "codespace_url";
    private static final String K_PUBLIC_DSH = "public_dsh_url";

    /**
     * 默认码空间的 DSH WebUI 地址（GitHub Codespaces 端口转发：<codespace>-<port>.app.github.dev）。
     * 带 DSH 的登录 token（?token=...），首次打开会自动种 cookie；token 每次重启 DSH 会变。
     */
    public static final String DEFAULT_CODESPACE =
            "https://stunning-space-meme-gxx7x57pj6q5fvxw5-3080.app.github.dev/?token=IPkCziirpySik8HhmaEsnhbOrKuRGxLT-Qy8XF8YZc8";

    /** 默认公共 DSH WebUI（与码空间 WebUI 相同；用户可在卡片里改）。 */
    public static final String DEFAULT_PUBLIC_DSH = DEFAULT_CODESPACE;

    private ConnectionConfig() {}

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

    public static String codespaceUrl() {
        SharedPreferences p = prefs();
        if (p == null) return DEFAULT_CODESPACE;
        try {
            String s = p.getString(K_CODESPACE, DEFAULT_CODESPACE);
            return s == null ? DEFAULT_CODESPACE : s.trim();
        } catch (Throwable t) {
            return DEFAULT_CODESPACE;
        }
    }

    public static void setCodespaceUrl(String url) {
        SharedPreferences p = prefs();
        if (p == null) return;
        try {
            p.edit().putString(K_CODESPACE, url == null ? "" : url.trim()).apply();
        } catch (Throwable t) {
            Log.e(TAG, "保存码空间地址失败", t);
        }
    }

    public static String publicDshUrl() {
        SharedPreferences p = prefs();
        if (p == null) return DEFAULT_PUBLIC_DSH;
        try {
            String s = p.getString(K_PUBLIC_DSH, DEFAULT_PUBLIC_DSH);
            return s == null ? DEFAULT_PUBLIC_DSH : s.trim();
        } catch (Throwable t) {
            return DEFAULT_PUBLIC_DSH;
        }
    }

    public static void setPublicDshUrl(String url) {
        SharedPreferences p = prefs();
        if (p == null) return;
        try {
            p.edit().putString(K_PUBLIC_DSH, url == null ? "" : url.trim()).apply();
        } catch (Throwable t) {
            Log.e(TAG, "保存公共 DSH 地址失败", t);
        }
    }
}
