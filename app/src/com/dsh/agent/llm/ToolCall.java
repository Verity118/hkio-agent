package com.dsh.agent.llm;

import com.dsh.agent.core.Json;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模型发起的一次工具调用。argumentsJson 是模型原样给的 JSON 字符串（可能非法，执行方负责兜底）。
 */
public class ToolCall {

    public String id;
    public String name;
    public String argumentsJson;

    public ToolCall() {
    }

    public ToolCall(String id, String name, String argumentsJson) {
        this.id = id == null ? "" : id;
        this.name = name == null ? "" : name;
        this.argumentsJson = argumentsJson == null ? "{}" : argumentsJson;
    }

    /** 解析参数为 Map；空/非法一律返回空 Map（不抛）。 */
    public Map<String, Object> args() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String s = argumentsJson == null ? "" : argumentsJson.trim();
        if (s.length() == 0) return out;
        try {
            Object o = Json.parse(s);
            if (o instanceof Map) {
                Map<?, ?> src = (Map<?, ?>) o;
                for (Map.Entry<?, ?> e : src.entrySet()) {
                    if (e.getKey() == null) continue;
                    out.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
        } catch (Throwable ignored) {
            // 模型偶尔给半截 JSON，交给调用方决定怎么提示重试
        }
        return out;
    }

    public boolean hasArgs() {
        String s = argumentsJson == null ? "" : argumentsJson.trim();
        return s.length() > 0 && !"{}".equals(s);
    }

    @Override
    public String toString() {
        return name + "(" + (argumentsJson == null ? "" : argumentsJson) + ")";
    }
}
