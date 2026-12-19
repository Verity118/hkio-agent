package com.dsh.agent.gateway;

import android.content.Context;
import android.content.SharedPreferences;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Log;
import com.dsh.agent.llm.Message;

import java.util.List;

/**
 * 本地网关的默认 system 提示词（可选，默认关闭）。
 *
 * <p>规则：请求里带了任何非空 system 消息就完全不动；只有一条都没有、
 * 并且用户显式打开了开关，才在开头补一句。配置与 {@link GatewayConfig}
 * 共用 SharedPreferences("gateway")，键名 {@code prompt.enabled} / {@code prompt.system}。</p>
 */
public final class GatewayPrompt {

    private static final String TAG = "GatewayPrompt";

    /** 「补默认 system」开关。 */
    public static final String K_ENABLED = "prompt.enabled";
    /** 默认 system 正文。 */
    public static final String K_SYSTEM = "prompt.system";

    /** 默认文案；只有开关打开时才生效。 */
    public static final String DEFAULT_SYSTEM =
            "You are a helpful assistant running inside Hkio Agent on Android. "
                    + "Answer concisely and in the user's language.";

    private GatewayPrompt() {
    }

    /** 是否启用补默认 system（默认 false）。 */
    public static boolean isEnabled() {
        SharedPreferences p = prefsOrNull();
        if (p == null) return false;
        try {
            return p.getBoolean(K_ENABLED, false);
        } catch (Throwable t) {
            Log.e(TAG, "读取 prompt.enabled 失败", t);
            return false;
        }
    }

    public static void setEnabled(boolean on) {
        SharedPreferences p = prefsOrNull();
        if (p == null) return;
        try {
            if (!p.edit().putBoolean(K_ENABLED, on).commit()) Log.e(TAG, "写入 prompt.enabled 失败", null);
        } catch (Throwable t) {
            Log.e(TAG, "写入 prompt.enabled 异常", t);
        }
    }

    /** 当前默认 system 正文（空串 = 用 {@link #DEFAULT_SYSTEM}）。 */
    public static String system() {
        SharedPreferences p = prefsOrNull();
        String s = "";
        if (p != null) {
            try {
                s = p.getString(K_SYSTEM, "");
            } catch (Throwable t) {
                Log.e(TAG, "读取 prompt.system 失败", t);
            }
        }
        s = s == null ? "" : s.trim();
        return s.length() == 0 ? DEFAULT_SYSTEM : s;
    }

    public static void setSystem(String text) {
        SharedPreferences p = prefsOrNull();
        if (p == null) return;
        try {
            if (!p.edit().putString(K_SYSTEM, text == null ? "" : text).commit()) {
                Log.e(TAG, "写入 prompt.system 失败", null);
            }
        } catch (Throwable t) {
            Log.e(TAG, "写入 prompt.system 异常", t);
        }
    }

    /**
     * 按需把默认 system 插到最前面。
     *
     * @return 实际插入的文本；未插入返回空串（调用方可用于日志）
     */
    public static String apply(List<Message> msgs) {
        if (msgs == null || !isEnabled()) return "";
        for (int i = 0; i < msgs.size(); i++) {
            Message m = msgs.get(i);
            if (m != null && m.isSystem() && m.textOrEmpty().trim().length() > 0) return "";
        }
        String sys = system();
        if (sys.length() == 0) return "";
        msgs.add(0, Message.sys(sys));
        return sys;
    }

    private static SharedPreferences prefsOrNull() {
        try {
            Context c = App.ctx();
            if (c == null) return null;
            return c.getSharedPreferences(GatewayConfig.PREF, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            Log.e(TAG, "打开 SharedPreferences 失败", t);
            return null;
        }
    }
}
