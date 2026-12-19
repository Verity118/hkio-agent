package com.dsh.agent.llm;

import com.dsh.agent.core.Json;
import com.dsh.agent.core.Log;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条模型配置（可变 POJO，字段公开，方便表单直接绑定）。
 * 序列化走 {@link Json}，不落明文 apiKey（apiKey 由 ModelStore 交给 SecureStore）。
 */
public class ModelConfig {

    public String id = "";
    public String name = "";
    public Provider provider = Provider.OPENAI_CHAT;
    public String baseUrl = "";
    public String apiKey = "";
    public String model = "";
    public String systemPrompt = "";
    public double temperature = 0.7;
    public int maxTokens = 2048;
    public boolean stream = true;
    public Map<String, String> extraHeaders = new LinkedHashMap<String, String>();
    public Map<String, String> extraBody = new LinkedHashMap<String, String>();
    public int timeoutSec = 120;

    public ModelConfig() {
    }

    /** 便捷构造。 */
    public ModelConfig(String id, String name, Provider provider, String baseUrl, String model) {
        this.id = id == null ? "" : id;
        this.name = name == null ? "" : name;
        this.provider = provider == null ? Provider.CUSTOM_BASE_URL : provider;
        this.baseUrl = baseUrl == null ? "" : baseUrl;
        this.model = model == null ? "" : model;
    }

    /** 在拿到 cfg 后先做一次字段兜底（null Map → 空 Map、非法数值 → 默认）。 */
    public void normalize() {
        if (extraHeaders == null) extraHeaders = new LinkedHashMap<String, String>();
        if (extraBody == null) extraBody = new LinkedHashMap<String, String>();
        if (name == null) name = "";
        if (baseUrl == null) baseUrl = "";
        if (apiKey == null) apiKey = "";
        if (model == null) model = "";
        if (systemPrompt == null) systemPrompt = "";
        clamp();
    }

    // ------------------------------------------------------------------ 序列化

    /** 注意：写出去的 JSON 默认不含 apiKey（见 {@link #toJson()}），密钥单独存 SecureStore。 */
    public String toJson() {
        return Json.write(toMap(false));
    }

    /** 含 apiKey 的完整 JSON —— 只在写 SecureStore / 调试导出时用。 */
    public String toJsonWithSecret() {
        return Json.write(toMap(true));
    }

