package com.dsh.agent.ui;

import android.content.Context;
import android.content.SharedPreferences;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Log;

/**
 * 「连接公共 DSH」的本地配置：
 * <ul>
 *   <li>{@code public_dsh_url}：公共 DSH WebUI 地址（GitHub Codespaces 端口转发，端口 3080）；</li>
 *   <li>{@code codespace_name}：可选的码空间名称（{@code gh codespace ssh -c} 用），
 *       留空时从 WebUI 地址的主机名推导（{@code <名称>-3080.app.github.dev}）。</li>
 * </ul>
 */
public final class ConnectionConfig {

    private static final String TAG = "ConnectionConfig";
    private static final String PREF = "connection";
    private static final String K_PUBLIC_DSH = "public_dsh_url";
    private static final String K_CODESPACE_NAME = "codespace_name";
    /** 1.0.7 及更早版本的码空间 WebUI 键名，仅用于迁移到 public_dsh_url。 */
    private static final String K_LEGACY_CODESPACE = "codespace_url";

    /** 默认公共 DSH WebUI（码空间端口转发地址，带 DSH 登录 token；token 每次重启 DSH 会变）。 */
    public static final String DEFAULT_PUBLIC_DSH =
            "https://stunning-space-meme-gxx7x57pj6q5fvxw5-3080.app.github.dev/?token=IPkCziirpySik8HhmaEsnhbOrKuRGxLT-Qy8XF8YZc8";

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

    public static String publicDshUrl() {
        SharedPreferences p = prefs();
        if (p == null) return DEFAULT_PUBLIC_DSH;
        try {
            if (!p.contains(K_PUBLIC_DSH)) {
                // 旧版只有 codespace_url：自动迁移一次，用户之前填的地址不丢。
                String legacy = p.getString(K_LEGACY_CODESPACE, "");
                if (legacy != null && legacy.trim().length() > 0) {
                    p.edit().putString(K_PUBLIC_DSH, legacy.trim()).apply();
                    return legacy.trim();
                }
            }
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

    /** 用户填写的码空间名称；没有填写时返回空串。 */
    public static String codespaceName() {
        SharedPreferences p = prefs();
        if (p == null) return "";
        try {
            String s = p.getString(K_CODESPACE_NAME, "");
            return s == null ? "" : s.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    public static void setCodespaceName(String name) {
        SharedPreferences p = prefs();
        if (p == null) return;
        try {
            p.edit().putString(K_CODESPACE_NAME, name == null ? "" : name.trim()).apply();
        } catch (Throwable t) {
            Log.e(TAG, "保存码空间名称失败", t);
        }
    }

    /**
     * 用于 {@code gh codespace ssh -c} 的码空间名称：优先用户填写的名称；
     * 否则从公共 DSH WebUI 地址的主机名推导（{@code <名称>-<端口>.app.github.dev}）。
     */
    public static String resolvePublicCodespaceName() {
        String name = codespaceName();
        if (name.length() > 0) return name;
        return deriveCodespaceName(publicDshUrl());
    }

    /** 从 {@code https://<name>-<port>.app.github.dev/...} 里取出 {@code <name>}；认不出返回空串。 */
    public static String deriveCodespaceName(String url) {
        if (url == null) return "";
        try {
            String s = url.trim();
            int scheme = s.indexOf("://");
            if (scheme >= 0) s = s.substring(scheme + 3);
            int slash = s.indexOf('/');
            if (slash >= 0) s = s.substring(0, slash);
            int q = s.indexOf('?');
            if (q >= 0) s = s.substring(0, q);
            int at = s.lastIndexOf('@');
            if (at >= 0) s = s.substring(at + 1);
            int colon = s.indexOf(':');
            if (colon >= 0) s = s.substring(0, colon);
            String suffix = ".app.github.dev";
            if (!s.endsWith(suffix)) return "";
            String host = s.substring(0, s.length() - suffix.length());
            int dash = host.lastIndexOf('-');
            if (dash <= 0) return "";
            String port = host.substring(dash + 1);
            if (port.length() == 0) return "";
            for (int i = 0; i < port.length(); i++) {
                if (port.charAt(i) < '0' || port.charAt(i) > '9') return "";
            }
            return host.substring(0, dash);
        } catch (Throwable t) {
            return "";
        }
    }
}
