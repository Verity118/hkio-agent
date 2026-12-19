package com.dsh.agent.shizuku;

import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;

import com.dsh.agent.core.App;
import com.dsh.agent.core.EventBus;
import com.dsh.agent.core.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shizuku / Root 执行通道网关。
 *
 * <p>状态机（{@link Mode}）：
 * <pre>
 *            ┌──────────── binder 存活 + 已授权 ────────────▶ SHIZUKU (uid = 服务端 uid)
 *   NONE ────┤
 *            ├──── binder 存活 + 未授权 ──▶ NONE（状态文案「已运行，未授权」，可 requestPermission）
 *            ├──── binder 不在 + 本进程 uid=2000 ──▶ ADB_LOCAL
 *            └──── binder 不在 + su 可用 ──▶ ROOT
 * </pre>
 * 所有探测结果都缓存在静态字段里：{@link #mode()} 只读缓存，绝不触发 IO / Binder。
 * {@link #refresh()} 负责重新探测并 {@code post(EventBus.STATUS, statusText())}。
 *
 * <p>权限流程：{@link #requestPermission()} 只在 binder 存活且未授权时调用
 * {@code Shizuku.requestPermission(REQUEST_CODE)}；结果由静态初始化时注册一次的
 * {@code OnRequestPermissionResultListener} 收（不会重复注册）。
 * {@link #ensure(Cb)} 是给 UI 的一步到位：探测 → 需要就弹授权 → 等结果 / 超时。
 *
 * <p>进程包装见 {@link ShizukuProcess}：优先反射 {@code Shizuku.newProcess}（13.1.5 里它是
 * private，反射才够得着），失败则直接对 IShizukuService binder 发事务 8 拿 IRemoteProcess。
 */
public final class ShizukuGateway {

    private static final String TAG = "Shizuku";

    /** 权限请求码，只要求同一次请求回调用得上。 */
    public static final int REQUEST_CODE = 0x53;

    /** binder 存活但用户点过拒绝后，等待结果的最长时间。 */
    private static final long PERMISSION_TIMEOUT_MS = 90_000L;

    /** Root 探测结果的缓存时长。 */
    private static final long ROOT_CACHE_MS = 10_000L;

    /** su 探测超时。 */
    private static final long ROOT_PROBE_TIMEOUT_MS = 3_000L;

    private static final String SERVICE_DESCRIPTOR = "moe.shizuku.server.IShizukuService";
    private static final int TX_NEW_PROCESS = 8;

    public enum Mode { NONE, SHIZUKU, ROOT, ADB_LOCAL }

    /** 一次性回调。 */
    public interface Cb {
        void onResult(boolean ok, String msg);
    }

    // ------------------------------------------------------------ 状态缓存

    private static volatile Mode sMode = Mode.NONE;
    private static volatile boolean sBinderAlive = false;
    private static volatile boolean sPermissionGranted = false;
    private static volatile int sUid = -1;
    /** Shizuku API 是否可用：0 未探测 / 1 可用 / -1 不可用（缺 AIDL 类等）。 */
    private static volatile int sApiState = 0;
    private static volatile String sApiError = "";

    private static volatile boolean sRootProbing = false;
    private static volatile boolean sRootChecked = false;
    private static volatile boolean sRootAvailable = false;
    private static volatile long sRootCheckedAt = 0L;

    private static final AtomicBoolean sListenersInited = new AtomicBoolean(false);
    private static volatile boolean sRequesting = false;

    private static final Object LOCK = new Object();
    private static Cb sPendingCb;
    private static long sPendingSince;

    private ShizukuGateway() {}

    // ------------------------------------------------------------ 静态初始化
    // 只在这里注册一次监听；整个流程都裹 try/catch，保证本类初始化永不失败。
    static {
        try {
            registerListeners();
        } catch (Throwable t) {
            sApiState = -1;
            sApiError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.e(TAG, "Shizuku 监听注册失败", t);
        }
    }

    private static void registerListeners() {
        if (!sListenersInited.compareAndSet(false, true)) {
            return;
        }
        // 第一次触碰 Shizuku 会触发它的 <clinit>；缺 moe.shizuku.server.* AIDL 类时
        // 这里会抛 NoClassDefFoundError / ExceptionInInitializerError，交由上层 catch 降级。
        try {
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(new rikka.shizuku.Shizuku.OnBinderReceivedListener() {
                @Override
                public void onBinderReceived() {
                    Log.d(TAG, "Shizuku binder 已连接");
                    refresh();
                }
            });
        } catch (Throwable t) {
            markApiBroken(t);
            return;
        }
        try {
            rikka.shizuku.Shizuku.addBinderDeadListener(new rikka.shizuku.Shizuku.OnBinderDeadListener() {
                @Override
                public void onBinderDead() {
                    Log.d(TAG, "Shizuku binder 已断开");
                    sBinderAlive = false;
                    sPermissionGranted = false;
                    sUid = -1;
                    recomputeMode();
                    postStatus();
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "addBinderDeadListener 失败", t);
        }
        try {
            rikka.shizuku.Shizuku.addRequestPermissionResultListener(
                    new rikka.shizuku.Shizuku.OnRequestPermissionResultListener() {
                        @Override
                        public void onRequestPermissionResult(int requestCode, int grantResult) {
                            if (requestCode != REQUEST_CODE) {
                                return;
                            }
                            onPermissionResult(grantResult == 0 || grantResult == 1);
                        }
                    });
        } catch (Throwable t) {
            Log.e(TAG, "addRequestPermissionResultListener 失败", t);
        }
        sApiState = 1;
        Log.d(TAG, "Shizuku 监听已注册");
    }

    private static void markApiBroken(Throwable t) {
        sApiState = -1;
        sApiError = (t instanceof NoClassDefFoundError || t instanceof ExceptionInInitializerError
                || t instanceof ClassNotFoundException)
                ? "Shizuku API 初始化失败（缺少 moe.shizuku.server AIDL 类）"
                : ("Shizuku API 初始化失败：" + t.getClass().getSimpleName() + " " + t.getMessage());
        Log.e(TAG, sApiError, t);
    }

    /** 保证 API 与监听都就绪；返回 false 表示 shizuku jar 根本用不了。 */
    private static boolean ensureApi() {
        if (sApiState == 1) {
            return true;
        }
        if (sApiState == -1) {
            return false;
        }
        try {
            registerListeners();
        } catch (Throwable t) {
            markApiBroken(t);
        }
        return sApiState == 1;
    }

    // ------------------------------------------------------------ 查询

    /** 当前执行通道（缓存值，不发 IO）。 */
    public static Mode mode() {
        return sMode;
    }

    /**
     * Shizuku 服务是否存活（只看 binder，不看授权）。
     * 想判断「现在能不能真的跑命令」用 {@link #canRun()}。
     */
    public static boolean isAlive() {
        return sBinderAlive;
    }

    /** 有没有任意一条可用执行通道（Shizuku / Root / 本进程即 shell）。 */
    public static boolean canRun() {
        return sMode != Mode.NONE;
    }

    /** 服务端 uid；未知返回 -1。ROOT 返回 0。 */
    public static int uid() {
        return sUid;
    }

    /** 是否已获得 Shizuku 授权（无授权 / API 不可用时 false）。 */
    public static boolean hasPermission() {
        if (!ensureApi()) {
            return false;
        }
        try {
            return rikka.shizuku.Shizuku.checkSelfPermission() == 0;
        } catch (Throwable t) {
            Log.e(TAG, "checkSelfPermission 失败", t);
            return false;
        }
    }

    /** 上次探测失败的原因（API 崩了才有内容）。 */
    public static String apiError() {
        return sApiError;
    }

    /** 给 UI 的一行中文状态。 */
    public static String statusText() {
        Mode m = sMode;
        switch (m) {
            case SHIZUKU:
                return "Shizuku 已连接 · uid " + sUid;
            case ROOT:
                return "Root 模式（exec su）";
            case ADB_LOCAL:
                return "本进程已是 shell · uid " + sUid;
            case NONE:
            default:
                if (sBinderAlive) {
                    return "Shizuku 已运行，未授权";
                }
                if (sApiState == -1) {
                    return "Shizuku 不可用（" + sApiError + "）";
                }
                if (sRootChecked && !sRootAvailable) {
                    return "Shizuku 未运行";
                }
                return "Shizuku 未运行";
        }
    }

    // ------------------------------------------------------------ 探测

    /** 重新探测全部通道，更新缓存并广播 STATUS。可在任意线程调用。 */
    public static void refresh() {
        boolean alive = false;
        boolean granted = false;
        int uid = -1;

        if (ensureApi()) {
            try {
                alive = rikka.shizuku.Shizuku.pingBinder();
            } catch (Throwable t) {
                alive = false;
                Log.e(TAG, "pingBinder 失败", t);
            }
            if (alive) {
                try {
                    granted = rikka.shizuku.Shizuku.checkSelfPermission() == 0;
                } catch (Throwable t) {
                    granted = false;
                    Log.e(TAG, "checkSelfPermission 失败", t);
                }
                if (granted) {
                    try {
                        uid = rikka.shizuku.Shizuku.getUid();
                        Log.d(TAG, "Shizuku 服务端版本 " + rikka.shizuku.Shizuku.getVersion()
                                + "，uid " + uid);
                    } catch (Throwable t) {
                        uid = -1;
                        Log.e(TAG, "getUid 失败", t);
                    }
                }
            }
        }

        sBinderAlive = alive;
        sPermissionGranted = granted;
        recomputeMode();

        if (sMode == Mode.NONE && !sRootChecked) {
            // Root 探测要起 subprocess，一律丢后台。
            probeRootAsync();
        } else if (sMode == Mode.NONE && sRootChecked
                && System.currentTimeMillis() - sRootCheckedAt > ROOT_CACHE_MS) {
            probeRootAsync();
        } else if (sMode == Mode.SHIZUKU && uid >= 0) {
            sUid = uid;
        }
        postStatus();
    }

    /** 依据 binder / 授权 / root 状态算出 Mode；不改其它字段。 */
    private static void recomputeMode() {
        if (sBinderAlive && sPermissionGranted) {
            sMode = Mode.SHIZUKU;
            return;
        }
        if (sBinderAlive) {
            // 服务在跑但没授权：还不算可用通道，交给 requestPermission 解决。
            sMode = Mode.NONE;
            sUid = -1;
            return;
        }
        if (Process.myUid() == 2000) {
            sMode = Mode.ADB_LOCAL;
            sUid = 2000;
            return;
        }
        if (sRootChecked && sRootAvailable) {
            sMode = Mode.ROOT;
            sUid = 0;
            return;
        }
        sMode = Mode.NONE;
        sUid = -1;
    }

    private static void probeRootAsync() {
        if (sRootProbing) {
            return;
        }
        sRootProbing = true;
        App.io().execute(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    ok = probeRootBlocking();
                } catch (Throwable t) {
                    ok = false;
                    Log.e(TAG, "root 探测异常", t);
                } finally {
                    sRootProbing = false;
                }
                sRootAvailable = ok;
                sRootChecked = true;
                sRootCheckedAt = System.currentTimeMillis();
                Log.d(TAG, ok ? "检测到 su 可用，进入 Root 回退" : "su 不可用");
                recomputeMode();
                postStatus();
            }
        });
    }

    /** 同步执行 `su -c id`，3 秒超时，失败静默返回 false。只应在后台线程调用。 */
    private static boolean probeRootBlocking() {
        java.lang.Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
            final java.lang.Process proc = p;
            final ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    InputStream in = null;
                    try {
                        in = proc.getInputStream();
                        byte[] b = new byte[256];
                        int n;
                        while ((n = in.read(b)) > 0) {
                            synchronized (buf) {
                                buf.write(b, 0, n);
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        closeQuietly(in);
                    }
                }
            });
            reader.setDaemon(true);
            reader.start();

            final Object done = new Object();
            final AtomicBoolean exited = new AtomicBoolean(false);
            Thread waiter = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        proc.waitFor();
                    } catch (Throwable ignored) {
                    } finally {
                        exited.set(true);
                        synchronized (done) {
                            done.notifyAll();
                        }
                    }
                }
            });
            waiter.setDaemon(true);
            waiter.start();

            synchronized (done) {
                if (!exited.get()) {
                    done.wait(ROOT_PROBE_TIMEOUT_MS);
                }
            }
            if (!exited.get()) {
                return false;
            }
            reader.join(500);

            String out;
            synchronized (buf) {
                out = buf.toString("UTF-8").trim();
            }
            return out.contains("uid=0");
        } catch (Throwable t) {
            // 没装 su / 被拒绝 / 超时：静默。
            return false;
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------ 授权

    /** 弹 Shizuku 授权框。只在 binder 存活且未授权时有效。 */
    public static void requestPermission() {
        if (!ensureApi()) {
            Log.d(TAG, "requestPermission 跳过：" + (sApiError.isEmpty() ? "Shizuku API 不可用" : sApiError));
            return;
        }
        try {
            if (!rikka.shizuku.Shizuku.pingBinder()) {
                Log.d(TAG, "requestPermission 跳过：Shizuku 未运行");
                return;
            }
            if (rikka.shizuku.Shizuku.checkSelfPermission() == 0) {
                refresh();
                return;
            }
        } catch (Throwable t) {
            Log.e(TAG, "requestPermission 前置检查失败", t);
            return;
        }
        if (sRequesting) {
            Log.d(TAG, "授权请求已在进行中，忽略重复调用");
            return;
        }
        sRequesting = true;
        try {
            Log.d(TAG, "请求 Shizuku 授权，code=" + REQUEST_CODE);
            rikka.shizuku.Shizuku.requestPermission(REQUEST_CODE);
        } catch (Throwable t) {
            sRequesting = false;
            Log.e(TAG, "requestPermission 失败", t);
            completePending(false, "请求授权失败：" + t.getMessage());
        }
    }

    private static void onPermissionResult(boolean granted) {
        sRequesting = false;
        Log.d(TAG, granted ? "Shizuku 授权已通过" : "Shizuku 授权被拒绝");
        refresh();
        if (granted) {
            completePending(true, statusText());
        } else {
            String msg = "用户拒绝了 Shizuku 授权";
            try {
                if (rikka.shizuku.Shizuku.shouldShowRequestPermissionRationale()) {
                    msg = "用户拒绝了 Shizuku 授权（可再次申请，或到 Shizuku 应用里手动允许）";
                }
            } catch (Throwable ignored) {
            }
            completePending(false, msg);
        }
    }

    // ------------------------------------------------------------ ensure

    /** 一步到位：探测 → 需要就弹授权 → 等结果（超时 90s）→ 回调。 */
    public static void ensure(final Cb cb) {
        if (cb == null) return;
        App.io().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    refresh();
                    if (sMode == Mode.SHIZUKU) {
                        cb.onResult(true, statusText());
                        return;
                    }
                    if (sBinderAlive) {
                        // 服务在、没权限：挂起回调再弹授权，结果由 listener 送回调。
                        synchronized (LOCK) {
                            sPendingCb = cb;
                            sPendingSince = System.currentTimeMillis();
                        }
                        startPermissionWatchdog(cb);
                        requestPermission();
                        if (!sRequesting) {
                            completePending(false, "无法发起授权请求（Shizuku 可能在另一进程或已停用）");
                        }
                        return;
                    }
                    // 没有 binder：Root / 本机 shell 也算可用通道。
                    boolean ok = sMode == Mode.ROOT || sMode == Mode.ADB_LOCAL;
                    cb.onResult(ok, statusText());
                } catch (Throwable t) {
                    Log.e(TAG, "ensure 失败", t);
                    cb.onResult(false, "Shizuku 初始化异常：" + t.getMessage());
                }
            }
        });
    }

    private static void startPermissionWatchdog(final Cb cb) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long deadline = System.currentTimeMillis() + PERMISSION_TIMEOUT_MS;
                try {
                    while (System.currentTimeMillis() < deadline) {
                        synchronized (LOCK) {
                            if (sPendingCb != cb) {
                                return; // 已经回调过或被新的 ensure 顶掉
                            }
                        }
                        Thread.sleep(500L);
                    }
                    completePending(false, "等待 Shizuku 授权超时，请到 Shizuku 应用里手动允许");
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        t.setDaemon(true);
        t.setName("shizuku-permission-watchdog");
        t.start();
    }

    private static void completePending(boolean ok, String msg) {
        Cb cb;
        synchronized (LOCK) {
            cb = sPendingCb;
            sPendingCb = null;
        }
        if (cb != null) {
            cb.onResult(ok, msg);
        }
    }

    // ------------------------------------------------------------ 进程

    /**
     * 用 Shizuku 起进程。失败抛 {@link ShizukuException}（带中文说明）。
     * 调用方负责读流 / waitFor / destroy，用 {@link ShizukuProcess}。
     */
    public static ShizukuProcess newProcess(String[] cmd, String[] env, String dir) {
        if (cmd == null || cmd.length == 0) {
            throw new ShizukuException("命令不能为空");
        }
        if (!ensureApi()) {
            throw new ShizukuException(sApiError.isEmpty() ? "Shizuku API 不可用" : sApiError);
        }
        if (!sBinderAlive) {
            refresh();
        }
        if (!sBinderAlive) {
            throw new ShizukuException("Shizuku 未运行");
        }
        if (!hasPermission()) {
            throw new ShizukuException("尚未获得 Shizuku 授权");
        }

        // 1) 官方 API：13.1.5 里 newProcess 是 private static，必须反射。
        try {
            Method m = rikka.shizuku.Shizuku.class.getDeclaredMethod(
                    "newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            Object obj = m.invoke(null, cmd, env, dir);
            if (obj instanceof java.lang.Process) {
                return new ShizukuProcess((java.lang.Process) obj);
            }
            if (obj == null) {
                throw new ShizukuException("Shizuku.newProcess 返回 null");
            }
            throw new ShizukuException("Shizuku.newProcess 返回了未知类型：" + obj.getClass().getName());
        } catch (NoSuchMethodException e) {
            Log.d(TAG, "当前 Shizuku API 没有 newProcess，改用 binder 事务");
        } catch (SecurityException e) {
            Log.d(TAG, "newProcess 无法反射访问，改用 binder 事务");
        } catch (ReflectiveOperationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new ShizukuException("Shizuku.newProcess 调用失败：" + cause, cause);
        } catch (Throwable t) {
            Log.d(TAG, "newProcess 反射异常：" + t + "，改用 binder 事务");
        }

        // 2) 兜底：直接对 IShizukuService 发事务，绕开编译期类型。
        return newProcessViaBinder(cmd, env, dir);
    }

    private static ShizukuProcess newProcessViaBinder(String[] cmd, String[] env, String dir) {
        IBinder service;
        try {
            service = rikka.shizuku.Shizuku.getBinder();
        } catch (Throwable t) {
            throw new ShizukuException("拿不到 Shizuku 服务 binder：" + t, t);
        }
        if (service == null) {
            throw new ShizukuException("Shizuku 服务 binder 为空");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR);
            data.writeStringArray(cmd);
            data.writeStringArray(env);
            data.writeString(dir);
            if (!service.transact(TX_NEW_PROCESS, data, reply, 0)) {
                throw new ShizukuException("Shizuku 服务拒绝创建进程（事务 " + TX_NEW_PROCESS + "）");
            }
            reply.readException();
            IBinder remote = reply.readStrongBinder();
            if (remote == null) {
                throw new ShizukuException("Shizuku 返回空的进程 binder");
            }
            return new ShizukuProcess(remote);
        } catch (RemoteException e) {
            throw new ShizukuException("创建远程进程失败：" + e.getMessage(), e);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    // ------------------------------------------------------------ 释放

    /**
     * 注销监听、清空挂起回调、状态归零。不会调用 {@code Shizuku.exit()}
     * （那会真的断掉与 Shizuku 的连接，需要时显式调 {@link #exitService()}）。
     */
    public static void release() {
        completePending(false, "Shizuku 网关已释放");
        sRequesting = false;
        try {
            synchronized (LOCK) {
                sPendingCb = null;
            }
        } catch (Throwable ignored) {
        }
        sBinderAlive = false;
        sPermissionGranted = false;
        sUid = -1;
        sMode = Mode.NONE;
        Log.d(TAG, "ShizukuGateway 已释放");
        postStatus();
    }

    /** 真正断开与 Shizuku 服务的连接（下次冷启动才会重连）。 */
    public static void exitService() {
        if (!ensureApi()) return;
        try {
            rikka.shizuku.Shizuku.exit();
            Log.d(TAG, "已断开 Shizuku 服务连接");
        } catch (Throwable t) {
            Log.e(TAG, "Shizuku.exit 失败", t);
        }
        refresh();
    }

    // ------------------------------------------------------------ 工具

    private static void postStatus() {
        try {
            EventBus.post(EventBus.STATUS, statusText());
        } catch (Throwable t) {
            Log.e(TAG, "STATUS 广播失败", t);
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) return;
        try {
            in.close();
        } catch (Throwable ignored) {
        }
    }

    /** 网关异常：消息一律是中文短句，方便 UI 直接展示。 */
    public static class ShizukuException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public ShizukuException(String msg) {
            super(msg);
        }

        public ShizukuException(String msg, Throwable cause) {
            super(msg, cause);
        }
    }
}