    private Map<String, Object> toMap(boolean withSecret) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id == null ? "" : id);
        m.put("name", name == null ? "" : name);
        m.put("provider", provider == null ? Provider.CUSTOM_BASE_URL.name() : provider.name());
        m.put("baseUrl", baseUrl == null ? "" : baseUrl);
        if (withSecret) m.put("apiKey", apiKey == null ? "" : apiKey);
        m.put("model", model == null ? "" : model);
        m.put("systemPrompt", systemPrompt == null ? "" : systemPrompt);
        m.put("temperature", Double.valueOf(temperature));
        m.put("maxTokens", Integer.valueOf(maxTokens));
        m.put("stream", Boolean.valueOf(stream));
        m.put("extraHeaders", new LinkedHashMap<String, String>(extraHeaders));
        m.put("extraBody", new LinkedHashMap<String, String>(extraBody));
        m.put("timeoutSec", Integer.valueOf(timeoutSec));
        return m;
    }

    public static ModelConfig fromJson(String s) {
        ModelConfig c = new ModelConfig();
        if (s == null || s.trim().length() == 0) return c;
        try {
            Map<String, Object> m = Json.obj(Json.parse(s));
            c.id = nz(Json.str(m, "id", ""));
            c.name = nz(Json.str(m, "name", ""));
            c.provider = Provider.parse(Json.str(m, "provider", ""), Provider.OPENAI_CHAT);
            c.baseUrl = nz(Json.str(m, "baseUrl", ""));
            c.apiKey = nz(Json.str(m, "apiKey", ""));
            c.model = nz(Json.str(m, "model", ""));
            c.systemPrompt = nz(Json.str(m, "systemPrompt", ""));
            c.temperature = dbl(m, "temperature", 0.7);
            c.maxTokens = Json.i(m, "maxTokens", 2048);
            c.stream = Json.b(m, "stream", true);
            c.timeoutSec = Json.i(m, "timeoutSec", 120);
            c.extraHeaders = strMap(m.get("extraHeaders"));
            c.extraBody = strMap(m.get("extraBody"));
            return c;
        } catch (Throwable t) {
            Log.e("ModelConfig", "fromJson failed: " + s, t);
            return c;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static double dbl(Map<String, Object> m, String k, double def) {
        Object v = m == null ? null : m.get(k);
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            try {
                return Double.parseDouble(((String) v).trim());
            } catch (Throwable ignored) {
                return def;
            }
        }
        return def;
    }

    private static Map<String, String> strMap(Object o) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (!(o instanceof Map)) return out;
        Map<?, ?> src = (Map<?, ?>) o;
        for (Map.Entry<?, ?> e : src.entrySet()) {
            if (e.getKey() == null) continue;
            Object v = e.getValue();
            out.put(String.valueOf(e.getKey()), v == null ? "" : String.valueOf(v));
        }
        return out;
    }

    // ------------------------------------------------------------------ 复制 / 展示

    public ModelConfig copy() {
        ModelConfig c = new ModelConfig();
        c.id = id;
        c.name = name;
        c.provider = provider;
        c.baseUrl = baseUrl;
        c.apiKey = apiKey;
        c.model = model;
        c.systemPrompt = systemPrompt;
        c.temperature = temperature;
        c.maxTokens = maxTokens;
        c.stream = stream;
        c.timeoutSec = timeoutSec;
        c.extraHeaders = new LinkedHashMap<String, String>(extraHeaders);
        c.extraBody = new LinkedHashMap<String, String>(extraBody);
        return c;
    }

    /** "name · provider · model"，给列表项显示用。 */
    public String describe() {
        String n = (name == null || name.length() == 0) ? "(未命名)" : name;
        String p = LlmFactory.label(provider);
        String mo = (model == null || model.length() == 0) ? "(默认模型)" : model;
        return n + " · " + p + " · " + mo;
    }

    // ------------------------------------------------------------------ 实用方法

    /** baseUrl 为空时回落到 provider 的默认地址。 */
    public String effectiveBaseUrl() {
        String b = baseUrl == null ? "" : baseUrl.trim();
        if (b.length() == 0) b = LlmFactory.defaultBaseUrl(provider);
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    /** 打码后的 key：sk-ab…cdef；本地服务或空 key 给友好文案。 */
    public String maskedKey() {
        String k = apiKey == null ? "" : apiKey.trim();
        if (k.length() == 0) {
            return provider != null && provider.isLocal() ? "(本地无需 Key)" : "(未设置 Key)";
        }
        if (k.length() <= 8) return "…" + k.substring(Math.max(0, k.length() - 2));
        return k.substring(0, 5) + "…" + k.substring(k.length() - 4);
    }

    /** 是否可用（model 非空，远程 provider 还要求 key 或 baseUrl）。 */
    public boolean isUsable() {
        if (model == null || model.trim().length() == 0) return false;
        if (provider == null) return baseUrl != null && baseUrl.length() > 0;
        if (provider.isLocal()) return true;
        if (apiKey != null && apiKey.trim().length() > 0) return true;
        return baseUrl != null && baseUrl.trim().length() > 0;
    }

    @Override
    public String toString() {
        return describe();
    }

    /** 表单换算：温度限制到 0..2。 */
    public void clamp() {
        if (temperature < 0) temperature = 0;
        if (temperature > 2) temperature = 2;
        if (maxTokens <= 0) maxTokens = 2048;
        if (timeoutSec < 5) timeoutSec = 5;
        if (timeoutSec > 900) timeoutSec = 900;
        if (extraHeaders == null) extraHeaders = new LinkedHashMap<String, String>();
        if (extraBody == null) extraBody = new LinkedHashMap<String, String>();
        if (provider == null) provider = Provider.CUSTOM_BASE_URL;
    }
}
