package com.dsh.agent.llm;

/**
 * 支持的「兼容形式」。UI 的下拉框直接枚举 {@link LlmFactory#all()}。
 */
public enum Provider {

    /** OpenAI Chat Completions（官方 /chat/completions）。 */
    OPENAI_CHAT,
    /** 任意 OpenAI 兼容网关（/v1/chat/completions）。 */
    OPENAI_COMPATIBLE_CHAT,
    /** OpenAI Responses API（/v1/responses）。 */
    OPENAI_RESPONSES,
    /** Anthropic Messages API（/v1/messages）。 */
    ANTHROPIC_MESSAGES,
    /** Google Gemini generateContent（/v1beta/models/{model}:generateContent）。 */
    GEMINI_GENERATE_CONTENT,
    /** DeepSeek（OpenAI 兼容）。 */
    DEEPSEEK_CHAT,
    /** OpenRouter（OpenAI 兼容）。 */
    OPENROUTER,
    /** Ollama 本地（OpenAI 兼容端点 /v1）。 */
    OLLAMA,
    /** LM Studio 本地（OpenAI 兼容端点 /v1）。 */
    LMSTUDIO,
    /** 自定义 BaseURL，必须由用户填写。 */
    CUSTOM_BASE_URL;

    /** 是否走 OpenAI 风格的 chat/completions 协议（含 Responses 之外的 OpenAI 兼容网关）。 */
    public boolean isOpenAiChatStyle() {
        switch (this) {
            case OPENAI_CHAT:
            case OPENAI_COMPATIBLE_CHAT:
            case DEEPSEEK_CHAT:
            case OPENROUTER:
            case OLLAMA:
            case LMSTUDIO:
            case CUSTOM_BASE_URL:
                return true;
            default:
                return false;
        }
    }

    /** 是否是本地推理服务（不需要真实 API key，且默认是回环地址）。 */
    public boolean isLocal() {
        return this == OLLAMA || this == LMSTUDIO;
    }

    /** 可空的宽松解析：未知返回 def。 */
    public static Provider parse(String s, Provider def) {
        if (s == null) return def;
        String t = s.trim();
        if (t.length() == 0) return def;
        for (Provider p : values()) {
            if (p.name().equalsIgnoreCase(t)) return p;
        }
        // 容忍 "openai" / "anthropic" / "gemini" 这类简写
        String u = t.toUpperCase(java.util.Locale.US);
        if (u.indexOf("OPENAI") >= 0 && u.indexOf("RESPONSE") >= 0) return OPENAI_RESPONSES;
        if (u.indexOf("OPENAI") >= 0) return OPENAI_CHAT;
        if (u.indexOf("ANTHROPIC") >= 0 || u.indexOf("CLAUDE") >= 0) return ANTHROPIC_MESSAGES;
        if (u.indexOf("GEMINI") >= 0 || u.indexOf("GOOGLE") >= 0) return GEMINI_GENERATE_CONTENT;
        if (u.indexOf("DEEPSEEK") >= 0) return DEEPSEEK_CHAT;
        if (u.indexOf("OPENROUTER") >= 0) return OPENROUTER;
        if (u.indexOf("OLLAMA") >= 0) return OLLAMA;
        if (u.indexOf("LMSTUDIO") >= 0 || u.indexOf("LM_STUDIO") >= 0) return LMSTUDIO;
        return def;
    }
}
