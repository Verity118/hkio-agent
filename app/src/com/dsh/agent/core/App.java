package com.dsh.agent.core;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 自定义 Application：持有 applicationContext、全局任务执行器、主线程投递，
 * 并提供「异步初始化完成」的通知（{@link #whenReady}）。
 *
 * <p>初始化在 {@link #onCreate()} 里丢到后台线程做：加载模型列表
 * （{@code com.dsh.agent.llm.ModelStore}）与密钥库（{@code com.dsh.agent.store.SecureStore}）。
 * 这两个类由其他模块提供，这里用反射触碰，避免 core 包对 llm/store 包产生编译期依赖，
 * 也让 core 能单独编译、单独跑单元测试。反射失败只记日志，不影响启动。</p>
 *
 * <p>线程池：核心 4 / 最大 32 / 队列 128，队列满则退化为调用线程执行（不丢任务、不抛异常）。
 * 所有长任务都应走 {@link #io()}，所有 UI 回调走 {@link #ui(Runnable)}。</p>
 */
public final class App extends Application {

    private static final String TAG = "App";

    /** 全局初始化完成回调。 */
    public interface ReadyCb {
        void onReady();
    }

    // ------------------------------------------------------------------ 常量

    private static final int CORE_THREADS = 4;
    private static final int MAX_THREADS = 32;
    private static final int QUEUE_CAPACITY = 128;
    private static final long KEEPALIVE_SEC = 30L;

    // ------------------------------------------------------------------ 单例

    private static volatile App INSTANCE;
    /** 只保存 applicationContext，绝不保存 Activity。 */
    private static volatile Context APP_CTX;

    private static volatile Handler MAIN;
    private static final Object LOCK = new Object();

    /** 后台初始化是否完成。 */
    private static volatile boolean READY = false;
    /** ready 之前登记的等待者；ready 之后清空。 */
    private static final List<ReadyCb> PENDING = new ArrayList<ReadyCb>();

    private static final AtomicInteger THREAD_NO = new AtomicInteger(1);

    private static volatile ExecutorService POOL;

    // ------------------------------------------------------------------ 生命周期

    @Override
    public void onCreate() {
        super.onCreate();
        INSTANCE = this;
        Context c = getApplicationContext();
        APP_CTX = (c == null) ? this : c;

        installCrashHandler();
        Log.d(TAG, "onCreate, pid=" + android.os.Process.myPid());

        // 后台初始化；失败也只记日志
        try {
            io().execute(new Runnable() {
                @Override
                public void run() {
                    long t0 = System.currentTimeMillis();
                    try {
                        initModels();
                        initSecure();
                    } finally {
                        // 无论成功与否都置 ready，避免 UI 永远等初始化
                        markReady(System.currentTimeMillis() - t0);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "schedule init failed, marking ready anyway", t);
            markReady(0L);
        }
    }

    @Override
    public void onTerminate() {
        Log.d(TAG, "onTerminate");
        shutdown();
        super.onTerminate();
    }

    // ------------------------------------------------------------------ 对外

    /** 应用单例；在 onCreate 之前调用会返回 null。 */
    public static App get() {
        return INSTANCE;
    }

    /** 全局 applicationContext（不会泄漏 Activity）。 */
    public static Context ctx() {
        Context c = APP_CTX;
        App a = INSTANCE;
        if (c != null) return c;
        if (a != null) return a;
        // 极端情况：Application 还没创建，用反射兜底拿 ActivityThread 的 context 并缓存
        synchronized (LOCK) {
            if (APP_CTX == null) {
                try {
                    Object at = Class.forName("android.app.ActivityThread")
                            .getMethod("currentActivityThread").invoke(null);
                    Object app = at.getClass().getMethod("getApplication").invoke(at);
                    if (app instanceof Context) APP_CTX = ((Context) app).getApplicationContext();
                } catch (Throwable ignored) {
                    // 拿不到就让调用方自己处理 null
                }
            }
            return APP_CTX;
        }
    }

    /** 全局初始化是否完成。 */
    public static boolean ready() {
        return READY;
    }

    /**
     * 初始化完成后在主线程回调。
     * 已经 ready 时立即（当前就在主线程）或尽快（其他线程 → post 到主线程）回调。
     */
    public static void whenReady(final ReadyCb cb) {
        if (cb == null) return;
        if (READY) {
            // 已 ready：主线程上立刻执行，其他线程 post 过去
            ui(new Runnable() {
                @Override
                public void run() { cb.onReady(); }
            });
            return;
        }
        synchronized (LOCK) {
            if (!READY) {
                PENDING.add(cb);
                return;
            }
        }
        // 竞态：加锁时刚好 ready 了
        ui(new Runnable() {
            @Override
            public void run() { cb.onReady(); }
        });
    }

    /** 全局有界线程池（核心 4 / 最大 32 / 队列 128）。 */
    public static ExecutorService io() {
        ExecutorService p = POOL;
        if (p == null || p.isShutdown()) {
            synchronized (LOCK) {
                p = POOL;
                if (p == null || p.isShutdown()) {
                    p = newPool();
                    POOL = p;
                }
            }
        }
        return p;
    }

    /**
     * 把任务投到主线程；已在主线程则立即执行。
     * 任务抛的异常写进日志后吞掉，不会把 App 打崩（日志里能看到完整栈）。
     */
    public static void ui(Runnable r) {
        if (r == null) return;
        Looper main = Looper.getMainLooper();
        if (main != null && Looper.myLooper() == main) {
            try {
                r.run();
            } catch (Throwable t) {
                Log.e(TAG, "ui task failed", t);
            }
            return;
        }
        runOnMain(r);
    }

    /** 关闭线程池（不等待，避免卡主线程）；之后 {@link #io()} 会按需重建。 */
    public static void shutdown() {
        ExecutorService p;
        synchronized (LOCK) {
            p = POOL;
            POOL = null;
        }
        if (p == null) return;
        try {
            p.shutdownNow();
        } catch (Throwable t) {
            Log.e(TAG, "shutdown failed", t);
        }
    }

    // ------------------------------------------------------------------ 内部

    private static ExecutorService newPool() {
        ThreadFactory tf = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dsh-io-" + THREAD_NO.getAndIncrement());
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            }
        };
        // 队列满 → 调用线程执行：不丢任务，也不会把 RejectedExecution 抛到 UI
        RejectedExecutionHandler reject = new ThreadPoolExecutor.CallerRunsPolicy();
        ThreadPoolExecutor ex = new ThreadPoolExecutor(
                CORE_THREADS, MAX_THREADS, KEEPALIVE_SEC, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(QUEUE_CAPACITY), tf, reject);
        ex.allowCoreThreadTimeOut(true);
        return ex;
    }

    private static Handler mainHandler() {
        Handler h = MAIN;
        if (h == null) {
            synchronized (LOCK) {
                h = MAIN;
                if (h == null) {
                    h = new Handler(Looper.getMainLooper());
                    MAIN = h;
                }
            }
        }
        return h;
    }

    private static void runOnMain(final Runnable r) {
        try {
            mainHandler().post(new Runnable() {
                @Override
                public void run() {
                    try {
                        r.run();
                    } catch (Throwable t) {
                        Log.e(TAG, "main task failed", t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "post to main failed", t);
        }
    }

    /** 初始化完成：置标志位，把等待者搬到主线程执行。 */
    private static void markReady(long costMs) {
        List<ReadyCb> toRun;
        synchronized (LOCK) {
            if (READY) return;
            READY = true;
            toRun = new ArrayList<ReadyCb>(PENDING);
            PENDING.clear();
        }
        Log.d(TAG, "ready in " + costMs + "ms, callbacks=" + toRun.size());
        for (final ReadyCb cb : toRun) {
            ui(new Runnable() {
                @Override
                public void run() { cb.onReady(); }
            });
        }
        try {
            EventBus.post(EventBus.STATUS, "ready");
        } catch (Throwable ignored) {
            // 没人监听也没关系
        }
    }

    /** 触发 ModelStore 类加载（文件与本模块同级：SharedPreferences "models"）。 */
    private static void initModels() {
        try {
            Class<?> c = Class.forName("com.dsh.agent.llm.ModelStore");
            Object n = c.getMethod("list").invoke(null);
            int size = (n instanceof List) ? ((List<?>) n).size() : -1;
            Log.d(TAG, "ModelStore loaded, models=" + size);
        } catch (ClassNotFoundException e) {
            Log.d(TAG, "ModelStore not present, skip");
        } catch (Throwable t) {
            Log.e(TAG, "ModelStore init failed", t);
        }
    }

    /** 触发 SecureStore 类加载；密钥是惰性解密，这里只验证可用性。 */
    private static void initSecure() {
        try {
            Class<?> c = Class.forName("com.dsh.agent.store.SecureStore");
            Object k = c.getMethod("keys").invoke(null);
            int size = (k instanceof java.util.Collection) ? ((java.util.Collection<?>) k).size() : -1;
            Log.d(TAG, "SecureStore loaded, keys=" + size);
        } catch (ClassNotFoundException e) {
            Log.d(TAG, "SecureStore not present, skip");
        } catch (Throwable t) {
            // Keystore 在部分定制 ROM 上会异常，不能因此让 App 起不来
            Log.e(TAG, "SecureStore init failed", t);
        }
    }

    // ------------------------------------------------------------------ 便捷

    /** 取 SharedPreferences（默认 MODE_PRIVATE）。 */
    public static SharedPreferences prefs(String name) {
        Context c = ctx();
        if (c == null) throw new IllegalStateException("App.ctx() is null");
        return c.getSharedPreferences(name, Context.MODE_PRIVATE);
    }

    /** 崩溃时把栈写进内存日志，方便「设置 → 导出日志」看到。 */
    private static void installCrashHandler() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    Log.e(TAG, "uncaught on thread " + (t == null ? "?" : t.getName()), e);
                    saveCrash(t, e);
                    writeCrashFile(t, e);
                } catch (Throwable ignored) {
                    // 已经在崩溃路径上，不再制造新异常
                }
                if (prev != null && prev != this) {
                    prev.uncaughtException(t, e);
                }
            }
        });
    }

    /** 崩溃时把完整栈写到应用外部目录，便于排查（读不到 logcat 时靠它）。 */
    private static void writeCrashFile(Thread t, Throwable e) {
        try {
            Context c = ctx();
            if (c == null) return;
            java.io.File dir = c.getExternalFilesDir(null);
            if (dir == null) dir = c.getFilesDir();
            if (dir == null) return;
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "crash.log");
            java.io.StringWriter sw = new java.io.StringWriter();
            java.io.PrintWriter pw = new java.io.PrintWriter(sw);
            pw.println("=== " + new java.util.Date() + " thread=" + (t == null ? "?" : t.getName()) + " ===");
            e.printStackTrace(pw);
            pw.flush();
            byte[] data = sw.toString().getBytes("UTF-8");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true);
            try {
                fos.write(data);
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static final String DIAG_PREF = "dsh_diag";
    private static final String K_LAST_CRASH = "last_crash";

    /** 崩溃时把栈存进 SharedPreferences，下次启动可以在界面上展示。 */
    private static void saveCrash(Thread t, Throwable e) {
        try {
            Context c = ctx();
            if (c == null) return;
            java.io.StringWriter sw = new java.io.StringWriter();
            java.io.PrintWriter pw = new java.io.PrintWriter(sw);
            pw.println("=== " + new java.util.Date() + " thread=" + (t == null ? "?" : t.getName()) + " ===");
            e.printStackTrace(pw);
            pw.flush();
            c.getSharedPreferences(DIAG_PREF, Context.MODE_PRIVATE)
                    .edit().putString(K_LAST_CRASH, sw.toString()).commit();
        } catch (Throwable ignored) {}
    }

    /** 最近一次未捕获崩溃的栈；没有返回空串。 */
    public static String lastCrash() {
        try {
            Context c = ctx();
            if (c == null) return "";
            String s = c.getSharedPreferences(DIAG_PREF, Context.MODE_PRIVATE)
                    .getString(K_LAST_CRASH, "");
            return s == null ? "" : s;
        } catch (Throwable t) {
            return "";
        }
    }

    public static void clearLastCrash() {
        try {
            Context c = ctx();
            if (c == null) return;
            c.getSharedPreferences(DIAG_PREF, Context.MODE_PRIVATE)
                    .edit().remove(K_LAST_CRASH).commit();
        } catch (Throwable ignored) {}
    }

    /** 线程池快照，给设置页显示用；不可用的时候返回空串。 */
    public static String poolStats() {
        ExecutorService p = POOL;
        if (!(p instanceof ThreadPoolExecutor)) return "";
        ThreadPoolExecutor e = (ThreadPoolExecutor) p;
        return "pool active=" + e.getActiveCount()
                + " pool=" + e.getPoolSize()
                + " queue=" + e.getQueue().size();
    }
}
