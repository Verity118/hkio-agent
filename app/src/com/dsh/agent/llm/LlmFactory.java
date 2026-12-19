package com.dsh.agent.llm;

import com.dsh.agent.core.Log;
import com.dsh.agent.llm.anthropic.AnthropicClient;
import com.dsh.agent.llm.gemini.GeminiClient;
import com.dsh.agent.llm.openai.OpenAiClient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 模型客户端工厂 + provider 元数据。
 * <p>
 * 只做分派，不做 HTTP：具体协议在 openai / anthropic / gemini 三个包里。
 * 本地服务（Ollama / LM Studio）和所有 OpenAI 兼容网关都走 OpenAI Chat 协议，
 * 因此复用 {@link OpenAiClient}（它按 {@link ModelConfig#provider} 选端点）。
 */
public final class LlmFactory {

    private LlmFactory() {}

    /** 按 provider 创建客户端。cfg 不可为 null；provider 为 null 时按 CUSTOM_BASE_URL 处理。 */
    public static ChatClient create(ModelConfig cfg) {
        if (cfg == null) throw new IllegalArgumentException("ModelConfig == null");
        ModelConfig c = cfg;
        if (c.provider == null) c.provider = Provider.CUSTOM_BASE_URL;
        // 先做一次字段兜底，避免各客户端重复判空
        c.normalize();
        // baseUrl 留空时用 provider 默认地址，客户端只关心一个非空 baseUrl
        if (c.baseUrl.trim().length() == 0) {
            String def = defaultBaseUrl(c.provider);
            if (def.length() > 0) c.baseUrl = def;
        }
        switch (c.provider) {
            case ANTHROPIC_MESSAGES:
                return new AnthropicClient(c);
            case GEMINI_GENERATE_CONTENT:
                return new GeminiClient(c);
            case OPENAI_CHAT:
            case OPENAI_COMPATIBLE_CHAT:
            case OPENAI_RESPONSES:
            case DEEPSEEK_CHAT:
            case OPENROUTER:
            case OLLAMA:
            case LMSTUDIO:
            case CUSTOM_BASE_URL:
            default:
                return new OpenAiClient(c);
        }
    }

    /** provider 的默认 baseUrl；CUSTOM_BASE_URL 返回空串（必须用户填）。 */
    public static String defaultBaseUrl(Provider p) {
        if (p == null) return "";
        switch (p) {
            case OPENAI_CHAT:
            case OPENAI_COMPATIBLE_CHAT:
            case OPENAI_RESPONSES:
                return "https://api.openai.com/v1";
            case ANTHROPIC_MESSAGES:
                return "https://api.anthropic.com/v1";
            case GEMINI_GENERATE_CONTENT:
                return "https://generativelanguage.googleapis.com/v1beta";
            case DEEPSEEK_CHAT:
                return "https://api.deepseek.com/v1";
            case OPENROUTER:
                return "https://openrouter.ai/api/v1";
            case OLLAMA:
                return "http://localhost:11434/v1";
            case LMSTUDIO:
                return "http://localhost:1234/v1";
            case CUSTOM_BASE_URL:
            default:
                return "";
        }
    }

    /** UI 下拉框的完整顺序（保持 enum 声明顺序，方便用户理解「兼容形式」）。 */
    public static List<Provider> all() {
        return new ArrayList<Provider>(Arrays.asList(Provider.values()));
    }

    /** 中文显示名。 */
    public static String label(Provider p) {
        if (p == null) return "未设置";
        switch (p) {
            case OPENAI_CHAT:
                return "OpenAI Chat";
            case OPENAI_COMPATIBLE_CHAT:
                return "OpenAI 兼容网关";
            case OPENAI_RESPONSES:
                return "OpenAI Responses";
            case ANTHROPIC_MESSAGES:
                return "Anthropic Messages";
            case GEMINI_GENERATE_CONTENT:
                return "Gemini generateContent";
            case DEEPSEEK_CHAT:
                return "DeepSeek";
            case OPENROUTER:
                return "OpenRouter";
            case OLLAMA:
                return "Ollama 本地";
            case LMSTUDIO:
                return "LM Studio 本地";
            case CUSTOM_BASE_URL:
                return "自定义 BaseURL";
            default:
                return p.name();
        }
    }

    /** 下拉项文案："中文名 (ENUM)"。 */
    public static String labelWithId(Provider p) {
        if (p == null) return "未设置";
        return label(p) + " (" + p.name() + ")";
    }

    /** 给某 provider 一个常见的默认模型 id（仅用于表单占位，不写库）。 */
    public static String suggestModel(Provider p) {
        if (p == null) return "";
        switch (p) {
            case OPENAI_CHAT:
            case OPENAI_COMPATIBLE_CHAT:
                return "gpt-4o-mini";
            case OPENAI_RESPONSES:
                return "gpt-4o-mini";
            case ANTHROPIC_MESSAGES:
                return "claude-3-5-sonnet-latest";
            case GEMINI_GENERATE_CONTENT:
                return "gemini-2.0-flash";
            case DEEPSEEK_CHAT:
                return "deepseek-chat";
            case OPENROUTER:
                return "openai/gpt-4o-mini";
            case OLLAMA:
                return "qwen2.5:7b";
            case LMSTUDIO:
                return "local-model";
            case CUSTOM_BASE_URL:
            default:
                return "";
        }
    }

    /** 诊断用：一行描述会被创建成哪个实现。 */
    public static String implName(Provider p) {
        if (p == null) return "-";
        switch (p) {
            case ANTHROPIC_MESSAGES:
                return AnthropicClient.class.getSimpleName();
            case GEMINI_GENERATE_CONTENT:
                return GeminiClient.class.getSimpleName();
            default:
                return OpenAiClient.class.getSimpleName();
        }
    }

    /** 创建并打一条日志，出错时抛 IllegalStateException（把根因带上）。 */
    public static ChatClient createChecked(ModelConfig cfg) {
        try {
            ChatClient c = create(cfg);
            Log.d("LlmFactory", "create " + (cfg == null ? "null" : cfg.describe())
                    + " -> " + c.getClass().getSimpleName());
            return c;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            Log.e("LlmFactory", "create failed for " + (cfg == null ? "null" : cfg.describe()), t);
            throw new IllegalStateException("无法创建模型客户端: " + t.getMessage(), t);
        }
    }
}
