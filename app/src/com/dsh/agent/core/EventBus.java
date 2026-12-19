package com.dsh.agent.core;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 极简事件总线：进程内、按 type 广播，回调统一切到主线程。
 *
 * <p>线程模型：{@link #post(String, Object)} 可以从任意线程调用，内部用主线程 Handler
 * 投递；如果本来就在主线程，直接同步回调（保证 UI 代码里 post 后立刻生效）。
 * 监听者列表是 CopyOnWriteArrayList，注册/注销与投递可以并发。</p>
 *
 * <p>约定：payload 是 Object，具体类型由 type 决定（一般是 String、JSON Map 或模型对象）。
 * 监听者里抛的异常会被吞掉并写日志，不影响其他监听者。</p>
 */
public final class EventBus {

    /** 事件监听器。 */
    public interface Listener {
        void onEvent(String type, Object payload);
    }

    // ---------------------------------------------------------------- 事件类型

    /** Agent 运行状态变化：运行 / 停止 / 当前步数。 */
    public static final String RUN_UPDATE = "run.update";
    /** Agent 对话流增量（模型输出、工具结果）。 */
    public static final String RUN_CHAT = "run.chat";
    /** 命令助手 / shell 输出增量。 */
    public static final String CMD_OUTPUT = "cmd.output";
    /** 全局状态提示（Shizuku 状态、权限、忙碌标志）。 */
    public static final String STATUS = "status";
    /** 配置变更（模型列表、激活模型、设置项）。 */
    public static final String CONFIG_CHANGED = "config.changed";
    /** 弹一条 Toast。 */
    public static final String TOAST = "toast";

    private static final String TAG = "EventBus";

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<Listener>();

    /** 惰性创建的主线程 Handler（不在类初始化期碰 Looper）。 */
    private static volatile Handler sMain;

    private EventBus() {}

    // ---------------------------------------------------------------- 注册

    /** 注册监听器；重复注册同一实例会被忽略。 */
    public static void register(Listener l) {
        if (l == null) return;
        LISTENERS.addIfAbsent(l);
    }

    /** 注销监听器；没注册过也不报错。 */
    public static void unregister(Listener l) {
        if (l == null) return;
        LISTENERS.remove(l);
    }

    /** 当前监听器数量（调试用）。 */
    public static int listenerCount() {
        return LISTENERS.size();
    }

    // ---------------------------------------------------------------- 投递

    /**
     * 投递事件，监听者一定在主线程被回调。
     * 事件按登记顺序回调；监听者抛异常只写日志，不影响后续监听者。
     */
    public static void post(final String type, final Object payload) {
        if (type == null) return;
        Looper main = Looper.getMainLooper();
        if (main == null || Looper.myLooper() == main) {
            // 已在主线程（或没有主线程可投递）→ 直接同步回调
            deliver(type, payload);
            return;
        }
        try {
            mainHandler().post(new Runnable() {
                @Override
                public void run() {
                    deliver(type, payload);
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "post failed for " + type, t);
        }
    }

    private static Handler mainHandler() {
        Handler h = sMain;
        if (h == null) {
            synchronized (EventBus.class) {
                h = sMain;
                if (h == null) {
                    h = new Handler(Looper.getMainLooper());
                    sMain = h;
                }
            }
        }
        return h;
    }

    private static void deliver(String type, Object payload) {
        // CopyOnWriteArrayList 的迭代器是快照，回调里注销自己也是安全的
        for (Listener l : LISTENERS) {
            try {
                l.onEvent(type, payload);
            } catch (Throwable t) {
                Log.e(TAG, "listener failed on " + type, t);
            }
        }
    }

    /** 便捷方法：发一条 TOAST 事件（payload 为 String）。 */
    public static void toast(String msg) {
        post(TOAST, msg);
    }
}
