package com.dsh.agent.llm;

import java.util.List;

/**
 * 各 Provider 的对话客户端统一接口。
 * <p>实现类约定：{@code public XxxClient(ModelConfig cfg)}，内部自己用 {@code App.io()} 跑网络，
 * 完成后通过 {@link StreamCb} 回调（回调在主线程）。</p>
 * <p>当上游返回 tool_calls 时，{@link StreamCb#onDone(String)} 的文本可能为空，
 * 调用方需要在 onDone 之后调用实现类的 {@code lastMessage()} 取完整消息。</p>
 */
public interface ChatClient {

    interface StreamCb {
        /** 正文增量 */
        void onDelta(String text);

        /** 推理/思考增量（DeepSeek reasoning_content 等），没有则不会调用 */
        void onReasoningDelta(String text);

        /** 结束。fullText 为累计正文（可能为空，若只有 tool_calls） */
        void onDone(String fullText);

        /** 出错。取消导致的终止不会回调它 */
        void onError(Throwable t);
    }

    /** 异步发起一次对话。tools 可为 null 或空列表。 */
    void chat(List<Message> msgs, List<Tool> tools, StreamCb cb);

    /** 中断当前请求。取消后不会再回调 onDone / onError。 */
    void cancel();

    /** 是否正在请求中。 */
    boolean isBusy();
}
