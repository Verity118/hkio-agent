package com.dsh.agent.llm;

import android.content.Context;
import android.content.SharedPreferences;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Json;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.store.SecureStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 模型配置存储。
 * <p>
 * 列表（除 apiKey 外）以 JSON 字符串存进 SharedPreferences("models")，apiKey 单独进
 * {@link SecureStore}，key 为 {@code "llm.key." + id}，明文不落 Prefs。
 * <p>
 * 列表为空时 {@link #list()} / {@link #active()} / {@link #get(String)} 会返回一个内置示例配置
 * （OpenAI 兼容 / https://api.openai.com/v1 / gpt-4o-mini），但**不会**自动写库；
 * 用户点开模型页保存后才真正落盘。
 */
public final class ModelStore {

    private static final String PREF = "models";
    private static final String K_LIST = "list";
    private static final String K_ACTIVE = "activeId";
    private static final String KEY_PREFIX = "llm.key.";

    /** 内置示例配置的固定 id，方便 UI 判断「这是示例，还没存」。 */
    public static final String SAMPLE_ID = "builtin-sample";

    private ModelStore() {}

    // ------------------------------------------------------------------ 基础

    private static SharedPreferences prefs() {
        Context c = App.ctx();
        if (c == null) throw new IllegalStateException("App.ctx() 不可用，模型库尚未初始化");
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static String secureKey(String id) {
        return KEY_PREFIX + (id == null ? "" : id);
    }

    /** 保密字段：读失败不让整个列表崩。 */
    private static String readKey(String id) {
        try {
            return SecureStore.get(secureKey(id), "");
        } catch (Throwable t) {
            Log.e("ModelStore", "SecureStore.get failed id=" + id, t);
            return "";
        }
    }

    private static void writeKey(String id, String key) {
        try {
            if (key == null || key.length() == 0) SecureStore.remove(secureKey(id));
            else SecureStore.put(secureKey(id), key);
        } catch (Throwable t) {
            Log.e("ModelStore", "SecureStore.put failed id=" + id, t);
        }
    }

    private static void dropKey(String id) {
        try {
            SecureStore.remove(secureKey(id));
        } catch (Throwable t) {
            Log.e("ModelStore", "SecureStore.remove failed id=" + id, t);
        }
    }

    // ------------------------------------------------------------------ 内部读写

    /** 真正落盘过的配置（不含示例）。 */
    private static List<ModelConfig> load() {
        List<ModelConfig> out = new ArrayList<ModelConfig>();
        String raw;
        try {
            raw = prefs().getString(K_LIST, "[]");
        } catch (Throwable t) {
            Log.e("ModelStore", "read list failed", t);
            return out;
        }
        if (raw == null || raw.trim().length() == 0) return out;
        try {
            List<Object> arr = Json.arr(Json.parse(raw));
            for (int i = 0; i < arr.size(); i++) {
                Object o = arr.get(i);
                if (o == null) continue;
                ModelConfig c = ModelConfig.fromJson(Json.write(o));
                if (c == null) continue;
                if (c.id == null || c.id.length() == 0) c.id = Util.uuid();
                c.apiKey = readKey(c.id);
                out.add(c);
            }
        } catch (Throwable t) {
            Log.e("ModelStore", "parse list failed (len=" + raw.length() + ")", t);
        }
        return out;
    }

    private static void persist(List<ModelConfig> items) {
        List<Object> arr = new ArrayList<Object>();
        for (int i = 0; i < items.size(); i++) {
            ModelConfig c = items.get(i);
            if (c == null) continue;
            // toJson 本身不含 apiKey；再拷一份防污染
            arr.add(Json.parse(c.toJson()));
        }
        String json = Json.write(arr);
        SharedPreferences.Editor ed = prefs().edit();
        ed.putString(K_LIST, json);
        if (!ed.commit()) Log.e("ModelStore", "commit list failed", null);
    }

    // ------------------------------------------------------------------ 对外 API

    /** 列表；为空时返回只含示例配置的列表（未落盘）。 */
    public static List<ModelConfig> list() {
        List<ModelConfig> items = load();
        if (items.isEmpty()) {
            items = new ArrayList<ModelConfig>();
            items.add(sample());
        }
        return items;
    }

    /** 是否只有内置示例（UI 可提示「保存后才会被 Agent 使用」）。 */
    public static boolean isOnlySample() {
        List<ModelConfig> real = load();
        return real.isEmpty();
    }

    public static ModelConfig get(String id) {
        if (id == null || id.length() == 0) return null;
        List<ModelConfig> items = load();
        for (int i = 0; i < items.size(); i++) {
            ModelConfig c = items.get(i);
            if (c != null && id.equals(c.id)) return c;
        }
        if (SAMPLE_ID.equals(id)) return sample();
        // 退化：按 name 找一次，方便 UI 传显示名
        for (int i = 0; i < items.size(); i++) {
            ModelConfig c = items.get(i);
            if (c != null && id.equals(c.name)) return c;
        }
        return null;
    }

    /**
     * 有 id 则更新，无 id 则新增（生成 uuid）。
     * apiKey 写 SecureStore；列表 JSON 里不出现明文。
     */
    public static void save(ModelConfig c) {
        if (c == null) return;
        c.clamp();
        if (c.name == null || c.name.trim().length() == 0) {
            c.name = (c.model == null || c.model.trim().length() == 0) ? "未命名模型" : c.model;
        }
        List<ModelConfig> items = load();
        // 从示例「另存」时不要复用示例 id，否则用户在示例上点保存会找不到落盘项
        boolean isNew = (c.id == null || c.id.trim().length() == 0) || SAMPLE_ID.equals(c.id);
        if (isNew) c.id = Util.uuid();
        int idx = -1;
        for (int i = 0; i < items.size(); i++) {
            ModelConfig o = items.get(i);
            if (o != null && c.id.equals(o.id)) {
                idx = i;
                break;
            }
        }
        boolean wasEmpty = items.isEmpty();
        if (idx >= 0) items.set(idx, c.copy());
        else items.add(c.copy());
        persist(items);
        writeKey(c.id, c.apiKey);
        // 第一个模型自动成为主模型
        String act = activeIdRaw();
        if (wasEmpty || act == null || act.length() == 0 || SAMPLE_ID.equals(act)) {
            setActiveId(c.id);
        }
        Log.d("ModelStore", "saved " + c.describe() + " (new=" + (idx < 0) + ", id=" + c.id + ")");
    }

    /** 删除配置：列表 + 安全存储 + 主模型指针（若指向它则回落到第一个）。 */
    public static void delete(String id) {
        if (id == null || id.length() == 0) return;
        List<ModelConfig> items = load();
        ModelConfig removed = null;
        for (int i = 0; i < items.size(); i++) {
            ModelConfig c = items.get(i);
            if (c != null && id.equals(c.id)) {
                removed = items.remove(i);
                break;
            }
        }
        persist(items);
        dropKey(id);
        if (id.equals(activeIdRaw())) {
            String next = items.isEmpty() ? "" : items.get(0).id;
            setActiveId(next);
        }
        Log.d("ModelStore", "deleted id=" + id + (removed == null ? " (not found)" : ""));
    }

    /** 主模型 id；未设置或失效时回落到列表第一个；列表为空返回示例 id。 */
    public static String activeId() {
        String act = activeIdRaw();
        List<ModelConfig> items = load();
        if (items.isEmpty()) return SAMPLE_ID;
        if (act != null && act.length() > 0 && !SAMPLE_ID.equals(act)) {
            for (int i = 0; i < items.size(); i++) {
                ModelConfig c = items.get(i);
                if (c != null && act.equals(c.id)) return act;
            }
        }
        return items.get(0).id;
    }

    public static void setActiveId(String id) {
        String v = id == null ? "" : id;
        SharedPreferences.Editor ed = prefs().edit();
        ed.putString(K_ACTIVE, v);
        if (!ed.commit()) Log.e("ModelStore", "commit activeId failed", null);
        Log.d("ModelStore", "activeId=" + v);
    }

    private static String activeIdRaw() {
        try {
            String s = prefs().getString(K_ACTIVE, "");
            return s == null ? "" : s;
        } catch (Throwable t) {
            Log.e("ModelStore", "read activeId failed", t);
            return "";
        }
    }

    /** Agent 用的主模型配置（一定非 null；没有配置就是示例）。 */
    public static ModelConfig active() {
        String id = activeId();
        ModelConfig c = get(id);
        if (c != null) return c;
        List<ModelConfig> items = load();
        if (!items.isEmpty()) return items.get(0);
        return sample();
    }

    /** 内置示例：OpenAI 兼容 / api.openai.com/v1 / gpt-4o-mini，key 空。不写库。 */
    public static ModelConfig sample() {
        ModelConfig c = new ModelConfig();
        c.id = SAMPLE_ID;
        c.name = "示例 · OpenAI 兼容";
        c.provider = Provider.OPENAI_COMPATIBLE_CHAT;
        c.baseUrl = "https://api.openai.com/v1";
        c.model = "gpt-4o-mini";
        c.apiKey = "";
        c.systemPrompt = "";
        c.temperature = 0.7;
        c.maxTokens = 2048;
        c.stream = true;
        c.timeoutSec = 120;
        return c;
    }

    /** 全部（含示例的）配置，按名称排序；示例排最后。给「模型」页列表用。 */
    public static List<ModelConfig> listForUi() {
        final List<ModelConfig> real = load();
        Collections.sort(real, new java.util.Comparator<ModelConfig>() {
            public int compare(ModelConfig a, ModelConfig b) {
                String x = a == null || a.name == null ? "" : a.name;
                String y = b == null || b.name == null ? "" : b.name;
                return x.compareToIgnoreCase(y);
            }
        });
        if (real.isEmpty()) real.add(sample());
        return real;
    }

    /** 把主模型换成指定 provider 的默认地址（表单里切换「兼容形式」时用）。 */
    public static void applyProviderDefaults(ModelConfig c) {
        if (c == null || c.provider == null) return;
        if (c.baseUrl == null || c.baseUrl.trim().length() == 0) {
            c.baseUrl = LlmFactory.defaultBaseUrl(c.provider);
        }
        if (c.model == null || c.model.trim().length() == 0) {
            c.model = LlmFactory.suggestModel(c.provider);
        }
    }

    /** 调试：当前有几个配置（含 key 是否已存）。 */
    public static String debugSummary() {
        List<ModelConfig> items = load();
        Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        m.put("count", Integer.valueOf(items.size()));
        m.put("activeId", activeId());
        List<Object> arr = new ArrayList<Object>();
        for (int i = 0; i < items.size(); i++) arr.add(items.get(i).describe());
        m.put("items", arr);
        return Json.write(m);
    }
}
