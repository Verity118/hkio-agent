package com.dsh.agent.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次对话里的消息。
 * <p>
 * {@link #toWire(Provider)} 只产出「该 provider 的通用 Map 结构」，也就是打开协议差异以后的一条消息：
 * <ul>
 *   <li>OpenAI Chat 系：{@code {role, content, tool_calls?, tool_call_id?}}</li>
 *   <li>OpenAI Responses：{@code {role, content:[{type:"input_text"|"output_text", text}]}}，工具结果用
 *       {@code {type:"function_call_output", call_id, output}}</li>
 *   <li>Anthropic Messages：content 用 block 数组（text / image / tool_use / tool_result）</li>
 *   <li>Gemini generateContent：{@code {role:"user"|"model", parts:[{text}|{functionCall}|{functionResponse}]}}</li>
 * </ul>
 * 真正的 HTTP 组装（system 提取、tools 字段名、SSE 解析）由各 ChatClient 负责。
 */
public class Message {

    public enum Role { SYSTEM, USER, ASSISTANT, TOOL }

    public Role role = Role.USER;
    public String text = "";
    public String reasoning = "";
    public String toolCallId = "";
    public String toolName = "";
    public List<ToolCall> toolCalls;          // assistant 发起
    public String imageBase64 = "";           // 可选多模态（不带 data: 前缀的裸 base64）

    public Message() {
    }

    public Message(Role role, String text) {
        this.role = role;
        this.text = text == null ? "" : text;
    }

    // ------------------------------------------------------------------ 工厂

    public static Message sys(String s) {
        return new Message(Role.SYSTEM, s);
    }

    public static Message user(String s) {
        return new Message(Role.USER, s);
    }

    public static Message assistant(String s) {
        return new Message(Role.ASSISTANT, s);
    }

    public static Message tool(String callId, String name, String content) {
        Message m = new Message(Role.TOOL, content);
        m.toolCallId = callId == null ? "" : callId;
        m.toolName = name == null ? "" : name;
        return m;
    }

    /** assistant 带工具调用（text 可为空）。 */
    public static Message assistantTools(String text, List<ToolCall> calls) {
        Message m = new Message(Role.ASSISTANT, text);
        m.toolCalls = calls;
        return m;
    }

    // ------------------------------------------------------------------ 工具方法

    public boolean isUser() {
        return role == Role.USER;
    }

    public boolean isAssistant() {
        return role == Role.ASSISTANT;
    }

    public boolean isTool() {
        return role == Role.TOOL;
    }

    public boolean isSystem() {
        return role == Role.SYSTEM;
    }

    public boolean hasImage() {
        return imageBase64 != null && imageBase64.trim().length() > 0;
    }

    /** 是否有工具调用。 */
    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }

    /** 干净文本 */
    public String textOrEmpty() {
        return text == null ? "" : text;
    }

    public Message copy() {
        Message m = new Message(role, text);
        m.reasoning = reasoning;
        m.toolCallId = toolCallId;
        m.toolName = toolName;
        m.imageBase64 = imageBase64;
        if (toolCalls != null) {
            m.toolCalls = new ArrayList<ToolCall>(toolCalls.size());
            for (int i = 0; i < toolCalls.size(); i++) {
                ToolCall c = toolCalls.get(i);
                if (c == null) continue;
                m.toolCalls.add(new ToolCall(c.id, c.name, c.argumentsJson));
            }
        }
        return m;
    }

    /**
     * 供各 provider 客户端用的粗略摘要（写日志时避免把整段对话都打出去）。
     */
    public String brief(int max) {
        String s = textOrEmpty().replace('\n', ' ');
        if (s.length() > max) s = s.substring(0, Math.max(0, max)) + "…";
        StringBuilder b = new StringBuilder();
        b.append(role == null ? "?" : role.name()).append(':').append(s);
        if (hasToolCalls()) b.append(" +").append(toolCalls.size()).append("tool");
        if (hasImage()) b.append(" [img]");
        return b.toString();
    }

    // ------------------------------------------------------------------ 协议映射

    /** 该 provider 里本消息对应的角色字符串。 */
    public static String wireRole(Provider p, Role r) {
        if (p == null || r == null) return "user";
        switch (p) {
            case ANTHROPIC_MESSAGES:
                // Anthropic 的 system 不走 messages 数组，这里给 "user" 由客户端提取
                return r == Role.SYSTEM ? "system" : (r == Role.ASSISTANT ? "assistant" : "user");
            case GEMINI_GENERATE_CONTENT:
                if (r == Role.ASSISTANT) return "model";
                if (r == Role.SYSTEM) return "system";
                return "user";
            default:
                if (r == Role.SYSTEM) return "system";
                if (r == Role.ASSISTANT) return "assistant";
                if (r == Role.TOOL) return "tool";
                return "user";
        }
    }

    /** 转成某 provider 的一条 wire 消息。 */
    public Map<String, Object> toWire(Provider p) {
        Provider prov = p == null ? Provider.OPENAI_CHAT : p;
        switch (prov) {
            case ANTHROPIC_MESSAGES:
                return toAnthropic(prov);
            case GEMINI_GENERATE_CONTENT:
                return toGemini(prov);
            case OPENAI_RESPONSES:
                return toResponses(prov);
            default:
                return toOpenAiChat(prov);
        }
    }

    // ---- OpenAI Chat Completions ----
    private Map<String, Object> toOpenAiChat(Provider p) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("role", wireRole(p, role));
        if (role == Role.TOOL) {
            m.put("tool_call_id", toolCallId == null ? "" : toolCallId);
            m.put("content", textOrEmpty());
            if (toolName != null && toolName.length() > 0) m.put("name", toolName);
            return m;
        }
        if (hasImage()) {
            List<Object> parts = new ArrayList<Object>();
            Map<String, Object> tp = new LinkedHashMap<String, Object>();
            tp.put("type", "text");
            tp.put("text", textOrEmpty());
            parts.add(tp);
            Map<String, Object> ip = new LinkedHashMap<String, Object>();
            ip.put("type", "image_url");
            Map<String, Object> url = new LinkedHashMap<String, Object>();
            url.put("url", "data:image/png;base64," + imageBase64.trim());
            ip.put("image_url", url);
            parts.add(ip);
            m.put("content", parts);
        } else {
            m.put("content", textOrEmpty());
        }
        if (hasToolCalls()) {
            List<Object> arr = new ArrayList<Object>();
            for (int i = 0; i < toolCalls.size(); i++) {
                ToolCall c = toolCalls.get(i);
                if (c == null) continue;
                Map<String, Object> co = new LinkedHashMap<String, Object>();
                co.put("id", c.id == null ? "" : c.id);
                co.put("type", "function");
                Map<String, Object> fn = new LinkedHashMap<String, Object>();
                fn.put("name", c.name == null ? "" : c.name);
                fn.put("arguments", c.argumentsJson == null ? "{}" : c.argumentsJson);
                co.put("function", fn);
                arr.add(co);
            }
            m.put("tool_calls", arr);
            if (textOrEmpty().length() == 0) m.put("content", "");
        }
        return m;
    }

    // ---- OpenAI Responses ----
    private Map<String, Object> toResponses(Provider p) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (role == Role.TOOL) {
            m.put("type", "function_call_output");
            m.put("call_id", toolCallId == null ? "" : toolCallId);
            m.put("output", textOrEmpty());
            return m;
        }
        m.put("role", role == Role.ASSISTANT ? "assistant" : (role == Role.SYSTEM ? "system" : "user"));
        String partType = role == Role.ASSISTANT ? "output_text" : "input_text";
        List<Object> content = new ArrayList<Object>();
        if (textOrEmpty().length() > 0) {
            Map<String, Object> t = new LinkedHashMap<String, Object>();
            t.put("type", partType);
            t.put("text", textOrEmpty());
            content.add(t);
        }
        if (hasImage() && role == Role.USER) {
            Map<String, Object> im = new LinkedHashMap<String, Object>();
            im.put("type", "input_image");
            im.put("image_url", "data:image/png;base64," + imageBase64.trim());
            content.add(im);
        }
        if (hasToolCalls()) {
            List<Object> calls = new ArrayList<Object>();
            for (int i = 0; i < toolCalls.size(); i++) {
                ToolCall c = toolCalls.get(i);
                if (c == null) continue;
                Map<String, Object> co = new LinkedHashMap<String, Object>();
                co.put("type", "function_call");
                co.put("call_id", c.id == null ? "" : c.id);
                co.put("name", c.name == null ? "" : c.name);
                co.put("arguments", c.argumentsJson == null ? "{}" : c.argumentsJson);
                calls.add(co);
            }
            m.put("tool_calls", calls);
        }
        m.put("content", content);
        return m;
    }

    // ---- Anthropic Messages ----
    private Map<String, Object> toAnthropic(Provider p) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (role == Role.SYSTEM) {
            // 客户端负责把它提到顶层 system 字段；这里仍给出一致的结构
            m.put("role", "system");
            m.put("content", textOrEmpty());
            return m;
        }
        if (role == Role.TOOL) {
            m.put("role", "user");
            List<Object> blocks = new ArrayList<Object>();
            Map<String, Object> tr = new LinkedHashMap<String, Object>();
            tr.put("type", "tool_result");
            tr.put("tool_use_id", toolCallId == null ? "" : toolCallId);
            tr.put("content", textOrEmpty());
            blocks.add(tr);
            m.put("content", blocks);
            return m;
        }
        List<Object> blocks = new ArrayList<Object>();
        if (textOrEmpty().length() > 0) {
            Map<String, Object> t = new LinkedHashMap<String, Object>();
            t.put("type", "text");
            t.put("text", textOrEmpty());
            blocks.add(t);
        }
        if (hasImage() && role == Role.USER) {
            Map<String, Object> src = new LinkedHashMap<String, Object>();
            src.put("type", "base64");
            src.put("media_type", "image/png");
            src.put("data", imageBase64.trim());
            Map<String, Object> im = new LinkedHashMap<String, Object>();
            im.put("type", "image");
            im.put("source", src);
            blocks.add(im);
        }
        if (hasToolCalls()) {
            for (int i = 0; i < toolCalls.size(); i++) {
                ToolCall c = toolCalls.get(i);
                if (c == null) continue;
                Map<String, Object> tu = new LinkedHashMap<String, Object>();
                tu.put("type", "tool_use");
                tu.put("id", c.id == null ? "" : c.id);
                tu.put("name", c.name == null ? "" : c.name);
                Map<String, Object> input = new LinkedHashMap<String, Object>();
                Map<String, Object> parsed = c.args();
                if (parsed != null) input.putAll(parsed);
                tu.put("input", input);
                blocks.add(tu);
            }
        }
        m.put("role", role == Role.ASSISTANT ? "assistant" : "user");
        m.put("content", blocks);
        return m;
    }

    // ---- Gemini generateContent ----
    private Map<String, Object> toGemini(Provider p) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        List<Object> parts = new ArrayList<Object>();
        if (role == Role.TOOL) {
            Map<String, Object> resp = new LinkedHashMap<String, Object>();
            resp.put("result", textOrEmpty());
            Map<String, Object> fr = new LinkedHashMap<String, Object>();
            fr.put("name", toolName == null || toolName.length() == 0 ? "tool" : toolName);
            fr.put("response", resp);
            Map<String, Object> part = new LinkedHashMap<String, Object>();
            part.put("functionResponse", fr);
            parts.add(part);
            m.put("role", "user");
            m.put("parts", parts);
            return m;
        }
        if (textOrEmpty().length() > 0) {
            Map<String, Object> tp = new LinkedHashMap<String, Object>();
            tp.put("text", textOrEmpty());
            parts.add(tp);
        }
        if (hasImage() && role == Role.USER) {
            Map<String, Object> inline = new LinkedHashMap<String, Object>();
            inline.put("mime_type", "image/png");
            inline.put("data", imageBase64.trim());
            Map<String, Object> part = new LinkedHashMap<String, Object>();
            part.put("inline_data", inline);
            parts.add(part);
        }
        if (hasToolCalls()) {
            for (int i = 0; i < toolCalls.size(); i++) {
                ToolCall c = toolCalls.get(i);
                if (c == null) continue;
                Map<String, Object> args = new LinkedHashMap<String, Object>();
                Map<String, Object> parsed = c.args();
                if (parsed != null) args.putAll(parsed);
                Map<String, Object> fc = new LinkedHashMap<String, Object>();
                fc.put("name", c.name == null ? "" : c.name);
                fc.put("args", args);
                Map<String, Object> part = new LinkedHashMap<String, Object>();
                part.put("functionCall", fc);
                parts.add(part);
            }
        }
        if (parts.isEmpty()) {
            Map<String, Object> tp = new LinkedHashMap<String, Object>();
            tp.put("text", "");
            parts.add(tp);
        }
        m.put("role", role == Role.ASSISTANT ? "model" : "user");
        m.put("parts", parts);
        return m;
    }

    @Override
    public String toString() {
        return brief(120);
    }
}
