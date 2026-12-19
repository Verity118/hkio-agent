package com.dsh.agent.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 暴露给模型的一个工具（JSON Schema 参数）。
 * {@link #toSchema(Provider)} 只给该 provider 的通用 schema 结构，装进请求体的活由 ChatClient 干。
 */
public class Tool {

    public String name;
    public String description;
    public Map<String, Object> parameters;    // JSON Schema（type=object, properties, required）

    public Tool() {
        this.name = "";
        this.description = "";
        this.parameters = emptySchema();
    }

    public Tool(String name, String description, Map<String, Object> params) {
        this.name = name == null ? "" : name;
        this.description = description == null ? "" : description;
        this.parameters = params == null ? emptySchema() : params;
    }

    public static Map<String, Object> emptySchema() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("type", "object");
        m.put("properties", new LinkedHashMap<String, Object>());
        return m;
    }

    /** 简单参数构造：properties 里塞 {name: {type,description}}，全部可选。 */
    public static Tool of(String name, String description, Map<String, Object> properties) {
        Map<String, Object> schema = new LinkedHashMap<String, Object>();
        schema.put("type", "object");
        schema.put("properties", properties == null ? new LinkedHashMap<String, Object>() : properties);
        return new Tool(name, description, schema);
    }

    /** 加一个参数（链式），返回 this。 */
    public Tool param(String pname, String type, String desc) {
        if (properties() == null) {
            parameters = emptySchema();
        }
        Map<String, Object> prop = new LinkedHashMap<String, Object>();
        prop.put("type", type == null ? "string" : type);
        prop.put("description", desc == null ? "" : desc);
        properties().put(pname, prop);
        return this;
    }

    /** 标记必填（链式）。 */
    public Tool required(String... names) {
        if (names == null || names.length == 0) return this;
        List<Object> req = new ArrayList<Object>();
        for (int i = 0; i < names.length; i++) req.add(names[i]);
        parameters.put("required", req);
        return this;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> properties() {
        Object o = parameters == null ? null : parameters.get("properties");
        if (o instanceof Map) return (Map<String, Object>) o;
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        if (parameters == null) parameters = emptySchema();
        parameters.put("properties", p);
        return p;
    }

    /**
     * 该 provider 的通用工具 schema。
     * <ul>
     *   <li>OpenAI Chat 系：{@code {type:"function", function:{name, description, parameters}}}</li>
     *   <li>OpenAI Responses：{@code {type:"function", name, description, parameters}}</li>
     *   <li>Anthropic：{@code {name, description, input_schema}}</li>
     *   <li>Gemini：{@code {name, description, parameters}}（外层 functionDeclarations 由客户端包）</li>
     * </ul>
     */
    public Map<String, Object> toSchema(Provider p) {
        Provider prov = p == null ? Provider.OPENAI_CHAT : p;
        Map<String, Object> schema = parameters == null ? emptySchema() : parameters;
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        switch (prov) {
            case ANTHROPIC_MESSAGES: {
                m.put("name", name);
                if (description != null && description.length() > 0) m.put("description", description);
                m.put("input_schema", schema);
                return m;
            }
            case GEMINI_GENERATE_CONTENT: {
                m.put("name", name);
                if (description != null && description.length() > 0) m.put("description", description);
                m.put("parameters", cleanForGemini(schema));
                return m;
            }
            case OPENAI_RESPONSES: {
                m.put("type", "function");
                m.put("name", name);
                if (description != null && description.length() > 0) m.put("description", description);
                m.put("parameters", schema);
                return m;
            }
            default: {
                m.put("type", "function");
                Map<String, Object> fn = new LinkedHashMap<String, Object>();
                fn.put("name", name);
                if (description != null && description.length() > 0) fn.put("description", description);
                fn.put("parameters", schema);
                m.put("function", fn);
                return m;
            }
        }
    }

    /** Gemini 的 schema 不接受 additionalProperties 等扩展字段，递归清掉。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> cleanForGemini(Map<String, Object> in) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, Object> e : in.entrySet()) {
            String k = e.getKey();
            if ("additionalProperties".equals(k) || "$schema".equals(k) || "strict".equals(k)) continue;
            Object v = e.getValue();
            if (v instanceof Map) {
                out.put(k, cleanForGemini((Map<String, Object>) v));
            } else if (v instanceof List) {
                List<Object> arr = new ArrayList<Object>();
                List<?> src = (List<?>) v;
                for (int i = 0; i < src.size(); i++) {
                    Object o = src.get(i);
                    if (o instanceof Map) arr.add(cleanForGemini((Map<String, Object>) o));
                    else if (o instanceof String || o instanceof Number || o instanceof Boolean) arr.add(o);
                }
                out.put(k, arr);
            } else if (v == null || v instanceof String || v instanceof Number || v instanceof Boolean) {
                out.put(k, v);
            }
        }
        return out;
    }

    @Override
    public String toString() {
        return name;
    }
}
