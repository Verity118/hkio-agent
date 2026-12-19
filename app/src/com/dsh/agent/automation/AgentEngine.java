package com.dsh.agent.automation;

import android.util.Base64;

import com.dsh.agent.core.App;
import com.dsh.agent.core.EventBus;
import com.dsh.agent.core.Json;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.llm.ChatClient;
import com.dsh.agent.llm.LlmFactory;
import com.dsh.agent.llm.Message;
import com.dsh.agent.llm.ModelConfig;
import com.dsh.agent.llm.Tool;
import com.dsh.agent.llm.ToolCall;
import com.dsh.agent.shizuku.Shell;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * GUI Agent 循环引擎。
 *
 * <p>状态机（全部在一条后台线程 "dsh-agent-loop" 上串行推进）：
 * <pre>
 *   start()
 *     └─ loop()
 *          ├─ STOP?            → 结束（ok=false，"已手动停止"）
 *          ├─ step &gt; maxSteps? → 结束（ok=false，"达到最大步数"）
 *          ├─ 读屏（dump→压缩）→ 连续 3 次失败 → 结束（ok=false）
 *          ├─ 组装消息（system + 最近 8 轮 + 当前屏幕）
 *          ├─ chatStep()：阻塞等 ChatClient.onDone / onError（超时取消）
 *          ├─ handleReply()
 *          │    ├─ 无 tool call → 提醒「请调用工具」，最多 2 次
 *          │    ├─ 有 tool call → 逐个 execTool()
 *          │    │     ├─ ask_user → onChat + waitForUser() 阻塞，用户回复作为 tool 结果
 *          │    │     ├─ finish   → onFinish(true, summary)
 *          │    │     └─ 其它     → buildAction → Executor.run(Action) → tool 结果
 *          │    └─ 结束/停止/失败 → 退出循环
 *          └─ sleep(stepDelayMs) → 下一步
 *     └─ finally：running=false；EventBus.post(RUN_CHAT, 完整对话)；onFinish 只发一次
 * </pre>
 *
 * <p>stop() 是"立刻"生效的：置 volatile 标志 + client.cancel() + 唤醒等待用户的锁；
 * 循环里每个可能阻塞的位置（等模型、等用户、sleep）都会检查该标志。
 *
 * <p>并发约束：所有 {@link Listener} 回调都切到主线程（{@link Util#ui(Runnable)}）；
 * 引擎内部状态只在工作线程上写，UI 线程只通过 volatile / {@link #provideUserInput(String)} 交互。
 */
public class AgentEngine {

    private static final String TAG = "AgentEngine";

    /** 上下文里最多保留的轮数（1 轮 = 屏幕 user + assistant tool_call + 若干 tool 结果）。 */
    private static final int MAX_TURNS = 8;
    /** 屏幕上最多喂给模型的元素数。 */
    private static final int MAX_NODES = 120;
    /** 单个元素行（oneLine）截断长度。 */
    private static final int NODE_LINE_MAX = 200;
    /** 屏幕内容总长上限。 */
    private static final int SCREEN_MAX = 12000;
    /** 折叠摘要总长上限。 */
    private static final int FOLD_MAX = 1500;
    /** 折叠摘要最多保留几条步骤标题。 */
    private static final int MAX_FOLDED = 12;
    /** 连续读屏失败多少次就结束。 */
    private static final int MAX_DUMP_FAILS = 3;
    /** 模型只回文字、不调工具时，最多提醒几次。 */
    private static final int MAX_TEXT_NUDGES = 2;
    /** uiautomator dump 超时（秒）。 */
    private static final int DUMP_TIMEOUT_SEC = 10;
    /** 等用户输入的最长时间，超时按"没回"处理。 */
    private static final long MAX_USER_WAIT_MS = 30L * 60L * 1000L;

    // 工具循环的退出码
    private static final int OUT_CONTINUE = 0;
    private static final int OUT_FINISH = 1;
    private static final int OUT_STOP = 2;
    private static final int OUT_FAIL = 3;

    // ───────────────────────────── 对外契约 ─────────────────────────────

    /** 运行参数（字段公开，UI 直接绑定）。 */
    public static final class Options {
        public ModelConfig model;
        public String userTask = "";
        public int maxSteps = 25;
        public boolean useVision = false;
        public boolean confirmBeforeTap = false;
        public boolean autoDump = true;
        public long stepDelayMs = 400;

        public Options() {}
    }

    /** 事件回调，全部在主线程。 */
    public interface Listener {
        void onStep(int i, String thought);

        void onAction(Action a, String result);

        void onChat(Message m);

        void onFinish(boolean ok, String summary);

        void onError(Throwable t);
    }

    // ───────────────────────────── 内部结构 ─────────────────────────────

    /** 一轮对话：屏幕快照 user 消息 + assistant（可能多个 tool_call）+ 对应 tool 结果。 */
    private static final class Turn {
        final List<Message> msgs = new ArrayList<Message>();
        String label = "";
    }

    /** 单个工具的执行结果。 */
    private static final class ToolOut {
        int code = OUT_CONTINUE;
        String text = "";
        String summary = "";
    }

    // ───────────────────────────── 字段 ─────────────────────────────

    private final Options opt;
    private final Listener listener;

    private volatile boolean running = false;
    private volatile boolean stopRequested = false;
    private volatile boolean waitingUser = false;
    private volatile ChatClient client;

    /** onFinish / 启动失败 只报一次。 */
    private final AtomicBoolean finished = new AtomicBoolean(true);

    private boolean endOk = false;
    private String endSummary = "";
    private int stepIndex = 0;
    private int nudgeCount = 0;
    private boolean dumpRequested = false;

    private List<UiNode> lastRoots;
    private String lastScreenText = "";

    /** 送给模型的最近若干轮。 */
    private final List<Turn> turns = new ArrayList<Turn>();
    /** 更早轮次折叠出来的步骤标题。 */
    private final List<String> folded = new ArrayList<String>();
    /** 完整对话（不裁剪），结束时发 EventBus。 */
    private final List<Message> allMessages = new ArrayList<Message>();

    private final Object userLock = new Object();
    private String pendingUserInput = null;
    private boolean userAnswered = false;

    public AgentEngine(Options o, Listener l) {
        this.opt = (o == null) ? new Options() : o;
        this.listener = l;
    }

    // ───────────────────────────── 生命周期 ─────────────────────────────

    public synchronized void start() {
        if (running) {
            Log.d(TAG, "start() 忽略：引擎已在运行");
            return;
        }
        if (opt == null) {
            fail(new IllegalStateException("缺少 Options"));
            return;
        }
        if (opt.maxSteps <= 0) opt.maxSteps = 25;
        if (opt.stepDelayMs < 0) opt.stepDelayMs = 0;

        // 允许复用同一个实例：每次 start 都清空上一轮的上下文
        allMessages.clear();
        turns.clear();
        folded.clear();
        nudgeCount = 0;
        stepIndex = 0;
        dumpRequested = false;
        lastRoots = null;
        lastScreenText = "";
        endOk = false;
        endSummary = "";

        running = true;
        stopRequested = false;
        finished.set(false);

        Thread th = new Thread(new Runnable() {
            public void run() {
                loop();
            }
        }, "dsh-agent-loop");
        th.setDaemon(true);
        try {
            th.start();
        } catch (Throwable t) {
            running = false;
            fail(t);
        }
    }

    /** 立刻停止：置标志 + 取消在途请求 + 唤醒等待用户的锁。 */
    public void stop() {
        stopRequested = true;
        Log.d(TAG, "收到 stop()");
        ChatClient c = client;
        if (c != null) {
            try {
                c.cancel();
            } catch (Throwable t) {
                Log.e(TAG, "client.cancel 失败", t);
            }
        }
        synchronized (userLock) {
            userLock.notifyAll();
        }
    }

    public boolean isRunning() {
        return running && !stopRequested;
    }

    /** UI 是否正在等用户输入（用于显示输入框 / "等你回复"状态）。 */
    public boolean isWaitingForUser() {
        return waitingUser;
    }

    /** UI 在用户回答后调用，放行 waitForUser()。 */
    public void provideUserInput(String s) {
        synchronized (userLock) {
            pendingUserInput = (s == null) ? "" : s;
            userAnswered = true;
            userLock.notifyAll();
        }
        Log.d(TAG, "收到用户输入：" + cut(s, 120));
    }

    // ───────────────────────────── 主循环 ─────────────────────────────

    private void loop() {
        boolean ok = false;
        String summary = "任务未完成";
        int step = 0;
        try {
            if (opt.model == null) throw new IllegalStateException("没有选择模型");
            String task = (opt.userTask == null) ? "" : opt.userTask.trim();
            if (task.isEmpty()) throw new IllegalStateException("任务内容为空");

            client = LlmFactory.create(opt.model);
            if (client == null) throw new IllegalStateException("无法创建 ChatClient，请检查模型配置与网络");

            Log.d(TAG, "开始任务：" + cut(task, 80) + " · maxSteps=" + opt.maxSteps);

            int dumpFails = 0;
            while (true) {
                if (stopRequested) {
                    summary = "已手动停止（停在第 " + step + " 步）";
                    ok = false;
                    break;
                }
                if (step >= opt.maxSteps) {
                    summary = "已达到最大步数 " + opt.maxSteps + "，任务未完成";
                    ok = false;
                    break;
                }
                step++;
                stepIndex = step;

                // ── A. 读屏 + 压缩 ──────────────────────────────
                String screen;
                if (!opt.autoDump && step > 1 && !dumpRequested) {
                    screen = lastScreenText;
                } else {
                    dumpRequested = false;
                    try {
                        List<UiNode> roots = ScreenReader.dump(DUMP_TIMEOUT_SEC);
                        if (roots == null) throw new IllegalStateException("uiautomator dump 返回空（可能没有无障碍/Shizuku 权限）");
                        lastRoots = roots;
                        screen = compressScreen(roots);
                        lastScreenText = screen;
                        dumpFails = 0;
                    } catch (Throwable t) {
                        dumpFails++;
                        String em = msg(t);
                        Log.e(TAG, "读屏失败 " + dumpFails + "/" + MAX_DUMP_FAILS + "：" + em, t);
                        screen = "【读屏失败 " + dumpFails + "/" + MAX_DUMP_FAILS + "】" + em
                                + "\n（可以先用 ui_dump 重试，或用 press_key{key=home} 回桌面再试）";
                        lastScreenText = screen;
                        if (dumpFails >= MAX_DUMP_FAILS) {
                            summary = "连续 " + dumpFails + " 次无法读取屏幕：" + em;
                            ok = false;
                            break;
                        }
                    }
                }

                // ── B. 组装本轮消息 ─────────────────────────────
                trimTurns();
                Turn cur = newTurn();
                Message screenMsg = Message.user(screenBlock(step, screen));
                if (opt.useVision) {
                    String b64 = captureImageBase64();
                    if (b64 != null && b64.length() > 0) screenMsg.imageBase64 = b64;
                }
                cur.msgs.add(screenMsg);
                allMessages.add(screenMsg);

                List<Message> msgs = new ArrayList<Message>();
                msgs.add(Message.sys(systemPrompt(step)));
                for (int i = 0; i < turns.size(); i++) msgs.addAll(turns.get(i).msgs);

                // ── C. 调模型（失败重试一次） ───────────────────
                Message reply = null;
                Throwable lastErr = null;
                for (int attempt = 1; attempt <= 2; attempt++) {
                    try {
                        reply = chatStep(msgs);
                        lastErr = null;
                        break;
                    } catch (Throwable t) {
                        lastErr = t;
                        if (stopRequested) break;
                        Log.e(TAG, "第 " + step + " 步模型调用失败（第 " + attempt + " 次）", t);
                        if (attempt == 1) sleepQuiet(800L);
                    }
                }
                if (stopRequested) {
                    summary = "已手动停止（停在第 " + step + " 步）";
                    ok = false;
                    break;
                }
                if (reply == null && lastErr != null) throw lastErr;
                if (reply == null) {
                    summary = "模型没有返回任何内容";
                    ok = false;
                    break;
                }

                // ── D. 处理回复 ─────────────────────────────────
                int outcome = handleReply(reply, step, cur);
                if (outcome == OUT_FINISH) {
                    ok = endOk;
                    summary = endSummary;
                    break;
                }
                sleepStep();
            }
        } catch (Throwable t) {
            ok = false;
            summary = "执行出错：" + msg(t);
            Log.e(TAG, summary, t);
            notifyError(t);
        } finally {
            running = false;
            try {
                postTranscript(ok, summary);
            } catch (Throwable t) {
                Log.e(TAG, "发送 RUN_CHAT 失败", t);
            }
            emitFinish(ok, summary);
            Log.d(TAG, "循环结束 ok=" + ok + "：" + cut(summary, 200));
        }
    }

    /** 处理一次模型回复；返回 OUT_* 决定主循环去向。 */
    private int handleReply(Message reply, int step, Turn cur) {
        String text = (reply.text == null) ? "" : reply.text.trim();
        List<ToolCall> calls = reply.toolCalls;

        Message am = Message.assistant(text);
        if (reply.reasoning != null) am.reasoning = reply.reasoning;
        am.toolCalls = calls;
        allMessages.add(am);
        cur.msgs.add(am);
        emitChat(am);

        // ① 只回文字、没有 tool call：当成"思考"，提醒它调工具，最多 2 次
        if (calls == null || calls.isEmpty()) {
            nudgeCount++;
            emitStep(step, text.isEmpty() ? "（模型返回了空内容）" : text);
            if (nudgeCount > MAX_TEXT_NUDGES) {
                return finishFail("模型连续 " + nudgeCount + " 次只回文字、没有调用工具，任务中止。它最后说的是：" + cut(text, 300));
            }
            Message um = Message.user("你上一条只输出了文字，没有调用工具，所以手机没有任何变化。"
                    + "请立刻调用一个工具继续：需要重新观察就 ui_dump；任务已完成就 finish；需要人帮忙就 ask_user。");
            allMessages.add(um);
            cur.msgs.add(um);
            emitChat(um);
            labelTurn(cur, step);
            return OUT_CONTINUE;
        }

        nudgeCount = 0;
        emitStep(step, text.isEmpty() ? describeCalls(calls) : text);

        // ② 逐个执行 tool call（正常只有一个；多给几个也顺序执行不丢）
        for (int i = 0; i < calls.size(); i++) {
            if (stopRequested) {
                labelTurn(cur, step);
                return finishStop("已手动停止");
            }
            ToolCall tc = calls.get(i);
            if (tc == null) continue;

            ToolOut out = execTool(tc, step);
            addToolMsg(cur, tc, out.text == null ? "ok" : out.text);

            if (out.code == OUT_FINISH) {
                for (int k = i + 1; k < calls.size(); k++) {
                    ToolCall rest = calls.get(k);
                    if (rest != null) addToolMsg(cur, rest, "（已跳过：任务已结束）");
                }
                labelTurn(cur, step);
                return finishOk(out.summary);
            }
            if (out.code == OUT_STOP) {
                labelTurn(cur, step);
                return finishStop(out.text == null ? "已停止" : out.text);
            }
            if (out.code == OUT_FAIL) {
                labelTurn(cur, step);
                return finishFail(out.text);
            }
        }
        labelTurn(cur, step);
        return OUT_CONTINUE;
    }

    // ───────────────────────────── 工具执行 ─────────────────────────────

    private ToolOut execTool(ToolCall tc, int step) {
        ToolOut out = new ToolOut();
        String name = (tc.name == null) ? "" : tc.name.trim();
        Map<String, Object> args = parseArgs(tc);
        if (args == null) {
            out.text = "工具参数不是合法 JSON，这次调用被丢弃。请重新调用 " + name + "，arguments 必须是 JSON 对象。";
            return out;
        }
        Log.d(TAG, "第 " + step + " 步工具：" + name + " " + cut(jsonOf(args), 300));

        // finish
        if ("finish".equals(name)) {
            String s = Json.str(args, "summary", "").trim();
            if (s.isEmpty()) s = "任务完成";
            out.code = OUT_FINISH;
            out.summary = s;
            out.text = "任务已结束";
            return out;
        }

        // ask_user：先 onChat，再阻塞等用户
        if ("ask_user".equals(name)) {
            String q = Json.str(args, "question", "").trim();
            if (q.isEmpty()) q = "需要你确认一下才能继续，可以吗？";
            Message qm = Message.assistant("🙋 " + q);
            emitChat(qm);
            allMessages.add(qm);
            emitStep(step, "等待你回复：" + cut(q, 200));
            String ans = waitForUser();
            if (ans == null) {
                out.code = OUT_STOP;
                out.text = "用户没有回复（任务已停止）";
                return out;
            }
            Message um = Message.user(ans);
            emitChat(um);
            allMessages.add(um);
            out.text = "用户回复：" + ans;
            return out;
        }

        // ui_dump：立刻重新读屏
        if ("ui_dump".equals(name)) {
            Action a = actionOf(Action.Kind.DUMP_UI, null, "ui_dump");
            try {
                List<UiNode> roots = ScreenReader.dump(DUMP_TIMEOUT_SEC);
                if (roots == null) throw new IllegalStateException("dump 返回空");
                lastRoots = roots;
                lastScreenText = compressScreen(roots);
                emitAction(a, "读屏成功：可操作元素 " + countActionable(roots));
                out.text = "读屏成功，当前屏幕：\n" + lastScreenText;
            } catch (Throwable t) {
                emitAction(a, "读屏失败：" + msg(t));
                out.text = "读屏失败：" + msg(t);
            }
            return out;
        }

        // wait：本地等待，不发命令
        if ("wait".equals(name)) {
            long ms = Json.l(args, "ms", 1000L);
            if (ms < 0L) ms = 0L;
            if (ms > 30000L) ms = 30000L;
            Action a = actionOf(Action.Kind.WAIT, kv("ms", Long.valueOf(ms)), "wait " + ms);
            sleepQuiet(ms);
            emitAction(a, "已等待 " + ms + "ms");
            out.text = "已等待 " + ms + "ms";
            return out;
        }

        // screenshot
        if ("screenshot".equals(name)) {
            File f = shotFile();
            Action a = actionOf(Action.Kind.SCREENSHOT, kv("path", f.getAbsolutePath()), "screenshot");
            Exec.run(a);
            if (f.exists() && f.length() > 0L) {
                String r = "截图已保存：" + f.getAbsolutePath() + "（" + f.length() + " 字节）";
                emitAction(a, r);
                out.text = r;
            } else {
                String r = "截图失败：没有生成文件（检查存储权限 / screencap 是否可用）";
                emitAction(a, r);
                out.text = r;
            }
            return out;
        }

        // shell：真的执行命令，危险命令要用户点头
        if ("shell".equals(name)) {
            return execShell(args);
        }

        // 普通动作
        StringBuilder err = new StringBuilder();
        Action a = buildAction(name, args, err);
        if (a == null) {
            out.text = err.length() > 0 ? err.toString() : ("未知工具：" + name + "。可用工具见工具列表。");
            return out;
        }
        if (needsConfirm(a)) {
            String ans = askConfirm("即将执行：" + describeAction(a)
                    + "。回复「允许」继续，回复其他内容则这一步会被跳过。");
            if (ans == null) {
                out.code = OUT_STOP;
                out.text = "用户没有回应确认（任务已停止）";
                return out;
            }
            if (!yes(ans)) {
                String r = "用户没有允许这一步：" + cut(ans, 300);
                emitAction(a, r);
                out.text = r;
                return out;
            }
        }
        String r = Exec.run(a);
        emitAction(a, r);
        out.text = r;
        return out;
    }

    private ToolOut execShell(Map<String, Object> args) {
        ToolOut out = new ToolOut();
        String cmd = Json.str(args, "command", "").trim();
        String reason = Json.str(args, "reason", "").trim();
        if (cmd.isEmpty()) {
            out.text = "shell 需要 command 参数";
            return out;
        }
        if (isDangerous(cmd)) {
            String ans = askConfirm("即将执行可能破坏系统或数据的命令：\n" + cut(cmd, 160)
                    + "\n原因：" + (reason.isEmpty() ? "（模型未说明）" : reason)
                    + "\n确定执行吗？回复「允许」继续，回复其他内容则拒绝。");
            if (ans == null) {
                out.code = OUT_STOP;
                out.text = "用户没有回应确认（任务已停止）";
                return out;
            }
            if (!yes(ans)) {
                out.text = "用户拒绝执行该命令：" + cut(ans, 200);
                return out;
            }
        }
        Action a = actionOf(Action.Kind.SHELL, kv("command", cmd), "shell " + cut(cmd, 100));
        try {
            Shell.Result r = Shell.exec(cmd, 20);
            String text = "exit=" + (r == null ? -1 : r.code) + "\n" + cut(r == null ? "" : r.all(), 3000);
            emitAction(a, text);
            out.text = text;
        } catch (Throwable t) {
            String text = "shell 执行失败：" + msg(t);
            Log.e(TAG, text, t);
            emitAction(a, text);
            out.text = text;
        }
        return out;
    }

    /** 把工具名 + 参数映射成 {@link Action}；参数不合法时返回 null 并写 err。 */
    private Action buildAction(String name, Map<String, Object> args, StringBuilder err) {
        if ("tap".equals(name)) {
            int x = Json.i(args, "x", Integer.MIN_VALUE);
            int y = Json.i(args, "y", Integer.MIN_VALUE);
            if (x == Integer.MIN_VALUE || y == Integer.MIN_VALUE) {
                err.append("tap 需要整数参数 x 和 y（屏幕像素坐标）");
                return null;
            }
            return actionOf(Action.Kind.TAP_XY, kv("x", Integer.valueOf(x), "y", Integer.valueOf(y)),
                    "tap " + x + "," + y);
        }
        if ("tap_index".equals(name)) {
            int idx = Json.i(args, "index", Integer.MIN_VALUE);
            if (idx == Integer.MIN_VALUE) {
                err.append("tap_index 需要整数参数 index（屏幕元素编号）");
                return null;
            }
            UiNode n = resolveNode(idx);
            if (n == null) {
                err.append("屏幕上找不到元素 [" + idx + "]（界面可能已经刷新）。请先 ui_dump 再挑编号。");
                return null;
            }
            Map<String, Object> m = kv("x", Integer.valueOf(n.cx()), "y", Integer.valueOf(n.cy()),
                    "index", Integer.valueOf(idx), "bounds", safe(n.bounds));
            return actionOf(Action.Kind.TAP_XY, m, "tap_index [" + idx + "] " + cut(nodeLine(n), 120));
        }
        if ("long_press".equals(name)) {
            int x = Json.i(args, "x", Integer.MIN_VALUE);
            int y = Json.i(args, "y", Integer.MIN_VALUE);
            if (x == Integer.MIN_VALUE || y == Integer.MIN_VALUE) {
                err.append("long_press 需要整数参数 x 和 y");
                return null;
            }
            int ms = Json.i(args, "duration", 800);
            if (ms < 300) ms = 300;
            if (ms > 5000) ms = 5000;
            return actionOf(Action.Kind.LONG_CLICK,
                    kv("x", Integer.valueOf(x), "y", Integer.valueOf(y), "ms", Integer.valueOf(ms)),
                    "long_press " + x + "," + y + " " + ms + "ms");
        }
        if ("swipe".equals(name)) {
            int x1 = Json.i(args, "x1", Integer.MIN_VALUE);
            int y1 = Json.i(args, "y1", Integer.MIN_VALUE);
            int x2 = Json.i(args, "x2", Integer.MIN_VALUE);
            int y2 = Json.i(args, "y2", Integer.MIN_VALUE);
            if (x1 == Integer.MIN_VALUE || y1 == Integer.MIN_VALUE
                    || x2 == Integer.MIN_VALUE || y2 == Integer.MIN_VALUE) {
                err.append("swipe 需要 x1/y1/x2/y2 四个整数坐标");
                return null;
            }
            int dur = Json.i(args, "duration", 300);
            if (dur < 50) dur = 50;
            if (dur > 5000) dur = 5000;
            Map<String, Object> m = kv("x1", Integer.valueOf(x1), "y1", Integer.valueOf(y1),
                    "x2", Integer.valueOf(x2), "y2", Integer.valueOf(y2),
                    "ms", Integer.valueOf(dur), "duration", Integer.valueOf(dur));
            return actionOf(Action.Kind.SWIPE, m, "swipe " + x1 + "," + y1 + " → " + x2 + "," + y2);
        }
        if ("type_text".equals(name)) {
            String t = Json.str(args, "text", "");
            if (t.isEmpty()) {
                err.append("type_text 需要 text 参数（要输入的文字）");
                return null;
            }
            return actionOf(Action.Kind.TYPE, kv("text", t), "type_text " + cut(t, 60));
        }
        if ("set_text".equals(name)) {
            int idx = Json.i(args, "index", Integer.MIN_VALUE);
            if (idx == Integer.MIN_VALUE) {
                err.append("set_text 需要整数参数 index（输入框编号）");
                return null;
            }
            UiNode n = resolveNode(idx);
            if (n == null) {
                err.append("屏幕上找不到输入框 [" + idx + "]，请先 ui_dump。");
                return null;
            }
            String t = Json.str(args, "text", "");
            Map<String, Object> m = kv("index", Integer.valueOf(idx), "text", t,
                    "x", Integer.valueOf(n.cx()), "y", Integer.valueOf(n.cy()),
                    "bounds", safe(n.bounds));
            return actionOf(Action.Kind.SET_TEXT, m, "set_text [" + idx + "] " + cut(t, 40));
        }
        if ("press_key".equals(name)) {
            String k = Json.str(args, "key", "").trim().toLowerCase(Locale.US);
            if (k.isEmpty()) {
                err.append("press_key 需要 key 参数，例如 back / home / recents / enter");
                return null;
            }
            return actionOf(Action.Kind.KEY, kv("key", k), "press_key " + k);
        }
        if ("launch_app".equals(name)) {
            String pkg = Json.str(args, "package", "").trim();
            if (pkg.isEmpty()) {
                err.append("launch_app 需要 package 参数（应用包名，如 com.android.settings）");
                return null;
            }
            return actionOf(Action.Kind.LAUNCH_APP, kv("package", pkg, "pkg", pkg), "launch_app " + pkg);
        }
        if ("open_url".equals(name)) {
            String url = Json.str(args, "url", "").trim();
            if (url.isEmpty()) {
                err.append("open_url 需要 url 参数");
                return null;
            }
            return actionOf(Action.Kind.OPEN_URL, kv("url", url), "open_url " + cut(url, 80));
        }
        return null;
    }

    /** 用 Action.parse 构造（避免依赖 Action 的构造函数）。 */
    private static Action actionOf(Action.Kind kind, Map<String, Object> args, String raw) {
        Map<String, Object> wire = new LinkedHashMap<String, Object>();
        wire.put("kind", kind.name());
        if (args != null) wire.putAll(args);
        Action a = null;
        try {
            a = Action.parse(wire);
        } catch (Throwable t) {
            Log.e(TAG, "Action.parse 失败：" + kind, t);
        }
        if (a == null) {
            wire.put("kind", "UNKNOWN");
            try {
                a = Action.parse(wire);
            } catch (Throwable t) {
                Log.e(TAG, "Action.parse 兜底失败：" + kind, t);
            }
        }
        if (a == null) {
            throw new IllegalStateException("无法构造 Action：" + kind);
        }
        a.kind = kind;
        a.args = (args == null) ? new LinkedHashMap<String, Object>() : args;
        if (raw != null) a.raw = raw;
        return a;
    }

    private UiNode resolveNode(int index) {
        UiNode n = null;
        try {
            n = ScreenReader.find(lastRoots, index);
        } catch (Throwable t) {
            Log.e(TAG, "ScreenReader.find 失败", t);
        }
        if (n != null) return n;
        // 屏幕可能已经变了：补一次读屏再找
        try {
            List<UiNode> roots = ScreenReader.dump(DUMP_TIMEOUT_SEC);
            if (roots != null) {
                lastRoots = roots;
                lastScreenText = compressScreen(roots);
                n = ScreenReader.find(roots, index);
            }
        } catch (Throwable t) {
            Log.e(TAG, "补读屏失败", t);
        }
        return n;
    }

    private boolean needsConfirm(Action a) {
        if (!opt.confirmBeforeTap || a == null || a.kind == null) return false;
        return a.kind == Action.Kind.TAP_XY || a.kind == Action.Kind.CLICK
                || a.kind == Action.Kind.LONG_CLICK;
    }

    // ───────────────────────────── 模型交互 ─────────────────────────────

    /** 同步化地调一次模型：等 onDone / onError，超时或 stop 时取消。 */
    private Message chatStep(List<Message> msgs) throws Throwable {
        final ChatClient c = client;
        if (c == null) throw new IllegalStateException("ChatClient 未初始化");

        final CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] err = new Throwable[1];
        final String[] full = new String[1];
        final StringBuilder streamed = new StringBuilder();

        c.chat(msgs, tools(), new ChatClient.StreamCb() {
            public void onDelta(String text) {
                if (text != null) streamed.append(text);
            }

            public void onReasoningDelta(String text) {
                // 思考流不入历史，避免上下文膨胀
            }

            public void onDone(String fullText) {
                full[0] = fullText;
                latch.countDown();
            }

            public void onError(Throwable t) {
                err[0] = t;
                latch.countDown();
            }
        });

        long timeoutMs = chatTimeoutMs();
        long waited = 0L;
        try {
            while (!latch.await(250L, TimeUnit.MILLISECONDS)) {
                if (stopRequested) {
                    safeCancel(c);
                    throw new IllegalStateException("已取消");
                }
                waited += 250L;
                if (waited >= timeoutMs) {
                    safeCancel(c);
                    throw new IllegalStateException("模型响应超时（" + (timeoutMs / 1000L) + "s）");
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            safeCancel(c);
            throw new IllegalStateException("等待模型时被中断");
        }

        if (err[0] != null) throw err[0];

        Message last = lastMessageOf(c);
        if (last == null) {
            String t = (full[0] != null) ? full[0] : streamed.toString();
            last = Message.assistant(t == null ? "" : t);
        }
        if ((last.text == null || last.text.trim().isEmpty())
                && (last.toolCalls == null || last.toolCalls.isEmpty())
                && streamed.length() > 0) {
            last.text = streamed.toString();
        }
        return last;
    }

    private static void safeCancel(ChatClient c) {
        try {
            c.cancel();
        } catch (Throwable t) {
            Log.e(TAG, "cancel 失败", t);
        }
    }

    /**
     * 约定各实现（OpenAiClient / AnthropicClient / GeminiClient）都有 public Message lastMessage()，
     * 但它不在 ChatClient 接口里，所以反射取；取不到就用 onDone 的文本兜底。
     */
    private static Message lastMessageOf(ChatClient c) {
        if (c == null) return null;
        try {
            java.lang.reflect.Method m = c.getClass().getMethod("lastMessage");
            Object v = m.invoke(c);
            if (v instanceof Message) return (Message) v;
        } catch (Throwable t) {
            Log.d(TAG, "lastMessage() 不可用：" + msg(t));
        }
        return null;
    }

    private long chatTimeoutMs() {
        int sec = 120;
        if (opt.model != null && opt.model.timeoutSec > 0) sec = opt.model.timeoutSec;
        return sec * 1000L + 15000L;
    }

    // ───────────────────────────── 屏幕压缩 ─────────────────────────────

    /** 屏幕压缩：可操作元素、按 y 排序、单行 ≤200、最多 120 个、总长 ≤12000。 */
    private String compressScreen(List<UiNode> roots) {
        List<UiNode> flat = new ArrayList<UiNode>();
        collect(roots, flat);

        List<UiNode> keep = new ArrayList<UiNode>();
        for (int i = 0; i < flat.size(); i++) {
            UiNode n = flat.get(i);
            if (n == null) continue;
            boolean hasText = (n.text != null && n.text.trim().length() > 0)
                    || (n.desc != null && n.desc.trim().length() > 0);
            if (!(n.clickable || n.editable || n.scrollable || hasText)) continue;
            int[] b = parseBounds(n.bounds);
            if (b == null || b[2] - b[0] <= 0 || b[3] - b[1] <= 0) continue; // 不可见
            keep.add(n);
        }
        Collections.sort(keep, BY_TOP);

        StringBuilder sb = new StringBuilder(2048);
        int used = 0;
        int written = 0;
        boolean truncated = false;
        for (int i = 0; i < keep.size(); i++) {
            if (written >= MAX_NODES) {
                truncated = true;
                break;
            }
            UiNode n = keep.get(i);
            StringBuilder line = new StringBuilder(64);
            line.append('[').append(n.index).append("] ").append(cut(nodeLine(n), NODE_LINE_MAX));
            int[] b = parseBounds(n.bounds);
            if (b != null) {
                line.append(" @(").append(b[0]).append(',').append(b[1])
                        .append(")-(").append(b[2]).append(',').append(b[3]).append(')');
            }
            String l = line.toString();
            if (used + l.length() + 1 > SCREEN_MAX) {
                truncated = true;
                break;
            }
            sb.append(l).append('\n');
            used += l.length() + 1;
            written++;
        }
        if (sb.length() == 0) sb.append("（屏幕上没有可操作的元素）\n");
        sb.append("可操作元素 ").append(keep.size()).append(" 个，已列出 ").append(written);
        if (truncated) sb.append("（超出上限已截断）");
        sb.append('。');
        return sb.toString();
    }

    /** 元素单行描述：优先 oneLine()，异常或空时用兜底描述。 */
    private static String nodeLine(UiNode n) {
        if (n == null) return "";
        String s = "";
        try {
            s = safe(n.oneLine());
        } catch (Throwable t) {
            Log.e(TAG, "oneLine 失败", t);
        }
        return (s.trim().length() == 0) ? describeNode(n) : s;
    }

    /** oneLine() 拿不到有效内容时的兜底描述（保证模型仍能看到元素属性与坐标）。 */
    private static String describeNode(UiNode n) {
        if (n == null) return "";
        StringBuilder sb = new StringBuilder(64);
        if (n.text != null && n.text.length() > 0) sb.append("text=").append(n.text);
        if (n.desc != null && n.desc.length() > 0) sb.append(" desc=").append(n.desc);
        if (n.cls != null && n.cls.length() > 0) sb.append(" class=").append(n.cls);
        if (n.viewId != null && n.viewId.length() > 0) sb.append(" id=").append(n.viewId);
        if (n.clickable) sb.append(" clickable");
        if (n.editable) sb.append(" editable");
        if (n.scrollable) sb.append(" scrollable");
        if (!n.enabled) sb.append(" disabled");
        if (n.checked) sb.append(" checked");
        if (n.focused) sb.append(" focused");
        return sb.toString();
    }

    private static int countActionable(List<UiNode> roots) {
        List<UiNode> flat = new ArrayList<UiNode>();
        collect(roots, flat);
        int n = 0;
        for (int i = 0; i < flat.size(); i++) {
            UiNode u = flat.get(i);
            if (u != null && (u.clickable || u.editable || u.scrollable
                    || (u.text != null && u.text.trim().length() > 0))) n++;
        }
        return n;
    }

    private static void collect(List<UiNode> roots, List<UiNode> out) {
        if (roots == null || out == null) return;
        for (int i = 0; i < roots.size(); i++) {
            UiNode n = roots.get(i);
            if (n == null) continue;
            out.add(n);
            if (n.children != null && !n.children.isEmpty()) collect(n.children, out);
        }
    }

    /** 解析 bounds "[x1,y1][x2,y2]"，解析不出来返回 null。 */
    private static int[] parseBounds(String s) {
        if (s == null) return null;
        int[] v = new int[4];
        int vi = 0;
        long cur = -1L;
        for (int i = 0; i < s.length() && vi < 4; i++) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') {
                if (cur < 0L) cur = 0L;
                cur = cur * 10L + (ch - '0');
                if (cur > 1000000L) cur = 1000000L;
            } else if (cur >= 0L) {
                v[vi++] = (int) cur;
                cur = -1L;
            }
        }
        if (cur >= 0L && vi < 4) v[vi++] = (int) cur;
        return (vi == 4) ? v : null;
    }

    private static int topOf(UiNode n) {
        int[] b = parseBounds(n == null ? null : n.bounds);
        return (b == null) ? Integer.MAX_VALUE : b[1];
    }

    private static int leftOf(UiNode n) {
        int[] b = parseBounds(n == null ? null : n.bounds);
        return (b == null) ? Integer.MAX_VALUE : b[0];
    }

    private static final Comparator<UiNode> BY_TOP = new Comparator<UiNode>() {
        public int compare(UiNode a, UiNode b) {
            int ya = topOf(a);
            int yb = topOf(b);
            if (ya != yb) return (ya < yb) ? -1 : 1;
            int xa = leftOf(a);
            int xb = leftOf(b);
            if (xa != xb) return (xa < xb) ? -1 : 1;
            return a.index - b.index;
        }
    };

    // ───────────────────────────── Prompt 组装 ─────────────────────────────

    private String systemPrompt(int step) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("你是一台 Android 手机上的 GUI 操作助手。你看不到屏幕画面，只能看到每轮消息里的「屏幕元素列表」，")
                .append("并通过工具去操作这台真机（工具走 Shizuku/ADB，动作立刻生效，没有撤销）。\n\n");
        sb.append("【任务】").append(opt.userTask == null ? "" : opt.userTask.trim()).append('\n');
        sb.append("【进度】第 ").append(step).append(" / ").append(opt.maxSteps).append(" 步\n\n");
        sb.append("【规则】\n");
        sb.append("1. 一次只做一步：每轮只调用一个工具，看到工具结果再决定下一步。\n");
        sb.append("2. 必须调用工具：只写文字不会被执行，文字只当你的思考。\n");
        sb.append("3. 屏幕元素一律用列表里的 [index]（如 tap_index、set_text）；需要坐标时用该行末尾 @(x1,y1)-(x2,y2) 的中心。\n");
        sb.append("4. 动作之后界面会变，不要凭记忆猜位置；不确定就先 ui_dump。\n");
        sb.append("5. 任务完成时调用 finish，summary 用一句中文说清做了什么、结果如何。\n");
        sb.append("6. 遇到登录、验证码、支付、权限弹窗，或任何不可逆 / 可能造成损失的操作，先调用 ask_user 让用户决定。\n");
        sb.append("7. 同一个动作连续失败两次就换方法（返回、换入口、先用 shell 查状态），不要死循环重试。\n");
        sb.append("8. shell 只在确有必要时使用，并在 reason 里写清原因；禁止 rm -rf、mkfs、dd 写块设备、改系统分区等危险命令。\n");
        sb.append("9. 不要点广告、不要订阅、不要代人输入隐私信息；实在找不到目标就当没完成，用 finish 说明卡在哪里。\n");
        sb.append("10. 回复要短：一句思考 + 一个工具调用即可。\n");

        ModelConfig mc = opt.model;
        if (mc != null && mc.systemPrompt != null && !mc.systemPrompt.trim().isEmpty()) {
            sb.append("\n【附加要求】\n").append(cut(mc.systemPrompt.trim(), 2000)).append('\n');
        }
        String f = foldedSummary();
        if (!f.isEmpty()) {
            sb.append("\n【更早的步骤（已折叠）】\n").append(f).append('\n');
        }
        return sb.toString();
    }

    private String screenBlock(int step, String screen) {
        StringBuilder sb = new StringBuilder(screen.length() + 256);
        sb.append("【第 ").append(step).append(" 步的屏幕】格式：[index] 文本 desc=… id=… 状态 @(x1,y1)-(x2,y2)\n");
        sb.append(screen);
        sb.append("\n请根据上面的屏幕决定下一步，并调用一个工具。");
        return sb.toString();
    }

    // ───────────────────────────── 历史管理 ─────────────────────────────

    private Turn newTurn() {
        Turn t = new Turn();
        turns.add(t);
        return t;
    }

    /** 只留最近 MAX_TURNS 轮，更早的折叠成"第N步 … → 结果"的摘要。 */
    private void trimTurns() {
        while (turns.size() >= MAX_TURNS) {
            Turn t = turns.remove(0);
            if (t != null && t.label != null && t.label.length() > 0) folded.add(t.label);
        }
        while (folded.size() > MAX_FOLDED) folded.remove(0);
    }

    private String foldedSummary() {
        if (folded.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(256);
        for (int i = 0; i < folded.size(); i++) {
            if (i > 0) sb.append("；\n");
            sb.append(folded.get(i));
        }
        return cut(sb.toString(), FOLD_MAX);
    }

    private void labelTurn(Turn t, int step) {
        if (t == null) return;
        StringBuilder sb = new StringBuilder(128);
        sb.append("第").append(step).append("步");
        for (int i = 0; i < t.msgs.size(); i++) {
            Message m = t.msgs.get(i);
            if (m == null || m.role == null) continue;
            if (m.role == Message.Role.ASSISTANT && m.toolCalls != null && !m.toolCalls.isEmpty()) {
                for (int k = 0; k < m.toolCalls.size(); k++) {
                    ToolCall tc = m.toolCalls.get(k);
                    if (tc == null) continue;
                    sb.append(' ').append(tc.name);
                    String a = tc.argumentsJson;
                    if (a != null && a.trim().length() > 0) sb.append('(').append(cut(a.trim(), 80)).append(')');
                }
            } else if (m.role == Message.Role.TOOL) {
                sb.append(" → ").append(cut(m.text == null ? "" : m.text, 80));
            }
        }
        t.label = cut(sb.toString(), 260);
    }

    private void addToolMsg(Turn cur, ToolCall tc, String content) {
        // tool_call_id 是 OpenAI/Anthropic 配对 tool 结果的硬要求：模型没给 id 时补一个稳定的，
        // 否则下一轮请求会 400（"tool message must have tool_call_id"）。
        String id = (tc == null || tc.id == null || tc.id.trim().isEmpty())
                ? "call_" + stepIndex + "_" + (allMessages.size())
                : tc.id;
        if (tc != null && (tc.id == null || tc.id.trim().isEmpty())) tc.id = id;
        String nm = (tc == null) ? "tool" : (tc.name == null || tc.name.isEmpty() ? "tool" : tc.name);
        Message m = Message.tool(id, nm, content == null ? "" : content);
        allMessages.add(m);
        if (cur != null) cur.msgs.add(m);
        emitChat(m);
    }

    private static Map<String, Object> parseArgs(ToolCall tc) {
        String raw = (tc == null) ? null : tc.argumentsJson;
        if (raw == null || raw.trim().length() == 0) return new LinkedHashMap<String, Object>();
        try {
            Map<String, Object> m = Json.obj(Json.parse(raw));
            return (m == null) ? new LinkedHashMap<String, Object>() : m;
        } catch (Throwable t) {
            Log.e(TAG, "工具参数不是合法 JSON：" + cut(raw, 200), t);
            return null;
        }
    }

    // ───────────────────────────── 用户交互 ─────────────────────────────

    /**
     * 阻塞等工作线程上的"等用户"：UI 调 {@link #provideUserInput(String)} 放行。
     * 返回 null 表示被 stop() 打断或超时。
     */
    public String waitForUser() {
        long start = System.currentTimeMillis();
        synchronized (userLock) {
            waitingUser = true;
            try {
                while (!userAnswered && !stopRequested && !Thread.currentThread().isInterrupted()) {
                    long left = MAX_USER_WAIT_MS - (System.currentTimeMillis() - start);
                    if (left <= 0L) break;
                    long slice = (left < 500L) ? left : 500L;
                    try {
                        userLock.wait(slice);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                waitingUser = false;
            }
            if (!userAnswered) return null;
            String v = pendingUserInput;
            pendingUserInput = null;
            userAnswered = false;
            return (v == null) ? "" : v;
        }
    }

    /** 面板式确认：问一句、等答案。返回 null 表示停止/超时。 */
    private String askConfirm(String question) {
        Message qm = Message.assistant("🙋 " + question);
        emitChat(qm);
        allMessages.add(qm);
        emitStep(stepIndex, "等待你确认：" + cut(question, 200));
        String ans = waitForUser();
        if (ans != null) {
            Message um = Message.user(ans);
            emitChat(um);
            allMessages.add(um);
        }
        return ans;
    }

    private static boolean yes(String ans) {
        if (ans == null) return false;
        String t = ans.trim().toLowerCase(Locale.US);
        if (t.length() == 0) return false;
        String[] okWords = {"允许", "同意", "确认", "继续", "可以", "好", "是", "y", "yes", "ok", "sure", "go"};
        for (int i = 0; i < okWords.length; i++) {
            if (t.startsWith(okWords[i])) return true;
        }
        return false;
    }

    // ───────────────────────────── 动作结果判定 ─────────────────────────────

    private boolean isDangerous(String cmd) {
        if (cmd == null) return false;
        String c = cmd.toLowerCase(Locale.US);
        String[] bad = {"rm -rf", "rm -r /", "mkfs", "dd if=", "dd of=", "fdisk", "mke2fs",
                "format ", "wipe ", "reboot", "shutdown", "pm uninstall", "pm clear",
                "settings put secure", "settings put global", "mount -o remount",
                "> /dev/block", "of=/dev/block", "chmod 777 /", "chown -r /"};
        for (int i = 0; i < bad.length; i++) {
            if (c.indexOf(bad[i]) >= 0) return true;
        }
        return false;
    }

    private int finishOk(String summary) {
        endOk = true;
        endSummary = (summary == null || summary.trim().length() == 0) ? "任务完成" : summary.trim();
        return OUT_FINISH;
    }

    private int finishFail(String summary) {
        endOk = false;
        endSummary = (summary == null || summary.trim().length() == 0) ? "任务未完成" : summary.trim();
        return OUT_FINISH;
    }

    private int finishStop(String summary) {
        endOk = false;
        endSummary = (summary == null || summary.trim().length() == 0) ? "已手动停止" : summary.trim();
        return OUT_FINISH;
    }

    // ───────────────────────────── 回调（切主线程） ─────────────────────────────

    private void emitStep(final int i, final String thought) {
        final String th = (thought == null) ? "" : thought;
        Log.d(TAG, "步骤 " + i + "：" + cut(th, 200));
        if (listener == null) return;
        Util.ui(new Runnable() {
            public void run() {
                try {
                    listener.onStep(i, th);
                } catch (Throwable t) {
                    Log.e(TAG, "onStep 回调异常", t);
                }
            }
        });
    }

    private void emitAction(final Action a, final String result) {
        final String r = (result == null) ? "" : result;
        Log.d(TAG, "动作 " + describeAction(a) + " → " + cut(r, 200));
        if (listener == null) return;
        Util.ui(new Runnable() {
            public void run() {
                try {
                    listener.onAction(a, r);
                } catch (Throwable t) {
                    Log.e(TAG, "onAction 回调异常", t);
                }
            }
        });
    }

    private void emitChat(final Message m) {
        if (m == null) return;
        if (listener == null) return;
        Util.ui(new Runnable() {
            public void run() {
                try {
                    listener.onChat(m);
                } catch (Throwable t) {
                    Log.e(TAG, "onChat 回调异常", t);
                }
            }
        });
    }

    private void emitFinish(final boolean ok, final String summary) {
        if (!finished.compareAndSet(false, true)) return;
        final String s = (summary == null) ? "" : summary;
        Log.d(TAG, "onFinish(" + ok + ", " + cut(s, 200) + ")");
        if (listener == null) return;
        Util.ui(new Runnable() {
            public void run() {
                try {
                    listener.onFinish(ok, s);
                } catch (Throwable t) {
                    Log.e(TAG, "onFinish 回调异常", t);
                }
            }
        });
    }

    private void notifyError(final Throwable t) {
        if (t == null) return;
        Log.e(TAG, "引擎错误", t);
        if (listener == null) return;
        Util.ui(new Runnable() {
            public void run() {
                try {
                    listener.onError(t);
                } catch (Throwable t2) {
                    Log.e(TAG, "onError 回调异常", t2);
                }
            }
        });
    }

    /** 启动阶段的失败（还没跑起来就挂了）。 */
    private void fail(Throwable t) {
        running = false;
        notifyError(t);
        java.util.Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("task", opt != null && opt.userTask != null ? opt.userTask : "");
        p.put("ok", Boolean.FALSE);
        p.put("summary", "启动失败：" + msg(t));
        p.put("steps", Integer.valueOf(0));
        p.put("messages", new ArrayList<Object>());
        try {
            EventBus.post(EventBus.RUN_CHAT, p);
        } catch (Throwable ignore) {
        }
        emitFinish(false, "启动失败：" + msg(t));
    }

    // ───────────────────────────── 结束分发 ─────────────────────────────

    private void postTranscript(boolean ok, String summary) {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("task", opt.userTask == null ? "" : opt.userTask);
        p.put("ok", Boolean.valueOf(ok));
        p.put("summary", summary == null ? "" : summary);
        p.put("steps", Integer.valueOf(stepIndex));

        List<Object> list = new ArrayList<Object>();
        for (int i = 0; i < allMessages.size(); i++) {
            Message m = allMessages.get(i);
            if (m == null) continue;
            Map<String, Object> e = new LinkedHashMap<String, Object>();
            e.put("role", (m.role == null) ? "user" : m.role.name().toLowerCase(Locale.US));
            e.put("text", m.text == null ? "" : m.text);
            if (m.toolName != null) e.put("tool", m.toolName);
            if (m.toolCallId != null) e.put("toolCallId", m.toolCallId);
            if (m.toolCalls != null && !m.toolCalls.isEmpty()) {
                List<Object> cs = new ArrayList<Object>();
                for (int k = 0; k < m.toolCalls.size(); k++) {
                    ToolCall tc = m.toolCalls.get(k);
                    if (tc == null) continue;
                    Map<String, Object> cm = new LinkedHashMap<String, Object>();
                    cm.put("id", tc.id == null ? "" : tc.id);
                    cm.put("name", tc.name == null ? "" : tc.name);
                    cm.put("arguments", tc.argumentsJson == null ? "" : tc.argumentsJson);
                    cs.add(cm);
                }
                e.put("toolCalls", cs);
            }
            list.add(e);
        }
        p.put("messages", list);
        EventBus.post(EventBus.RUN_CHAT, p);
    }

    // ───────────────────────────── 视觉 / 截图 ─────────────────────────────

    private File shotFile() {
        File dir = null;
        try {
            if (App.ctx() != null) dir = App.ctx().getCacheDir();
        } catch (Throwable t) {
            Log.e(TAG, "取 cacheDir 失败", t);
        }
        if (dir == null) dir = new File("/data/local/tmp");
        return new File(dir, "agent_shot_" + System.currentTimeMillis() + ".png");
    }

    /** 给多模态模型用：截一张图 → base64。任何一步失败都返回 null，不影响主循环。 */
    private String captureImageBase64() {
        File f = null;
        try {
            f = shotFile();
            Action a = actionOf(Action.Kind.SCREENSHOT, kv("path", f.getAbsolutePath()), "screenshot(vision)");
            Exec.run(a);
            if (!f.exists() || f.length() == 0L) {
                Log.d(TAG, "截图失败：文件为空");
                return null;
            }
            byte[] raw = readBytes(f);
            if (raw == null || raw.length == 0) return null;
            byte[] out = raw;
            if (raw.length > 1200 * 1024) {
                byte[] small = downscale(raw);
                if (small != null && small.length > 0) out = small;
            }
            if (out.length > 4 * 1024 * 1024) {
                Log.d(TAG, "截图过大，跳过视觉输入");
                return null;
            }
            return Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Throwable t) {
            Log.e(TAG, "截图编码失败", t);
            return null;
        } finally {
            if (f != null) {
                try {
                    f.delete();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static byte[] downscale(byte[] raw) {
        try {
            android.graphics.BitmapFactory.Options probe = new android.graphics.BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length, probe);
            int w = probe.outWidth;
            if (w <= 0) return null;
            int sample = 1;
            while ((w / (sample * 2)) >= 1000 && sample < 8) sample *= 2;
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inSampleSize = sample;
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
            if (bmp == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, bos);
            bmp.recycle();
            byte[] r = bos.toByteArray();
            try {
                bos.close();
            } catch (Throwable ignore) {
            }
            return r;
        } catch (Throwable t) {
            Log.e(TAG, "截图缩放失败", t);
            return null;
        }
    }

    private static byte[] readBytes(File f) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(f.length(), 8L * 1024L * 1024L));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Throwable t) {
            Log.e(TAG, "读文件失败：" + f, t);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    // ───────────────────────────── 工具 schema ─────────────────────────────

    /** 暴露给模型的工具定义（每次返回新实例，调用方可随意改）。 */
    public static List<Tool> tools() {
        List<Tool> ts = new ArrayList<Tool>();

        ts.add(new Tool("ui_dump", "重新读取当前屏幕的元素列表。动作之后界面变了、或者你不确定当前在哪里时使用。", objSchema()));

        Map<String, Object> p = objSchema();
        put(p, "x", prop("integer", "屏幕绝对像素 X 坐标（取元素行末尾 @(x1,y1)-(x2,y2) 的中心）"), true);
        put(p, "y", prop("integer", "屏幕绝对像素 Y 坐标"), true);
        ts.add(new Tool("tap", "按屏幕绝对像素坐标点一下。优先用 tap_index，坐标容易算错。", p));

        p = objSchema();
        put(p, "index", prop("integer", "屏幕元素编号 [index]，见屏幕列表每行开头"), true);
        ts.add(new Tool("tap_index", "按屏幕元素编号点击。**首选**：不用自己算坐标，也不会点偏。", p));

        p = objSchema();
        put(p, "x", prop("integer", "长按位置的像素 X 坐标"), true);
        put(p, "y", prop("integer", "长按位置的像素 Y 坐标"), true);
        put(p, "duration", prop("integer", "按住时长（毫秒），默认 800，范围 300-5000"), false);
        ts.add(new Tool("long_press", "在坐标处长按，用于呼出长按菜单、拖拽前按住。", p));

        p = objSchema();
        put(p, "x1", prop("integer", "起点 X"), true);
        put(p, "y1", prop("integer", "起点 Y"), true);
        put(p, "x2", prop("integer", "终点 X"), true);
        put(p, "y2", prop("integer", "终点 Y"), true);
        put(p, "duration", prop("integer", "滑动时长（毫秒），默认 300；越大越慢，翻页用 200-400"), false);
        ts.add(new Tool("swipe", "从一个坐标滑到另一个坐标：翻页、下拉刷新、拖动进度条都靠它。", p));

        p = objSchema();
        put(p, "text", prop("string", "要输入的完整文字（会替换输入框原有内容）"), true);
        ts.add(new Tool("type_text", "向当前已聚焦的输入框输入文字。输入前通常要先 tap_index 点一下输入框。", p));

        p = objSchema();
        put(p, "index", prop("integer", "输入框的屏幕元素编号"), true);
        put(p, "text", prop("string", "要写入的文字（替换原内容）"), true);
        ts.add(new Tool("set_text", "直接把文字写进编号为 index 的输入框，不必先点击聚焦。", p));

        p = objSchema();
        Map<String, Object> keyDef = prop("string", "按键名");
        ArrayList<Object> ks = new ArrayList<Object>();
        ks.add("back");
        ks.add("home");
        ks.add("recents");
        ks.add("enter");
        ks.add("delete");
        ks.add("tab");
        ks.add("space");
        ks.add("escape");
        keyDef.put("enum", ks);
        put(p, "key", keyDef, true);
        ts.add(new Tool("press_key", "按系统按键：back（返回）、home（桌面）、recents（多任务）、enter（回车）、delete（退格）等。", p));

        p = objSchema();
        put(p, "package", prop("string", "应用包名，如 com.android.settings"), true);
        ts.add(new Tool("launch_app", "用包名启动一个应用（等价于点击它的图标）。", p));

        p = objSchema();
        put(p, "url", prop("string", "完整链接，如 https://example.com"), true);
        ts.add(new Tool("open_url", "用默认浏览器或对应应用打开一个链接。", p));

        ts.add(new Tool("screenshot", "截一张当前屏幕保存到本机，返回文件路径（不会把画面内容给你看）。", objSchema()));

        p = objSchema();
        put(p, "ms", prop("integer", "等待毫秒数，0-30000，默认 1000"), false);
        ts.add(new Tool("wait", "等待一段时间，用于等界面加载、动画结束、缓冲完成。", p));

        p = objSchema();
        put(p, "command", prop("string", "要执行的 shell 命令，例如 dumpsys window | grep mCurrentFocus"), true);
        put(p, "reason", prop("string", "为什么要执行（一句话，中文）"), true);
        ts.add(new Tool("shell", "用 Shizuku/ADB 权限执行一条 shell 命令，返回 exit code 与输出。只在确实必要时使用。", p));

        p = objSchema();
        put(p, "question", prop("string", "要问用户的问题（中文，说清背景和你想让他做什么）"), true);
        ts.add(new Tool("ask_user", "暂停任务、向用户提问并等待回答。登录、验证码、支付、授权、不可逆操作前必须用。", p));

        p = objSchema();
        put(p, "summary", prop("string", "一句话说清做了什么、结果如何（中文）"), true);
        ts.add(new Tool("finish", "任务结束（无论成功还是确实做不到都调用它），并给出总结。", p));

        return ts;
    }

    private static Map<String, Object> objSchema() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("type", "object");
        m.put("properties", new LinkedHashMap<String, Object>());
        m.put("required", new ArrayList<Object>());
        return m;
    }

    private static Map<String, Object> prop(String type, String desc) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("type", type);
        m.put("description", desc);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static void put(Map<String, Object> schema, String name, Map<String, Object> def, boolean required) {
        Object props = schema.get("properties");
        if (props instanceof Map) ((Map<String, Object>) props).put(name, def);
        if (required) {
            Object req = schema.get("required");
            if (req instanceof List) ((List<Object>) req).add(name);
        }
    }

    // ───────────────────────────── 小工具 ─────────────────────────────

    private static Map<String, Object> kv(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (pairs == null) return m;
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            m.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return m;
    }

    private static String jsonOf(Map<String, Object> m) {
        try {
            return Json.write(m);
        } catch (Throwable t) {
            return String.valueOf(m);
        }
    }

    private static String safe(String s) {
        return (s == null) ? "" : s;
    }

    /** 单行截断到 n 个字符（超过补 …），换行/连续空白压成一个空格。 */
    private static String cut(String s, int n) {
        if (s == null) return "";
        String t = squeeze(s);
        if (n <= 0) return "";
        if (t.length() <= n) return t;
        return t.substring(0, n) + "…";
    }

    /** 把 \r\n\t 和连续空白压成单个空格并去首尾空白。 */
    private static String squeeze(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        boolean lastSpace = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t' || c == '\u00A0') c = ' ';
            if (c == ' ') {
                if (lastSpace) continue;
                lastSpace = true;
            } else {
                lastSpace = false;
            }
            sb.append(c);
        }
        int a = 0;
        int b = sb.length();
        while (a < b && sb.charAt(a) == ' ') a++;
        while (b > a && sb.charAt(b - 1) == ' ') b--;
        return sb.substring(a, b);
    }

    private static String msg(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.trim().length() == 0) m = t.getClass().getSimpleName();
        return m;
    }

    private static String describeCalls(List<ToolCall> calls) {
        StringBuilder sb = new StringBuilder("准备执行：");
        for (int i = 0; i < calls.size(); i++) {
            ToolCall tc = calls.get(i);
            if (tc == null) continue;
            if (i > 0) sb.append("、");
            sb.append(tc.name);
            if (tc.argumentsJson != null && tc.argumentsJson.trim().length() > 0) {
                sb.append('(').append(cut(tc.argumentsJson, 80)).append(')');
            }
        }
        return sb.toString();
    }

    private static String describeAction(Action a) {
        if (a == null) return "无效动作";
        StringBuilder sb = new StringBuilder();
        sb.append(a.kind == null ? "动作" : a.kind.name());
        if (a.args != null && !a.args.isEmpty()) {
            sb.append(' ').append(cut(jsonOf(a.args), 160));
        }
        return sb.toString();
    }

    private void sleepStep() {
        long d = opt.stepDelayMs;
        if (d <= 0L) return;
        if (d > 10000L) d = 10000L;
        sleepQuiet(d);
    }

    /** 可被 stop() 立刻打断的 sleep。 */
    private void sleepQuiet(long ms) {
        if (ms <= 0L) return;
        long end = System.currentTimeMillis() + ms;
        while (true) {
            if (stopRequested) return;
            long left = end - System.currentTimeMillis();
            if (left <= 0L) return;
            long slice = (left < 200L) ? left : 200L;
            try {
                Thread.sleep(slice);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ───────────────────────────── 执行桥 ─────────────────────────────

    /**
     * Action 执行桥。约定的入口是 {@code com.dsh.agent.automation.Executor.run(Action)}；
     * 但它可能返回 String / boolean / void（签名未定），所以用反射调用，并按返回类型翻译成一句话结果。
     * 读不到 Executor 时退回到 InputController 的静态方法，保证循环不会整条断掉。
     */
    private static final class Exec {

        private static boolean looked = false;
        private static java.lang.reflect.Method runMethod;

        private static synchronized void lookup() {
            if (looked) return;
            looked = true;
            try {
                Class<?> c = Class.forName("com.dsh.agent.automation.Executor");
                java.lang.reflect.Method[] ms = c.getMethods();
                java.lang.reflect.Method argAction = null;
                for (int i = 0; i < ms.length; i++) {
                    java.lang.reflect.Method m = ms[i];
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length != 1 || !Action.class.isAssignableFrom(pt[0])) continue;
                    String n = m.getName();
                    if (!"run".equals(n) && !"execute".equals(n)) continue;
                    if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                    if (argAction == null) argAction = m;
                    if (String.class.equals(m.getReturnType())) { // 最想要 String 版本
                        argAction = m;
                        break;
                    }
                }
                if (argAction != null) {
                    try {
                        argAction.setAccessible(true);
                    } catch (Throwable ignore) {
                    }
                    runMethod = argAction;
                    Log.d(TAG, "使用 Executor." + argAction.getName() + " 执行动作");
                } else {
                    Log.d(TAG, "Executor 里找不到 run(Action)，改用 InputController 兜底");
                }
            } catch (Throwable t) {
                Log.e(TAG, "找不到 Executor，改用 InputController 兜底", t);
            }
        }

        static String run(Action a) {
            if (a == null) return "动作无效（Action 为空）";
            lookup();
            if (runMethod != null) {
                try {
                    Object r = runMethod.invoke(null, a);
                    return describe(r);
                } catch (Throwable t) {
                    Throwable cause = t;
                    if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) {
                        cause = t.getCause();
                    }
                    Log.e(TAG, "Executor 执行失败：" + a.kind, cause);
                    return "执行失败：" + msg(cause);
                }
            }
            return fallback(a);
        }

        private static String describe(Object r) {
            if (r == null) return "ok";
            if (r instanceof Boolean) return ((Boolean) r).booleanValue() ? "ok" : "失败（执行器返回 false）";
            return String.valueOf(r);
        }

        /** Executor 不可用时的最小兜底：直接打到 InputController。 */
        private static String fallback(Action a) {
            Map<String, Object> g = (a.args == null) ? new LinkedHashMap<String, Object>() : a.args;
            String cls = "com.dsh.agent.automation.InputController";
            try {
                Object r;
                if (a.kind == null) return "执行失败：动作类型为空";
                switch (a.kind) {
                    case TAP_XY:
                    case CLICK:
                        r = call(cls, "click", new Class<?>[]{int.class, int.class},
                                new Object[]{Integer.valueOf(Json.i(g, "x", 0)), Integer.valueOf(Json.i(g, "y", 0))});
                        break;
                    case LONG_CLICK:
                        r = call(cls, "longClick", new Class<?>[]{int.class, int.class, int.class},
                                new Object[]{Integer.valueOf(Json.i(g, "x", 0)), Integer.valueOf(Json.i(g, "y", 0)),
                                        Integer.valueOf(Json.i(g, "ms", 800))});
                        break;
                    case SWIPE:
                        r = call(cls, "swipe", new Class<?>[]{int.class, int.class, int.class, int.class, int.class},
                                new Object[]{Integer.valueOf(Json.i(g, "x1", 0)), Integer.valueOf(Json.i(g, "y1", 0)),
                                        Integer.valueOf(Json.i(g, "x2", 0)), Integer.valueOf(Json.i(g, "y2", 0)),
                                        Integer.valueOf(Json.i(g, "ms", 300))});
                        break;
                    case TYPE:
                        r = call(cls, "type", new Class<?>[]{String.class},
                                new Object[]{Json.str(g, "text", "")});
                        break;
                    case KEY:
                        r = call(cls, "key", new Class<?>[]{String.class},
                                new Object[]{Json.str(g, "key", "back")});
                        break;
                    case LAUNCH_APP:
                        r = call(cls, "launch", new Class<?>[]{String.class, String.class},
                                new Object[]{Json.str(g, "package", Json.str(g, "pkg", "")), null});
                        break;
                    case OPEN_URL:
                        r = call(cls, "openUrl", new Class<?>[]{String.class},
                                new Object[]{Json.str(g, "url", "")});
                        break;
                    case SCREENSHOT:
                        r = call(cls, "screenshotTo", new Class<?>[]{String.class},
                                new Object[]{Json.str(g, "path", "/data/local/tmp/agent_shot.png")});
                        break;
                    default:
                        return "执行失败：Executor 不可用，且 " + a.kind + " 没有兜底实现";
                }
                return describe(r);
            } catch (Throwable t) {
                Log.e(TAG, "InputController 兜底也失败：" + a.kind, t);
                return "执行失败：" + msg(t);
            }
        }

        private static Object call(String cls, String name, Class<?>[] sig, Object[] args) throws Exception {
            Class<?> c = Class.forName(cls);
            java.lang.reflect.Method m = c.getMethod(name, sig);
            try {
                m.setAccessible(true);
            } catch (Throwable ignore) {
            }
            return m.invoke(null, args);
        }
    }
}
