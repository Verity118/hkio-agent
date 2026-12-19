package com.dsh.agent.gateway;

import android.content.Context;
import android.content.SharedPreferences;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Log;
import com.dsh.agent.store.SecureStore;

import java.security.SecureRandom;

/**
 * 本地 OpenAI 兼容网关的配置。
 *
 * <p>普通字段存 SharedPreferences("gateway")；API Key 只进
 * {@link SecureStore}（key 名 {@code "gateway.key"}），明文不落 Prefs。
 * 同一个 SharedPreferences 文件里还有 {@link GatewayPrompt} 的两个键
 * （{@code prompt.enabled} / {@code prompt.system}），本类 save() 只写自己的键，
 * 不会把它们清掉。</p>
 *
 * <p>默认值：端口 8080、只绑 127.0.0.1、要求 Key（Key 随机生成，32 位）。</p>
 */
public final class GatewayConfig {

    private static final String TAG = "GatewayConfig";

    /** SharedPreferences 文件名（与 GatewayPrompt 共用）。 */
    public static final String PREF = "gateway";
    /** SecureStore 里 API Key 的键名。 */
    public static final String K_API_KEY = "gateway.key";

    private static final String K_PORT = "port";
    private static final String K_ENABLED = "enabled";
    private static final String K_REQUIRE_KEY = "requireKey";
    private static final String K_ALLOW_LAN = "allowLan";
    private static final String K_MODEL = "defaultModelId";

    public static final int DEFAULT_PORT = 8080;
    public static final int MIN_PORT = 1024;
    public static final int MAX_PORT = 65535;
    /** 随机 Key 位数。 */
    public static final int KEY_LEN = 32;

    private static final char[] ALPHABET =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".toCharArray();

    // ------------------------------------------------------------------ 字段

    /** 监听端口（1024–65535）。 */
    public int port = DEFAULT_PORT;
    /** 是否启用（start/stop 会同步维护该值）。 */
    public boolean enabled = false;
    /** 是否校验 Authorization: Bearer &lt;key&gt;。 */
    public boolean requireKey = true;
    /** 当前 Key；读写走 SecureStore。 */
    public String apiKey = "";
    /** 是否允许局域网访问（false = 只绑 127.0.0.1）。 */
    public boolean allowLan = false;
    /** 请求里 model 为别名或空时优先落到这个配置 id；空则用 ModelStore.activeId()。 */
    public String defaultModelId = "";

    public GatewayConfig() {
    }

    // ------------------------------------------------------------------ 读写

    /** 从磁盘加载（失败一律回落默认值，不抛异常）。返回 this 方便链式。 */
    public GatewayConfig load() {
        SharedPreferences p = prefsOrNull();
        if (p != null) {
            try {
                port = p.getInt(K_PORT, DEFAULT_PORT);
                enabled = p.getBoolean(K_ENABLED, false);
                requireKey = p.getBoolean(K_REQUIRE_KEY, true);
                allowLan = p.getBoolean(K_ALLOW_LAN, false);
                defaultModelId = nz(p.getString(K_MODEL, ""));
            } catch (Throwable t) {
                Log.e(TAG, "读取网关配置失败，使用默认值", t);
            }
        }
        String k = "";
        try {
            k = nz(SecureStore.get(K_API_KEY, ""));
        } catch (Throwable t) {
            Log.e(TAG, "读取网关 Key 失败（将重新生成）", t);
        }
        apiKey = k;
        normalizePort();
        if (requireKey) ensureKey();
        return this;
    }

    /** 新建一个已加载的配置。 */
    public static GatewayConfig read() {
        return new GatewayConfig().load();
    }

    /** 写回磁盘；apiKey 写 SecureStore。 */
    public void save() {
        normalizePort();
        SharedPreferences p = prefsOrNull();
        if (p != null) {
            try {
                SharedPreferences.Editor ed = p.edit();
                ed.putInt(K_PORT, port);
                ed.putBoolean(K_ENABLED, enabled);
                ed.putBoolean(K_REQUIRE_KEY, requireKey);
                ed.putBoolean(K_ALLOW_LAN, allowLan);
                ed.putString(K_MODEL, nz(defaultModelId));
                if (!ed.commit()) Log.e(TAG, "提交网关配置失败", null);
            } catch (Throwable t) {
                Log.e(TAG, "保存网关配置失败", t);
            }
        } else {
            Log.e(TAG, "保存网关配置失败：App.ctx() 不可用", null);
        }
        String k = nz(apiKey).trim();
        if (k.length() > 0) persistKey(k);
    }

    // ------------------------------------------------------------------ Key

    /** 没有 Key 就生成 32 位随机 Key 并保存；已有则原样返回（不会每次换 Key）。 */
    public String ensureKey() {
        String k = nz(apiKey).trim();
        if (k.length() > 0) {
            apiKey = k;
            return k;
        }
        k = randomKey(KEY_LEN);
        apiKey = k;
        persistKey(k);
        Log.d(TAG, "已生成网关 Key " + maskedKey());
        return k;
    }

    /** 打码后的 Key（给 UI 显示，例如 {@code abcd12…wxyz}）。 */
    public String maskedKey() {
        String k = nz(apiKey);
        if (k.length() == 0) return "(未生成)";
        if (k.length() <= 10) return k.substring(0, Math.max(1, k.length() / 2)) + "…";
        return k.substring(0, 6) + "…" + k.substring(k.length() - 4);
    }

    private static void persistKey(String k) {
        try {
            SecureStore.put(K_API_KEY, k);
        } catch (Throwable t) {
            Log.e(TAG, "SecureStore.put 失败，Key 只保留在内存", t);
        }
    }

    private static String randomKey(int n) {
        SecureRandom r = new SecureRandom();
        char[] out = new char[n];
        for (int i = 0; i < n; i++) out[i] = ALPHABET[r.nextInt(ALPHABET.length)];
        return new String(out);
    }

    // ------------------------------------------------------------------ 便捷

    /** 绑定的地址：allowLan → 0.0.0.0，否则 127.0.0.1。 */
    public String bindHost() {
        return allowLan ? "0.0.0.0" : "127.0.0.1";
    }

    /** 客户端该填的 Base URL。 */
    public String baseUrl() {
        return "http://127.0.0.1:" + port + "/v1";
    }

    /** 给 UI 的一行摘要。 */
    public String summary() {
        return baseUrl()
                + (allowLan ? " · 局域网" : " · 仅本机")
                + (requireKey ? " · 需要 Key" : " · 免 Key");
    }

    public void normalizePort() {
        if (port < MIN_PORT || port > MAX_PORT) {
            Log.d(TAG, "端口 " + port + " 非法，回落 " + DEFAULT_PORT);
            port = DEFAULT_PORT;
        }
    }

    private static SharedPreferences prefsOrNull() {
        try {
            Context c = App.ctx();
            if (c == null) return null;
            return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            Log.e(TAG, "打开 SharedPreferences 失败", t);
            return null;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    @Override
    public String toString() {
        return summary();
    }
}
