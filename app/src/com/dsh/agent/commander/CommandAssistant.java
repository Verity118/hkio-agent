package com.dsh.agent.commander;

import com.dsh.agent.core.App;
import com.dsh.agent.core.EventBus;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.llm.ChatClient;
import com.dsh.agent.llm.LlmFactory;
import com.dsh.agent.llm.Message;
import com.dsh.agent.llm.ModelConfig;
import com.dsh.agent.shizuku.Shell;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 命令助手：在本机执行 shell 命令，把「命令 + 退出码 + 输出」交给模型做中文点评；
 * 也支持带终端上下文的纯问答。
 *
 * <h3>线程模型</h3>
 * <ul>
 *   <li>命令用 {@link Shell#execAsync} 执行，输出在后台线程累积，通过
 *       {@link EventBus#CMD_OUTPUT} 流式推给 UI（EventBus 自己保证主线程回调）。</li>
 *   <li>模型的流式回调统一经 {@link App#ui} 切回主线程，UI 可以直接改控件。</li>
 *   <li>同一时刻只允许一个 run；重入直接 {@code onError}，不排队（避免命令串台）。</li>
 * </ul>
 *
 * <h3>喂给模型的输出</h3>
 * 全量输出可能几十万字符（logcat / dumpsys），先剥 ANSI 转义，再截断到
 * {@link #TRUNC_LIMIT}：保留头部 {@link #TRUNC_HEAD} + 尾部 {@link #TRUNC_TAIL}，
 * 中间用「已截断 N 字符」标记，prompt 里会告诉模型这是被截断的。
 *
 * <p>安全：{@link CommandSafety} 只负责「提示风险」，是否执行由 UI 决定——
 * 本类不拦命令，调用方应先 {@code check()} 再 {@code runAndReview()}。
 */
public final class CommandAssistant {

    private static final String TAG = "CommandAssistant";

    /** 喂给模型的输出上限（字符）。 */
    public static final int TRUNC_LIMIT = 8000;
    /** 截断后保留的头部长度。 */
    public static final int TRUNC_HEAD = 2000;
    /** 截断后保留的尾部长度。 */
    public static final int TRUNC_TAIL = 6000;

    /** 会话里最多保留多少轮 Turn。 */
    private static final int MAX_TURNS = 200;
    /** 终端回看缓冲的最大行数。 */
    private static final int MAX_TERM_LINES = 400;
    /** 单次命令累积输出的硬上限（防 logcat 把内存打爆）。 */
    private static final int MAX_RAW_CHARS = 400000;
    /** ask() 附带的终端上下文行数。 */
    private static final int CTX_LINES = 20;

    /** 没 tools 可给：传空表而不是 null，避免客户端实现里判空遗漏。 */
    private static final List<com.dsh.agent.llm.Tool> NO_TOOLS =
            java.util.Collections.emptyList();

    /** ANSI 转义序列：\u001b[0;32m 之类的颜色码。 */
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[a-zA-Z]");
    /** 其它控制字符（保留 \n 和 \t）。 */
    private static final Pattern CTRL = Pattern.compile("[\u0000-\u0008\u000B\u000C\u000E-\u001F]");

    /** 对话记录（role: user / cmd / output / ai），新的在后。 */
    private static final List<Turn> HISTORY = new ArrayList<Turn>();
    /** 终端输出回看缓冲（只存最近的原始行）。 */
    private static final List<String> TERMINAL = new ArrayList<String>();

    /** 当前是否有 run 在跑。 */
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);
    /** 当前活跃的 run（cancel 用）。 */
    private static volatile Run ACTIVE;
    /** 当前活跃的模型客户端（cancel 用）。 */
    private static volatile ChatClient ACTIVE_CLIENT;

    private CommandAssistant() {}

    // ================================================================== 公开类型

    /** 一条对话记录。 */
    public static final class Turn {
        public String role;
        public String text;
        public long ts;

        public Turn() {}

        public Turn(String role, String text, long ts) {
            this.role = role;
            this.text = text;
            this.ts = ts;
        }

        @Override
        public String toString() {
            return (role == null ? "?" : role) + ": " + (text == null ? "" : text);
        }
    }

    /** 流式回调。三者都会在主线程触发。 */
    public interface Cb {
        /** 模型的新增文本片段。 */
        void onChunk(String text);

        /** 结束：full 是完整回答。 */
        void onDone(String full);

        /** 失败（命令失败也会走这里，附带可读信息）。 */
        void onError(Throwable t);
    }

    // ================================================================== 历史

    /** 对话记录副本（新的在后）。 */
    public static synchronized List<Turn> history() {
        return new ArrayList<Turn>(HISTORY);
    }

    /** 清空对话记录（不影响 {@link CommandHistory} 的命令历史）。 */
    public static synchronized void clear() {
        HISTORY.clear();
        Log.d(TAG, "conversation cleared");
    }

    /** 终端最近输出的行数统计（给 UI 显示上下文条数）。 */
    public static synchronized int terminalLineCount() {
        return TERMINAL.size();
    }

    /** 终端最近 n 行（最多 MAX_TERM_LINES）。 */
    public static synchronized List<String> recentOutput(int n) {
        List<String> out = new ArrayList<String>();
        int size = TERMINAL.size();
        int from = n <= 0 ? size : Math.max(0, size - n);
        for (int i = from; i < size; i++) out.add(TERMINAL.get(i));
        return out;
    }

    /** 终端最近 n 行拼成一段文本（给 ask / UI 预览用）。 */
    public static synchronized String terminalContext(int n) {
        return joinLines(recentOutput(n));
    }

    /** 清空终端回看缓冲（ask 的上下文随即变空）。 */
    public static synchronized void clearTerminal() {
        TERMINAL.clear();
    }

    private static String joinLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append('\n');
        return sb.toString();
    }

    /** 是否正在跑。UI 用它禁用按钮。 */
    public static boolean isBusy() {
        return BUSY.get();
    }

    // ================================================================== 主流程

    /**
     * 先执行命令（流式把输出推给 UI），再把命令与输出交给模型做中文点评并流式回传。
     *
     * @param cmd 要执行的命令（建议先过 {@link CommandSafety#check}）
     * @param m   模型配置，null 时只执行不点评（直接以命令输出 onDone）
     * @param cb  流式回调，可为 null（不关心回调时只靠 EventBus）
     */
    public static void runAndReview(final String cmd, final ModelConfig m, final Cb cbIn) {
        final Cb cb = guard(cbIn);
        if (cmd == null || cmd.trim().length() == 0) {
            cb.onError(new IllegalArgumentException("命令为空"));
            return;
        }
        if (!BUSY.compareAndSet(false, true)) {
            cb.onError(new IllegalStateException("已有一条命令在跑，先等它结束或取消"));
            return;
        }
        final String c = cmd.trim();
        final Run run = new Run(c);
        ACTIVE = run;
        addTurn("cmd", c);
        postCmd("start", c, null, false, -1);

        try {
            App.io().execute(new Runnable() {
                public void run() {
                    try {
                        Shell.execAsync(c, new Shell.Cb() {
                            public void onLine(String line, boolean isErr) {
                                String s = clean(line == null ? "" : line);
                                run.append(s);
                                appendTerminal(s);
                                postCmd("line", c, s, isErr, -1);
                            }

                            public void onDone(Shell.Result r) {
                                int code = r == null ? -1 : r.code;
                                run.code = code;
                                String out = run.output();
                                postCmd("done", c, null, false, code);
                                sinkOutput(c, out, code);
                                // 命令本身跑完（哪怕失败）不算异常，继续让模型点评
                                review(c, out, code, m, cb, run);
                            }
                        });
                    } catch (Throwable t) {
                        Log.e(TAG, "execAsync failed: " + c, t);
                        postCmd("error", c, String.valueOf(t.getMessage()), true, -1);
                        finishError(t, cb);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "runAndReview dispatch failed", t);
            finishError(t, cb);
        }
    }

    /**
     * 纯问答：把用户问题 + 当前终端上下文（最近 {@link #CTX_LINES} 行输出）交给模型。
     *
     * @param question       用户的问题，不能为空
     * @param attachedOutput 额外附上的输出，可为 null（比如「让 AI 解释这条输出」时传该条输出）
     * @param m              模型配置
     * @param cb             流式回调
     */
    public static void ask(String question, String attachedOutput, final ModelConfig m, final Cb cbIn) {
        final Cb cb = guard(cbIn);
        if (question == null || question.trim().length() == 0) {
            cb.onError(new IllegalArgumentException("问题为空"));
            return;
        }
        if (m == null) {
            cb.onError(new IllegalStateException("没有选择模型"));
            return;
        }
        if (!BUSY.compareAndSet(false, true)) {
            cb.onError(new IllegalStateException("上一条还在处理，稍等"));
            return;
        }
        final String q = question.trim();
        final Run run = new Run("ask");
        run.shellRunning = false;
        ACTIVE = run;
        addTurn("user", q);

        final List<String> ctxLines = recentOutput(CTX_LINES);
        final String ctx = joinLines(ctxLines);
        final String extra = attachedOutput == null ? "" : clean(attachedOutput);

        final StringBuilder body = new StringBuilder();
        body.append("用户的提问：\n").append(q).append("\n\n");
        if (extra.trim().length() > 0) {
            body.append("用户指定要解释的这段输出：\n```\n")
                    .append(truncate(extra, TRUNC_LIMIT))
                    .append("\n```\n\n");
        }
        if (ctx.trim().length() == 0) {
            body.append("终端当前没有可用输出（缓冲区为空）。\n");
        } else {
            body.append("终端最近 ").append(ctxLines.size()).append(" 行输出：\n```\n")
                    .append(truncate(ctx, TRUNC_LIMIT)).append("\n```\n");
        }
        body.append("\n设备：").append(Util.sdkName()).append('\n');

        streamModel(m, CmdPrompt.ask(), body.toString(), run, cb);
    }

    /** 取消当前 run（命令 + 模型请求一起停）。 */
    public static void cancel() {
        ChatClient cl = ACTIVE_CLIENT;
        ACTIVE_CLIENT = null;
        if (cl != null) {
            try {
                cl.cancel();
            } catch (Throwable t) {
                Log.e(TAG, "client.cancel failed", t);
            }
        }
        Run r = ACTIVE;
        if (r != null && r.shellRunning) {
            try {
                Shell.cancelAll();
            } catch (Throwable t) {
                Log.e(TAG, "Shell.cancelAll failed", t);
            }
        }
        BUSY.set(false);
        ACTIVE = null;
        Log.d(TAG, "cancelled");
    }

    // ================================================================== 模型点评

    /** 命令执行完后的点评。 */
    private static void review(final String cmd, final String out, final int code,
                               final ModelConfig m, final Cb cb, final Run run) {
        if (m == null) {
            Log.d(TAG, "no model config, skip review");
            finishDone(cb, out);
            return;
        }
        String shown = truncate(out, TRUNC_LIMIT);
        StringBuilder body = new StringBuilder();
        body.append("命令：\n```\n").append(cmd).append("\n```\n\n");
        body.append("退出码：").append(code);
        if (code == 0) {
            body.append("（成功）");
        } else if (code > 0) {
            body.append("（失败，命令返回了错误）");
        } else {
            body.append("（未知：可能被超时/取消）");
        }
        body.append("\n\n");
        if (out.trim().length() == 0) {
            body.append("输出：（空，命令没有打印任何内容）\n");
        } else {
            if (out.length() > TRUNC_LIMIT) {
                body.append("输出（原始 ").append(out.length()).append(" 字符，已截断为头 ")
                        .append(TRUNC_HEAD).append(" + 尾 ").append(TRUNC_TAIL).append("）：\n");
            } else {
                body.append("输出（").append(out.length()).append(" 字符，完整）：\n");
            }
            body.append("```\n").append(shown).append("\n```\n");
        }
        body.append("\n设备：").append(Util.sdkName()).append('\n');
        streamModel(m, CmdPrompt.review(), body.toString(), run, cb);
    }

    /**
     * 一旦建立，后续 chunk/done/error 都走这里。
     * 模型流式回调 → 切主线程 → 累积 → 回传。
     */
    private static void streamModel(final ModelConfig m, final String sysPrompt,
                                    final String userBody, final Run run, final Cb cb) {
        final ChatClient client;
        try {
            client = LlmFactory.create(m);
        } catch (Throwable t) {
            Log.e(TAG, "LlmFactory.create failed", t);
            finishError(t, cb);
            return;
        }
        if (client == null) {
            finishError(new IllegalStateException("模型客户端创建失败（配置不完整？）"), cb);
            return;
        }
        ACTIVE_CLIENT = client;

        final List<Message> msgs = new ArrayList<Message>();
        msgs.add(Message.sys(CmdPrompt.merge(m.systemPrompt, sysPrompt)));
        msgs.add(Message.user(userBody));

        try {
            App.io().execute(new Runnable() {
                public void run() {
                    try {
                        client.chat(msgs, NO_TOOLS, new ChatClient.StreamCb() {
                            public void onDelta(String text) {
                                if (text == null || text.length() == 0) return;
                                final String d = text;
                                App.ui(new Runnable() {
                                    public void run() {
                                        run.ai.append(d);
                                        deliverChunk(cb, d);
                                    }
                                });
                            }

                            public void onReasoningDelta(String text) {
                                // 思考过程不展示，避免干扰点评正文
                            }

                            public void onDone(final String full) {
                                final String text = full == null ? run.ai.toString() : full;
                                App.ui(new Runnable() {
                                    public void run() {
                                        if (ACTIVE_CLIENT == client) ACTIVE_CLIENT = null;
                                        addTurn("ai", text);
                                        finishDone(cb, text);
                                    }
                                });
                            }

                            public void onError(final Throwable t) {
                                App.ui(new Runnable() {
                                    public void run() {
                                        Log.e(TAG, "model stream error", t);
                                        finishError(t, cb);
                                    }
                                });
                            }
                        });
                    } catch (Throwable t) {
                        Log.e(TAG, "client.chat failed", t);
                        finishError(t, cb);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "streamModel dispatch failed", t);
            finishError(t, cb);
        }
    }

    // ================================================================== 小工具

    /** 一次运行的状态。 */
    private static final class Run {
        final String cmd;
        final StringBuilder raw = new StringBuilder();
        final StringBuilder ai = new StringBuilder();
        int code = -1;
        boolean shellRunning = true;

        Run(String cmd) {
            this.cmd = cmd;
        }

        void append(String line) {
            if (raw.length() >= MAX_RAW_CHARS) return;
            int room = MAX_RAW_CHARS - raw.length();
            if (line.length() > room) line = line.substring(0, room);
            raw.append(line).append('\n');
        }

        String output() {
            return raw.toString();
        }
    }

    /** 把命令输出落到会话记录 + 命令历史（命令显式传入，不依赖「最后一条 cmd」）。 */
    private static void sinkOutput(String cmd, String out, int code) {
        addTurn("output", out);
        try {
            CommandHistory.add(cmd, code);
        } catch (Throwable t) {
            Log.e(TAG, "CommandHistory.add failed", t);
        }
        Run r = ACTIVE;
        if (r != null) r.shellRunning = false;
    }

    private static synchronized void addTurn(String role, String text) {
        HISTORY.add(new Turn(role, text == null ? "" : text, System.currentTimeMillis()));
        while (HISTORY.size() > MAX_TURNS) HISTORY.remove(0);
    }

    private static synchronized void appendTerminal(String line) {
        TERMINAL.add(line);
        while (TERMINAL.size() > MAX_TERM_LINES) TERMINAL.remove(0);
    }

    /** 通过 EventBus 推给 UI。payload 是 Map，键：phase/cmd/line/isErr/code。 */
    private static void postCmd(String phase, String cmd, String line, boolean isErr, int code) {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("phase", phase);
        p.put("cmd", cmd);
        if (line != null) p.put("line", line);
        p.put("isErr", Boolean.valueOf(isErr));
        p.put("code", Integer.valueOf(code));
        try {
            EventBus.post(EventBus.CMD_OUTPUT, p);
        } catch (Throwable t) {
            Log.e(TAG, "EventBus.post(CMD_OUTPUT) failed", t);
        }
    }

    /** 剥掉 ANSI 颜色码与非法控制字符。 */
    static String clean(String s) {
        if (s == null) return "";
        String t = ANSI.matcher(s).replaceAll("");
        t = CTRL.matcher(t).replaceAll("");
        if (t.indexOf('\r') >= 0) t = t.replace("\r", "");
        return t;
    }

    /**
     * 截断到 {@code limit} 字符：保留头部 {@link #TRUNC_HEAD} + 尾部 {@link #TRUNC_TAIL}。
     * 不足 limit 时原样返回。
     */
    public static String truncate(String s, int limit) {
        if (s == null) return "";
        if (limit <= 0 || s.length() <= limit) return s;
        int head = Math.min(TRUNC_HEAD, limit);
        int tail = Math.max(0, Math.min(TRUNC_TAIL, limit - head));
        int cut = s.length() - head - tail;
        StringBuilder sb = new StringBuilder(head + tail + 48);
        sb.append(s.substring(0, head));
        sb.append("\n……（已截断 ").append(cut).append(" 字符）……\n");
        if (tail > 0) sb.append(s.substring(s.length() - tail));
        return sb.toString();
    }

    // ------------------------------------------------------------------ 回调兜底

    private static Cb guard(final Cb cb) {
        if (cb != null) return cb;
        return new Cb() {
            public void onChunk(String text) {}

            public void onDone(String full) {}

            public void onError(Throwable t) {}
        };
    }

    private static void deliverChunk(final Cb cb, final String text) {
        try {
            cb.onChunk(text);
        } catch (Throwable t) {
            Log.e(TAG, "cb.onChunk threw", t);
        }
    }

    private static void finishDone(final Cb cb, final String full) {
        BUSY.set(false);
        ACTIVE = null;
        ACTIVE_CLIENT = null;
        try {
            cb.onDone(full == null ? "" : full);
        } catch (Throwable t) {
            Log.e(TAG, "cb.onDone threw", t);
        }
    }

    private static void finishError(final Throwable t, final Cb cb) {
        BUSY.set(false);
        ACTIVE = null;
        ACTIVE_CLIENT = null;
        try {
            cb.onError(t == null ? new RuntimeException("未知错误") : t);
        } catch (Throwable x) {
            Log.e(TAG, "cb.onError threw", x);
        }
    }

    /** 便于日志排查：当前状态的短描述。 */
    static String stateText() {
        return "busy=" + BUSY.get() + " turns=" + HISTORY.size()
                + " termLines=" + TERMINAL.size()
                + " cmd=" + (ACTIVE == null ? "-" : ACTIVE.cmd);
    }
}
