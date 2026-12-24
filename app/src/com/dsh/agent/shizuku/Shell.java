package com.dsh.agent.shizuku;

import android.os.Looper;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 统一命令执行入口：Shizuku → Root（su）→ 普通应用权限，逐级回退。
 *
 * <p>约定：
 * <ul>
 *   <li>命令统一由 {@code /system/bin/sh -c <cmd>} 执行；</li>
 *   <li>Shizuku 走 {@code ShizukuGateway.newProcess(String[], String[], String)}（反射调用，
 *       避免与网关实现细节强耦合；网关返回 {@link Process} 或自带进程对象都可）；</li>
 *   <li>Root 走 {@code su -c <cmd>}；</li>
 *   <li>最后回退 {@code Runtime.exec}（普通应用权限，多数系统命令会失败）。</li>
 * </ul>
 *
 * <p>线程约定：{@link #exec(String, int)} 会阻塞，<b>不要在 UI 线程调用</b>；
 * {@link #execAsync(String, Cb)} 立即返回，行回调与完成回调都在主线程（通过 {@link Util#ui}）。
 *
 * <p>退出码约定：
 * <ul>
 *   <li>{@code >= 0}：命令真实退出码；</li>
 *   <li>{@link #CODE_TIMEOUT}（-1）：超时，进程已被终止；</li>
 *   <li>{@link #CODE_CANCELLED}（-2）：被 {@link #cancelAll()} 终止；</li>
 *   <li>{@link #CODE_NO_BACKEND}（-3）：没有任何可用执行后端；</li>
 *   <li>{@link #CODE_BAD_ARGS}（-4）：参数非法（空命令）。</li>
 * </ul>
 */
public final class Shell {

    private static final String TAG = "Shell";

    /** 系统 shell。 */
    private static final String SH = "/system/bin/sh";

    /** 单次命令保留输出上限（stdout + stderr 合计）：512KB。 */
    private static final int MAX_OUTPUT = 512 * 1024;

    /** 单行最长保留字符数，防止二进制输出撑爆内存。 */
    private static final int MAX_LINE_CHARS = 16 * 1024;

    private static final int DEFAULT_TIMEOUT_SEC = 30;

    /** 上次成功的后端在多长时间内保持优先。 */
    private static final long PREFER_STICKY_MS = 20L * 1000L;

    /** Shizuku 失败后的冷却时间。 */
    private static final long SHIZUKU_COOLDOWN_MS = 60L * 1000L;

    /** Root 被拒绝后的冷却时间。 */
    private static final long ROOT_COOLDOWN_MS = 5L * 60L * 1000L;

    /** su 直接起不来（没装/被拒）后的短冷却，避免每条命令都白试一次。 */
    private static final long ROOT_SPAWN_COOLDOWN_MS = 60L * 1000L;

    public static final int CODE_OK = 0;
    public static final int CODE_TIMEOUT = -1;
    public static final int CODE_CANCELLED = -2;
    public static final int CODE_NO_BACKEND = -3;
    public static final int CODE_BAD_ARGS = -4;

    private static final int B_SHIZUKU = 1;
    private static final int B_ROOT = 2;
    private static final int B_DIRECT = 3;

    private Shell() {}

    // ------------------------------------------------------------------ 模型

    /** 执行结果。字段按契约公开，便于 UI 直接取用。 */
    public static final class Result {
        public int code;
        public String out;
        public String err;

        public Result() {
            this(CODE_OK, "", "");
        }

        public Result(int code, String out, String err) {
            this.code = code;
            this.out = out == null ? "" : out;
            this.err = err == null ? "" : err;
        }

        /** 契约要求：stdout + 换行 + stderr。 */
        public String all() {
            String o = out == null ? "" : out;
            String e = err == null ? "" : err;
            return e.isEmpty() ? o : (o + "\n" + e);
        }

        public boolean ok() {
            return code == 0;
        }

        @Override
        public String toString() {
            return "Result{code=" + code + ", out=" + out.length() + "字符, err=" + err.length() + "字符}";
        }
    }

    /** 流式回调。所有回调都切到主线程。 */
    public interface Cb {
        void onLine(String line, boolean isErr);

        void onDone(Result r);
    }

    // ------------------------------------------------------------------ 状态

    private static final Set<Run> RUNNING =
            Collections.newSetFromMap(new ConcurrentHashMap<Run, Boolean>());

    private static final ThreadFactory TIMER_FACTORY = new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "shell-timer");
            t.setDaemon(true);
            return t;
        }
    };

    private static final ScheduledExecutorService TIMER =
            Executors.newScheduledThreadPool(2, TIMER_FACTORY);

    /** 0=未知；否则是上次成功的后端。 */
    private static volatile int preferred = 0;
    private static volatile long preferredAt = 0L;

    /** 最后成功执行命令的方式："shizuku" / "root" / "none"。 */
    private static volatile String lastWorking = "none";

    /** 是否至少成功执行过一条命令（用来区分“还没跑过”和“只有普通权限”）。 */
    private static volatile boolean ranOnce = false;

    /** Root 是否已确认可用（至少成功执行过一次）。 */
    private static volatile boolean rootVerified = false;

    private static volatile long shizukuBlockedUntil = 0L;
    private static volatile long rootBlockedUntil = 0L;

    private static volatile String lastShizukuReason = "";
    private static volatile String lastRootReason = "";

    // ------------------------------------------------------------------ 公开 API

    public static int defaultTimeoutSec() {
        return DEFAULT_TIMEOUT_SEC;
    }

    /** 上次成功执行命令的方式：shizuku / root / none（普通应用权限）。 */
    public static String lastWorkingMode() {
        return lastWorking;
    }

    /** 同步执行，后台线程调用。 */
    public static Result exec(String cmd, int timeoutSec) {
        if (isMainThread()) {
            Log.d(TAG, "注意：exec() 在主线程调用，会卡住界面；应改用 execAsync()");
        }
        return execute(cmd, normalizeTimeout(timeoutSec), null, 0);
    }

    /** 同步执行（语义同 exec，额外打印非零退出码，方便命令助手排查）。 */
    public static Result execChecked(String cmd, int timeoutSec) {
        Result r = exec(cmd, timeoutSec);
        if (r.code != CODE_OK) {
            Log.d(TAG, "execChecked code=" + r.code + " cmd=" + preview(cmd)
                    + " err=" + preview(r.err));
        }
        return r;
    }

    /** 异步流式执行；本方法立即返回，回调在主线程。 */
    public static void execAsync(final String cmd, final Cb cb) {
        execAsync(cmd, DEFAULT_TIMEOUT_SEC, cb);
    }

    /** 异步流式执行，可指定超时（秒）；本方法立即返回，回调在主线程。 */
    public static void execAsync(final String cmd, int timeoutSec, final Cb cb) {
        final int timeout = normalizeTimeout(timeoutSec);
        submitIo(new Runnable() {
            @Override
            public void run() {
                execute(cmd, timeout, cb, 0);
            }
        });
    }

    /**
     * 异步流式执行，并传入环境变量数组（每项形如 {@code KEY=value}）。
     * 环境变量不会写进命令日志，避免令牌泄露到导出的日志里。
     */
    public static void execAsync(final String cmd, final String[] env, int timeoutSec, final Cb cb) {
        final int timeout = normalizeTimeout(timeoutSec);
        submitIo(new Runnable() {
            @Override
            public void run() {
                execute(cmd, env, timeout, cb, 0);
            }
        });
    }

    /**
     * 只用 App 自身权限（普通应用 uid）异步执行，不走 Shizuku / Root。
     * 用于运行 App 自带的可执行文件（nativeLibraryDir 里的 lib*.so），避免高权限后端
     * 读不到应用私有目录。
     */
    public static void execAsyncDirect(final String cmd, final String[] env, int timeoutSec, final Cb cb) {
        final int timeout = normalizeTimeout(timeoutSec);
        submitIo(new Runnable() {
            @Override
            public void run() {
                execute(cmd, env, timeout, cb, B_DIRECT);
            }
        });
    }

    /**
     * 以指定 uid 执行。uid=0 需要 Root；uid=2000（shell）走正常三级回退；
     * 其他 uid 需要 Root 链式 su 切换。没有 Root 时如实返回失败，不冒充成功。
     */
    public static Result execAs(int uid, String cmd, int timeoutSec) {
        final int timeout = normalizeTimeout(timeoutSec);
        final String command = cmd == null ? "" : cmd.trim();
        if (command.length() == 0) {
            return new Result(CODE_BAD_ARGS, "", "命令为空");
        }
        if (uid == 0) {
            Result r = execute(command, timeout, null, B_ROOT);
            if (r.code == CODE_NO_BACKEND) {
                r.err = "需要 Root 才能以 uid=0 执行；" + r.err;
            }
            return r;
        }
        if (uid == android.os.Process.myUid()) {
            return execute(command, timeout, null, B_DIRECT);
        }
        if (uid == android.os.Process.SHELL_UID) {
            return execute(command, timeout, null, 0);
        }
        // 其他 uid：su <uid> -c '<cmd>'，必须由 root 执行外层。
        String inner = "su " + uid + " -c " + shq(command);
        Result r = execute(inner, timeout, null, B_ROOT);
        if (r.code == CODE_NO_BACKEND) {
            r.err = "需要 Root 才能以 uid=" + uid + " 执行；" + r.err;
        }
        return r;
    }

    /** 用 {@code command -v} 判断可执行文件；找不到返回空串。 */
    public static String which(String bin) {
        if (bin == null) return "";
        String b = bin.trim();
        if (b.length() == 0 || b.length() > 200) return "";
        for (int i = 0; i < b.length(); i++) {
            char ch = b.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z')
                    || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '.' || ch == '_' || ch == '-' || ch == '/' || ch == '+' || ch == ':';
            if (!ok) return "";
        }
        Result r = exec("command -v " + b, 8);
        if (r.code != 0) return "";
        String[] lines = r.out.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String s = lines[i].trim();
            if (s.length() > 0) return s;
        }
        return "";
    }

    /** 中文说明当前执行方式，给 UI / 命令助手展示。 */
    public static String describeMode() {
        String last = lastWorking;
        if ("shizuku".equals(last)) return "Shizuku（shell 权限，uid=2000），上一条命令已成功";
        if ("root".equals(last)) return "Root（su，uid=0），上一条命令已成功";
        if ("none".equals(last) && ranOnce) {
            return "普通应用权限（非 root/shell，多数系统命令会失败）";
        }
        if (Gateway.isAlive()) {
            return "Shizuku 已连接（" + Gateway.modeName() + "），尚未执行过命令";
        }
        if (System.currentTimeMillis() < rootBlockedUntil) {
            return "Shizuku 未连接、Root 已被拒绝；只能使用普通应用权限";
        }
        return "Shizuku 未连接；执行时将依次尝试 Shizuku → Root → 普通权限";
    }

    /** 当前还在运行的命令数（给 UI 显示“执行中”）。 */
    public static int runningCount() {
        return RUNNING.size();
    }

    /** 终止由某个 Cb 发起的异步命令（找不到就什么也不做）。 */
    public static boolean cancel(Cb cb) {
        if (cb == null) return false;
        int n = 0;
        for (Run run : RUNNING) {
            if (run != null && run.pump != null && run.pump.belongsTo(cb)) {
                run.cancel();
                n++;
            }
        }
        if (n > 0) Log.d(TAG, "cancel：终止 " + n + " 个命令");
        return n > 0;
    }

    /** 终止当前全部命令。 */
    public static void cancelAll() {
        int n = 0;
        for (Run run : RUNNING) {
            if (run != null) {
                run.cancel();
                n++;
            }
        }
        if (n > 0) Log.d(TAG, "cancelAll：终止 " + n + " 个命令");
    }

    // ------------------------------------------------------------------ 执行主体

    private static int normalizeTimeout(int timeoutSec) {
        return timeoutSec > 0 ? timeoutSec : DEFAULT_TIMEOUT_SEC;
    }

    private static Result execute(String cmd, int timeoutSec, Cb cb, int onlyBackend) {
        return execute(cmd, null, timeoutSec, cb, onlyBackend);
    }

    private static Result execute(String cmd, String[] env, int timeoutSec, Cb cb, int onlyBackend) {
        final String command = cmd == null ? "" : cmd.trim();
        final int timeout = normalizeTimeout(timeoutSec);
        if (command.length() == 0) {
            Result r = new Result(CODE_BAD_ARGS, "", "命令为空");
            if (cb != null) notifyDone(cb, r);
            return r;
        }

        LinePump pump = null;
        if (cb != null) {
            pump = new LinePump(cb);
            pump.start();
        }
        Result result;
        try {
            result = runWithFallback(command, env, timeout, pump, onlyBackend);
        } catch (Throwable t) {
            Log.e(TAG, "执行异常: " + preview(command), t);
            result = new Result(CODE_NO_BACKEND, "", "Shell 内部错误：" + shortMsg(t));
        }
        // onLine 一定先于 onDone：泵只在 finish 后才排空队列并回调结束。
        if (pump != null) pump.finish(result);
        return result;
    }

    private static Result runWithFallback(String command, String[] env, int timeout, LinePump pump, int onlyBackend) {
        List<Integer> order = onlyBackend != 0
                ? Collections.singletonList(Integer.valueOf(onlyBackend))
                : backendOrder();

        Result last = null;
        for (int i = 0; i < order.size(); i++) {
            final int backend = order.get(i).intValue();
            final boolean hasNext = i < order.size() - 1;

            Proc proc;
            try {
                proc = spawn(backend, command, env);
            } catch (Throwable t) {
                noteBackendFailure(backend, t);
                last = new Result(CODE_NO_BACKEND, "",
                        "[" + backendLabel(backend) + " 不可用] " + shortMsg(t));
                continue;
            }

            Run run = new Run(backend, command, timeout);
            run.proc = proc;
            run.pump = pump;
            RUNNING.add(run);
            Log.d(TAG, "执行[" + backendLabel(backend) + "] "
                    + (env != null && env.length > 0 ? "(带环境变量) " : "") + preview(command));
            Result r;
            try {
                r = collect(run, pump);
            } finally {
                RUNNING.remove(run);
            }

            if (backend == B_ROOT && r.code == CODE_OK) {
                rootVerified = true;
            }

            if (shouldFallback(backend, r, hasNext)) {
                if (backend == B_ROOT) {
                    rootVerified = false;
                    rootBlockedUntil = System.currentTimeMillis() + ROOT_COOLDOWN_MS;
                    Log.d(TAG, "Root 不可用（无输出且失败），回退下一后端");
                }
                last = r;
                if (pump != null) {
                    // 丢弃这次尝试还没派发的输出，避免重复/误导的行。
                    pump.restart();
                }
                continue;
            }

            recordWorking(backend, r);
            Log.d(TAG, "完成[" + backendLabel(backend) + "] code=" + r.code
                    + " out=" + r.out.length() + "字符 err=" + preview(r.err));
            return r;
        }

        if (last != null) return last;
        return new Result(CODE_NO_BACKEND, "", "没有可用的执行方式（Shizuku / Root / 普通权限均不可用）");
    }

    /**
     * 后端顺序：最近 20 秒内成功的后端优先，其余按 Shizuku → Root → 普通权限。
     * 冷却中的后端直接跳过，避免每条命令都白试一次。
     */
    private static List<Integer> backendOrder() {
        long now = System.currentTimeMillis();
        List<Integer> list = new ArrayList<Integer>(3);
        int pref = preferred;
        boolean sticky = (now - preferredAt) <= PREFER_STICKY_MS;
        if (sticky && pref == B_SHIZUKU && now >= shizukuBlockedUntil) {
            list.add(Integer.valueOf(B_SHIZUKU));
        } else if (sticky && pref == B_ROOT && now >= rootBlockedUntil) {
            list.add(Integer.valueOf(B_ROOT));
        }
        if (!list.contains(Integer.valueOf(B_SHIZUKU)) && now >= shizukuBlockedUntil) {
            list.add(Integer.valueOf(B_SHIZUKU));
        }
        if (!list.contains(Integer.valueOf(B_ROOT)) && now >= rootBlockedUntil) {
            list.add(Integer.valueOf(B_ROOT));
        }
        list.add(Integer.valueOf(B_DIRECT));
        return list;
    }

    /**
     * 只有当“高权限根本没起来”时才换下一个后端，避免同一条命令被执行两次。
     * Root 特例：su 存在但没授权时通常静默失败，这里用「无输出 + 失败/拒绝」判定。
     * Shizuku 特例：shell 权限被拒（明确 permission denied）时降级到 Root 重试。
     */
    private static boolean shouldFallback(int backend, Result r, boolean hasNext) {
        if (!hasNext) return false;
        if (r.code == CODE_TIMEOUT || r.code == CODE_CANCELLED) return false;
        if (r.code == CODE_OK) return false;
        if (backend == B_SHIZUKU) {
            return r.out.length() == 0 && looksLikeDenied(r.err);
        }
        if (backend != B_ROOT) return false;
        if (rootVerified) return false;
        if (r.out.length() > 0) return false;
        return r.err.length() == 0 || looksLikeDenied(r.err);
    }

    private static void recordWorking(int backend, Result r) {
        if (r.code == CODE_TIMEOUT || r.code == CODE_CANCELLED || r.code == CODE_BAD_ARGS) return;
        lastWorking = backendKey(backend);
        ranOnce = true;
        if (backend == B_DIRECT) {
            // 普通权限只是兜底：不算“优先后端”，下次仍先试 Shizuku / Root。
            return;
        }
        preferred = backend;
        preferredAt = System.currentTimeMillis();
    }

    // ------------------------------------------------------------------ 后端启动

    private static Proc spawn(int backend, String command, String[] env) throws Exception {
        long now = System.currentTimeMillis();
        if (backend == B_SHIZUKU) {
            if (now < shizukuBlockedUntil) throw new IOException("Shizuku 暂不可用（冷却中）");
            if (!Gateway.isAlive()) throw new IOException("Shizuku 服务未连接");
            Object remote = Gateway.newProcess(new String[] { SH, "-c", command }, env, "/");
            if (remote == null) throw new IOException("ShizukuGateway.newProcess 返回 null");
            return Gateway.wrap(remote);
        }
        if (backend == B_ROOT) {
            if (now < rootBlockedUntil) throw new IOException("Root 暂不可用（此前被拒绝）");
            return spawnRoot(command, env);
        }
        return spawnDirect(command, env);
    }

    private static Proc spawnRoot(String command, String[] env) throws IOException {
        IOException last = null;
        String[] suBins = new String[] { "su", "/system/bin/su", "/system/xbin/su", "/sbin/su" };
        for (int i = 0; i < suBins.length; i++) {
            try {
                Process p = Runtime.getRuntime().exec(
                        new String[] { suBins[i], "-c", command }, env, new File("/"));
                return new JavaProc(p);
            } catch (IOException e) {
                last = e;
            } catch (Throwable t) {
                last = new IOException(shortMsg(t));
            }
        }
        throw last != null ? last : new IOException("su 不可用");
    }

    private static Proc spawnDirect(String command, String[] env) throws IOException {
        Process p = Runtime.getRuntime().exec(
                new String[] { SH, "-c", command }, env, new File("/"));
        return new JavaProc(p);
    }

    private static void noteBackendFailure(int backend, Throwable t) {
        String reason = shortMsg(t);
        if (backend == B_SHIZUKU) {
            if (!reason.equals(lastShizukuReason)) {
                lastShizukuReason = reason;
                Log.d(TAG, "Shizuku 不可用: " + reason);
            }
            if (isPermissionProblem(reason)) {
                shizukuBlockedUntil = System.currentTimeMillis() + SHIZUKU_COOLDOWN_MS;
            }
        } else if (backend == B_ROOT) {
            if (!reason.equals(lastRootReason)) {
                lastRootReason = reason;
                Log.d(TAG, "Root 不可用: " + reason);
            }
            rootBlockedUntil = System.currentTimeMillis() + ROOT_SPAWN_COOLDOWN_MS;
        }
    }

    // ------------------------------------------------------------------ 进程读取

    private static Result collect(Run run, LinePump pump) {
        final Proc proc = run.proc;
        InputStream in;
        InputStream errIn;
        try {
            in = proc.getInputStream();
            errIn = proc.getErrorStream();
        } catch (Throwable t) {
            run.done.set(true);
            destroy(proc);
            return new Result(CODE_NO_BACKEND, "",
                    "[" + backendLabel(run.backend) + "] 无法读取进程输出: " + shortMsg(t));
        }
        run.in = in;
        run.errIn = errIn;

        final InputStream fin = in;
        final InputStream ferr = errIn;
        Thread tOut = new Thread(new Runnable() {
            @Override
            public void run() {
                readStream(run, fin, false, pump);
            }
        }, "shell-out");
        Thread tErr = new Thread(new Runnable() {
            @Override
            public void run() {
                readStream(run, ferr, true, pump);
            }
        }, "shell-err");
        tOut.setDaemon(true);
        tErr.setDaemon(true);
        tOut.start();
        tErr.start();

        final Run r = run;
        final int[] exit = new int[] { Integer.MIN_VALUE };
        final CountDownLatch exitLatch = new CountDownLatch(1);
        Thread waiter = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    exit[0] = r.proc.waitFor();
                } catch (Throwable t) {
                    if (!r.done.get() && !r.timedOut && !r.cancelled) {
                        Log.d(TAG, "waitFor 异常: " + shortMsg(t));
                    }
                } finally {
                    exitLatch.countDown();
                }
            }
        }, "shell-wait");
        waiter.setDaemon(true);
        r.waiter = waiter;
        waiter.start();

        // 主线程用 latch 等，而不是无限 join：到点就杀进程，最多再多等一点点收尾输出。
        boolean exited;
        try {
            exited = exitLatch.await(r.timeoutSec, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exited = false;
        }
        if (!exited) {
            r.timedOut = true;
            Log.d(TAG, "命令超时(" + r.timeoutSec + "s)，终止: " + preview(r.cmd));
            destroy(proc);
        }

        joinQuietly(tOut, exited ? 1500L : 250L);
        joinQuietly(tErr, exited ? 1500L : 250L);
        if (!exited || tOut.isAlive() || tErr.isAlive()) {
            // 子进程可能被其它进程持有管道（例如 & 后台任务），关流解除读阻塞。
            closeQuietly(r.in);
            closeQuietly(r.errIn);
            joinQuietly(tOut, 250L);
            joinQuietly(tErr, 250L);
        }
        if (!exited) {
            try {
                exitLatch.await(500L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        r.done.set(true);

        int code;
        String extra = "";
        if (run.cancelled) {
            code = CODE_CANCELLED;
            extra = "[cancelled] 已被 cancelAll() 终止";
        } else if (run.timedOut) {
            code = CODE_TIMEOUT;
            extra = "[timeout] 执行超时（" + run.timeoutSec + "s），已强制终止（timeout）";
        } else if (exit[0] != Integer.MIN_VALUE) {
            code = exit[0];
        } else {
            code = CODE_TIMEOUT;
            extra = "[timeout] 未取到退出码，进程可能已被系统回收（timeout）";
        }

        String out;
        String err;
        synchronized (run.bufLock) {
            out = run.outBuf.toString();
            err = run.errBuf.toString();
        }
        if (extra.length() > 0) err = joinLine(err, extra);
        return new Result(code, out, err);
    }

    private static void readStream(Run run, InputStream in, boolean isErr, LinePump pump) {
        if (in == null) return;
        Reader reader = null;
        StringBuilder line = new StringBuilder(256);
        try {
            reader = new InputStreamReader(in, "UTF-8");
            char[] buf = new char[2048];
            int n;
            while ((n = reader.read(buf)) != -1) {
                for (int i = 0; i < n; i++) {
                    char c = buf[i];
                    if (c == '\n') {
                        emitLine(run, line, isErr, pump);
                        line.setLength(0);
                    } else if (c != '\r') {
                        if (line.length() < MAX_LINE_CHARS) {
                            line.append(c);
                        } else if (line.length() == MAX_LINE_CHARS) {
                            line.append('…');
                        }
                    }
                }
            }
            if (line.length() > 0) emitLine(run, line, isErr, pump);
        } catch (Throwable t) {
            if (!run.done.get() && !run.timedOut && !run.cancelled && !isStreamClosed(t)) {
                Log.d(TAG, (isErr ? "stderr" : "stdout") + " 读取中断: " + shortMsg(t));
            }
        } finally {
            closeQuietly(reader);
        }
    }

    private static void emitLine(Run run, StringBuilder line, boolean isErr, LinePump pump) {
        if (line == null) return;
        String text = line.toString();
        boolean kept = appendLine(run, text, isErr);
        if (pump == null) return;
        if (kept) {
            pump.offer(text, isErr);
        } else if (markTruncationNotified(run)) {
            pump.offer("[输出已截断]", isErr);
        }
    }

    private static boolean appendLine(Run run, String text, boolean isErr) {
        synchronized (run.bufLock) {
            StringBuilder b = isErr ? run.errBuf : run.outBuf;
            int len = text.length();
            int need = len + 1;
            if (run.used + need <= MAX_OUTPUT) {
                b.append(text).append('\n');
                run.used += need;
                return true;
            }
            int room = MAX_OUTPUT - run.used;
            if (room > 1) {
                int keep = Math.min(len, room - 1);
                b.append(text, 0, keep).append('\n');
                run.used += keep + 1;
            }
            if (!run.truncated) {
                run.truncated = true;
                b.append("[输出已截断]\n");
            }
            return false;
        }
    }

    private static boolean markTruncationNotified(Run run) {
        synchronized (run.bufLock) {
            if (run.truncationNotified) return false;
            run.truncationNotified = true;
            return true;
        }
    }

    // ------------------------------------------------------------------ 流式回调泵

    /**
     * 单条命令一个泵：读线程只入队，泵在 App.io() 里串行取出并切主线程回调，
     * 保证行顺序且不阻塞 UI。
     */
    private static final class LinePump {
        private static final class Item {
            final String text;
            final boolean isErr;
            final int gen;

            Item(String text, boolean isErr, int gen) {
                this.text = text;
                this.isErr = isErr;
                this.gen = gen;
            }
        }

        private final LinkedBlockingQueue<Item> queue = new LinkedBlockingQueue<Item>();
        private final Cb cb;
        private final AtomicBoolean started = new AtomicBoolean(false);
        private volatile Result pendingDone;
        private volatile boolean finishRequested;
        /** 回退到下一个后端时递增，丢弃上一条命令残留的行。 */
        private volatile int gen = 0;

        LinePump(Cb cb) {
            this.cb = cb;
        }

        boolean belongsTo(Cb other) {
            return cb != null && cb == other;
        }

        void start() {
            if (!started.compareAndSet(false, true)) return;
            submitIo(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            });
        }

        void offer(String line, boolean isErr) {
            if (finishRequested) return;
            queue.offer(new Item(line == null ? "" : line, isErr, gen));
        }

        /** 换后端重试：清掉未派发的旧输出。 */
        void restart() {
            gen = gen + 1;
            queue.clear();
        }

        void finish(Result r) {
            pendingDone = r == null ? new Result(CODE_NO_BACKEND, "", "内部错误") : r;
            finishRequested = true;
        }

        private void loop() {
            while (true) {
                Item item;
                try {
                    item = queue.poll(100L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    continue;
                }
                if (item != null) {
                    if (item.gen == gen) dispatchLine(item);
                    continue;
                }
                if (finishRequested) {
                    Item extra;
                    while ((extra = queue.poll()) != null) {
                        if (extra.gen == gen) dispatchLine(extra);
                    }
                    dispatchDone(pendingDone);
                    return;
                }
            }
        }

        private void dispatchLine(Item item) {
            final String text = item.text;
            final boolean isErr = item.isErr;
            Util.ui(new Runnable() {
                @Override
                public void run() {
                    try {
                        cb.onLine(text, isErr);
                    } catch (Throwable ignored) {
                        // 回调异常不能影响命令执行
                    }
                }
            });
        }

        private void dispatchDone(final Result r) {
            Util.ui(new Runnable() {
                @Override
                public void run() {
                    try {
                        cb.onDone(r);
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
    }

    private static void notifyDone(final Cb cb, final Result r) {
        Util.ui(new Runnable() {
            @Override
            public void run() {
                try {
                    cb.onDone(r);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    // ------------------------------------------------------------------ 进程封装

    private interface Proc {
        InputStream getInputStream() throws IOException;

        InputStream getErrorStream() throws IOException;

        int waitFor() throws IOException;

        void destroy();
    }

    private static final class JavaProc implements Proc {
        private final Process process;

        JavaProc(Process p) {
            this.process = p;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return process.getInputStream();
        }

        @Override
        public InputStream getErrorStream() throws IOException {
            return process.getErrorStream();
        }

        @Override
        public int waitFor() throws IOException {
            try {
                return process.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待进程被中断", e);
            }
        }

        @Override
        public void destroy() {
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 网关返回的自定义进程对象（非 java.lang.Process 时用反射调用）。 */
    private static final class ReflectiveProc implements Proc {
        private final Object target;
        private final Method mIn;
        private final Method mErr;
        private final Method mWait;
        private final Method mDestroy;

        ReflectiveProc(Object target, Method mIn, Method mErr, Method mWait, Method mDestroy) {
            this.target = target;
            this.mIn = mIn;
            this.mErr = mErr;
            this.mWait = mWait;
            this.mDestroy = mDestroy;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return (InputStream) invoke(mIn, "getInputStream");
        }

        @Override
        public InputStream getErrorStream() throws IOException {
            return (InputStream) invoke(mErr, "getErrorStream");
        }

        @Override
        public int waitFor() throws IOException {
            Object o = invoke(mWait, "waitFor");
            if (o instanceof Number) return ((Number) o).intValue();
            throw new IOException("waitFor 返回值不是数字: " + o);
        }

        @Override
        public void destroy() {
            try {
                mDestroy.invoke(target);
            } catch (Throwable ignored) {
            }
        }

        private Object invoke(Method m, String name) throws IOException {
            try {
                return m.invoke(target);
            } catch (Throwable t) {
                Throwable cause = unwrap(t);
                throw new IOException(name + " 失败: " + shortMsg(cause));
            }
        }
    }

    // ------------------------------------------------------------------ Shizuku 网关桥

    /**
     * 反射桥接 ShizukuGateway，避免与网关实现细节在编译期强耦合。
     * 期望签名：{@code static ShizukuProcess newProcess(String[] cmd, String[] env, String dir)}；
     * 返回 java.lang.Process（含 ShizukuRemoteProcess）时直接使用，否则反射读取三个流。
     */
    private static final class Gateway {
        private static final String CLASS_NAME = "com.dsh.agent.shizuku.ShizukuGateway";

        private static volatile boolean looked = false;
        private static volatile Class<?> cached = null;
        private static volatile String loadError = "";

        static Class<?> cls() {
            if (!looked) {
                synchronized (Gateway.class) {
                    if (!looked) {
                        try {
                            cached = Class.forName(CLASS_NAME);
                        } catch (Throwable t) {
                            cached = null;
                            loadError = shortMsg(t);
                        }
                        looked = true;
                    }
                }
            }
            return cached;
        }

        static boolean isAlive() {
            Class<?> c = cls();
            if (c == null) return false;
            try {
                Method m = c.getMethod("isAlive");
                Object o = m.invoke(null);
                return (o instanceof Boolean) && ((Boolean) o).booleanValue();
            } catch (Throwable t) {
                return false;
            }
        }

        static String modeName() {
            Class<?> c = cls();
            if (c == null) return "未接入";
            try {
                Method m = c.getMethod("mode");
                Object o = m.invoke(null);
                if (o == null) return "UNKNOWN";
                if (o instanceof Enum) return ((Enum<?>) o).name();
                return String.valueOf(o);
            } catch (Throwable t) {
                return "UNKNOWN";
            }
        }

        static Object newProcess(String[] cmd, String[] env, String dir) throws Exception {
            Class<?> c = cls();
            if (c == null) {
                throw new IOException("找不到 ShizukuGateway（" + (loadError.length() == 0 ? "类未实现" : loadError) + "）");
            }
            Method[] methods = candidates(c);
            Exception last = null;
            for (int i = 0; i < methods.length; i++) {
                Method m = methods[i];
                if (!m.getName().equals("newProcess")) continue;
                if (!Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (!preferredShape(ps)) continue;
                Object[] args = buildArgs(ps, cmd, env, dir);
                if (args == null) continue;
                try {
                    m.setAccessible(true);
                } catch (Throwable ignored) {
                }
                try {
                    return m.invoke(null, args);
                } catch (InvocationTargetException e) {
                    last = new IOException(shortMsg(unwrap(e)));
                } catch (Throwable t) {
                    last = new IOException(shortMsg(t));
                }
            }
            if (last != null) throw last;
            throw new NoSuchMethodException("ShizukuGateway 没有可用的 newProcess 方法");
        }

        static Proc wrap(Object remote) throws IOException {
            if (remote instanceof Process) {
                return new JavaProc((Process) remote);
            }
            Class<?> c = remote.getClass();
            try {
                Method mIn = noArg(c, "getInputStream");
                Method mErr = noArg(c, "getErrorStream");
                Method mWait = noArg(c, "waitFor");
                Method mDestroy = noArg(c, "destroy");
                return new ReflectiveProc(remote, mIn, mErr, mWait, mDestroy);
            } catch (Throwable t) {
                throw new IOException("Shizuku 进程对象缺少必要方法: " + shortMsg(t));
            }
        }

        /** 契约形状 (String[], String[], String) 优先，其余放后面。 */
        private static boolean preferredShape(Class<?>[] ps) {
            return ps.length == 3 || ps.length == 1;
        }

        /** 公开方法 + 本类声明的非公开方法（网关可能写成包内可见）。 */
        private static Method[] candidates(Class<?> c) {
            Method[] pub = c.getMethods();
            Method[] own;
            try {
                own = c.getDeclaredMethods();
            } catch (Throwable t) {
                return pub;
            }
            if (own.length == 0) return pub;
            Method[] all = new Method[pub.length + own.length];
            int n = 0;
            for (int i = 0; i < pub.length; i++) all[n++] = pub[i];
            for (int i = 0; i < own.length; i++) all[n++] = own[i];
            return all;
        }

        private static Method noArg(Class<?> c, String name) throws NoSuchMethodException {
            Method m;
            try {
                m = c.getMethod(name);
            } catch (NoSuchMethodException e) {
                m = c.getDeclaredMethod(name);
            }
            try {
                m.setAccessible(true);
            } catch (Throwable ignored) {
            }
            return m;
        }

        private static Object[] buildArgs(Class<?>[] ps, String[] cmd, String[] env, String dir) {
            if (ps.length == 3) {
                Object[] a = new Object[3];
                for (int i = 0; i < 3; i++) {
                    if (ps[i] == String[].class) {
                        a[i] = (i == 0 ? cmd : env);
                    } else if (ps[i] == String.class) {
                        a[i] = (i == 2 ? dir : joinCmd(cmd));
                    } else {
                        return null;
                    }
                }
                return a;
            }
            if (ps.length == 1) {
                if (ps[0] == String[].class) return new Object[] { cmd };
                if (ps[0] == String.class) return new Object[] { joinCmd(cmd) };
            }
            return null;
        }

        private static String joinCmd(String[] argv) {
            if (argv == null || argv.length == 0) return "";
            if (argv.length == 3 && "-c".equals(argv[1])) {
                return argv[0] + " -c " + shq(argv[2]);
            }
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < argv.length; i++) {
                if (i > 0) b.append(' ');
                b.append(shq(argv[i]));
            }
            return b.toString();
        }
    }

    // ------------------------------------------------------------------ 小工具

    private static final class Run {
        final int backend;
        final String cmd;
        final int timeoutSec;
        final Object bufLock = new Object();
        final StringBuilder outBuf = new StringBuilder();
        final StringBuilder errBuf = new StringBuilder();
        int used = 0;
        boolean truncated = false;
        boolean truncationNotified = false;
        volatile boolean timedOut = false;
        volatile boolean cancelled = false;
        final AtomicBoolean done = new AtomicBoolean(false);
        volatile Proc proc;
        volatile InputStream in;
        volatile InputStream errIn;
        volatile Thread waiter;
        volatile LinePump pump;

        Run(int backend, String cmd, int timeoutSec) {
            this.backend = backend;
            this.cmd = cmd;
            this.timeoutSec = timeoutSec;
        }

        void cancel() {
            cancelled = true;
            destroy(proc);
            closeQuietly(in);
            closeQuietly(errIn);
        }
    }

    private static void submitIo(Runnable r) {
        if (r == null) return;
        try {
            App.io().execute(r);
            return;
        } catch (Throwable t) {
            Log.d(TAG, "App.io() 不可用，改用独立线程: " + shortMsg(t));
        }
        try {
            Thread t = new Thread(r, "shell-io");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t2) {
            Log.e(TAG, "无法启动执行线程", t2);
        }
    }

    private static void destroy(Proc p) {
        if (p == null) return;
        try {
            p.destroy();
        } catch (Throwable t) {
            Log.d(TAG, "destroy 失败: " + shortMsg(t));
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Throwable ignored) {
        }
    }

    private static void joinQuietly(Thread t, long ms) {
        if (t == null || ms <= 0) return;
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean isMainThread() {
        try {
            return Looper.myLooper() == Looper.getMainLooper();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean looksLikeDenied(String err) {
        if (err == null || err.length() == 0) return false;
        String e = err.toLowerCase(Locale.US);
        return e.contains("permission denied")
                || e.contains("not allowed")
                || e.contains("access denied")
                || e.contains("no permission")
                || e.contains("su: invalid")
                || e.contains("su: not found")
                || e.contains("su binary")
                || e.contains("must be root")
                || e.contains("only root");
    }

    private static boolean isStreamClosed(Throwable t) {
        if (t == null) return false;
        String m = t.getMessage();
        if (m == null) return false;
        String s = m.toLowerCase(Locale.US);
        return s.contains("stream closed") || s.contains("bad file descriptor")
                || s.contains("closed") && s.contains("stream");
    }

    private static boolean isPermissionProblem(String reason) {
        if (reason == null) return false;
        String r = reason.toLowerCase(Locale.US);
        return r.contains("permission")
                || r.contains("denied")
                || r.contains("not allowed")
                || r.contains("securityexception");
    }

    private static String joinLine(String base, String line) {
        if (base == null || base.length() == 0) return line;
        if (base.endsWith("\n")) return base + line;
        return base + "\n" + line;
    }

    private static String shq(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static Throwable unwrap(Throwable t) {
        while (t instanceof InvocationTargetException && t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    private static String shortMsg(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        String s = t.getClass().getSimpleName() + (m == null || m.length() == 0 ? "" : ": " + m);
        return Util.ellipsize(s, 200);
    }

    /** 日志里永远不输出超过 400 字符的命令 / 输出。 */
    private static String preview(String s) {
        return Util.ellipsize(s, 400);
    }

    private static String backendKey(int backend) {
        if (backend == B_SHIZUKU) return "shizuku";
        if (backend == B_ROOT) return "root";
        return "none";
    }

    private static String backendLabel(int backend) {
        if (backend == B_SHIZUKU) return "Shizuku";
        if (backend == B_ROOT) return "Root";
        return "普通权限";
    }
}
