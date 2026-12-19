package com.dsh.agent.shizuku;

import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * Shizuku 远程进程的轻量包装，接口对齐 android.os.Process：
 * getInputStream / getErrorStream / getOutputStream / waitFor / destroy，
 * 另外补 alive / exitValue / waitForTimeout 给 Shell 用。
 *
 * <p>两种后端：
 * <ol>
 *   <li>official —— 反射 {@code rikka.shizuku.Shizuku.newProcess(...)} 得到的
 *       {@code rikka.shizuku.ShizukuRemoteProcess}（它本身是 java.lang.Process）。</li>
 *   <li>remote —— 直接对 IRemoteProcess binder 发事务。走这条路时完全不依赖
 *       {@code moe.shizuku.server.*} 这些 AIDL 类（它们在分发的 jar 里可能缺失）。</li>
 * </ol>
 *
 * <p>事务号取自 Shizuku API 13.1.5 的 IRemoteProcess.aidl：
 * getOutputStream=1 / getInputStream=2 / getErrorStream=3 / waitFor=4 /
 * exitValue=5 / destroy=6 / alive=7 / waitForTimeout=8。
 */
public final class ShizukuProcess {

    static final String DESCRIPTOR = "moe.shizuku.server.IRemoteProcess";

    static final int TX_GET_OUTPUT_STREAM = 1;
    static final int TX_GET_INPUT_STREAM = 2;
    static final int TX_GET_ERROR_STREAM = 3;
    static final int TX_WAIT_FOR = 4;
    static final int TX_EXIT_VALUE = 5;
    static final int TX_DESTROY = 6;
    static final int TX_ALIVE = 7;
    static final int TX_WAIT_FOR_TIMEOUT = 8;

    /** 官方 newProcess 返回的对象；用官方路径时非 null。 */
    private final Process official;
    /** IRemoteProcess binder；用兜底路径时非 null。 */
    private final IBinder remote;

    private volatile boolean destroyed;

    ShizukuProcess(Process official) {
        if (official == null) {
            throw new ShizukuGateway.ShizukuException("Shizuku 返回了空进程对象");
        }
        this.official = official;
        this.remote = null;
    }

    ShizukuProcess(IBinder remote) {
        if (remote == null) {
            throw new ShizukuGateway.ShizukuException("Shizuku 返回了空进程 binder");
        }
        this.official = null;
        this.remote = remote;
    }

    /** 走的是官方 newProcess。 */
    public boolean isOfficial() {
        return official != null;
    }

    // ---------------------------------------------------------------- 流

    public InputStream getInputStream() {
        if (official != null) {
            return official.getInputStream();
        }
        return new ParcelFileDescriptor.AutoCloseInputStream(requireFd(TX_GET_INPUT_STREAM, "标准输入流"));
    }

    public InputStream getErrorStream() {
        if (official != null) {
            return official.getErrorStream();
        }
        return new ParcelFileDescriptor.AutoCloseInputStream(requireFd(TX_GET_ERROR_STREAM, "错误流"));
    }

    public OutputStream getOutputStream() {
        if (official != null) {
            return official.getOutputStream();
        }
        return new ParcelFileDescriptor.AutoCloseOutputStream(requireFd(TX_GET_OUTPUT_STREAM, "标准输出流"));
    }

    // ---------------------------------------------------------------- 生命周期

    /** 阻塞直到进程退出，返回退出码。 */
    public int waitFor() {
        if (official != null) {
            for (;;) {
                try {
                    return official.waitFor();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
            }
        }
        return transactInt(TX_WAIT_FOR);
    }

    /** 带超时的 waitFor，返回 true 表示在超时内退出。 */
    public boolean waitForTimeout(long ms) {
        if (official != null) {
            try {
                return official.waitFor(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return transactIntBool(TX_WAIT_FOR_TIMEOUT, ms, "MILLISECONDS");
    }

    public int exitValue() {
        if (official != null) {
            try {
                return official.exitValue();
            } catch (IllegalThreadStateException e) {
                return -1;
            }
        }
        return transactInt(TX_EXIT_VALUE);
    }

    public boolean alive() {
        if (destroyed) {
            return false;
        }
        if (official != null) {
            try {
                // Process.isAlive() 只有 API 26+；用 exitValue 探测。
                official.exitValue();
                return false;
            } catch (IllegalThreadStateException e) {
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
        try {
            return transactInt(TX_ALIVE) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    public void destroy() {
        destroyed = true;
        if (official != null) {
            try {
                official.destroy();
            } catch (Throwable ignored) {
            }
            return;
        }
        transactVoid(TX_DESTROY);
    }

    /** 关流 + destroy，给 Shell 收尾用。 */
    public void closeQuietly() {
        try {
            InputStream in = getInputStream();
            if (in != null) in.close();
        } catch (Throwable ignored) {
        }
        try {
            InputStream err = getErrorStream();
            if (err != null) err.close();
        } catch (Throwable ignored) {
        }
        try {
            OutputStream out = getOutputStream();
            if (out != null) out.close();
        } catch (Throwable ignored) {
        }
        destroy();
    }

    // ---------------------------------------------------------------- 裸事务

    private ParcelFileDescriptor requireFd(int code, String what) {
        ParcelFileDescriptor fd = transactFd(code);
        if (fd == null) {
            throw new ShizukuGateway.ShizukuException("服务端没有返回" + what);
        }
        return fd;
    }

    private ParcelFileDescriptor transactFd(int code) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (!remote.transact(code, data, reply, 0)) {
                throw new ShizukuGateway.ShizukuException("IRemoteProcess 事务 " + code + " 被拒绝");
            }
            reply.readException();
            return reply.readFileDescriptor();
        } catch (RemoteException e) {
            throw new ShizukuGateway.ShizukuException("IRemoteProcess 事务 " + code + " 失败：" + e.getMessage(), e);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private int transactInt(int code) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (!remote.transact(code, data, reply, 0)) {
                throw new ShizukuGateway.ShizukuException("IRemoteProcess 事务 " + code + " 被拒绝");
            }
            reply.readException();
            return reply.readInt();
        } catch (RemoteException e) {
            throw new ShizukuGateway.ShizukuException("IRemoteProcess 事务 " + code + " 失败：" + e.getMessage(), e);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean transactIntBool(int code, long value, String unit) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeLong(value);
            data.writeString(unit);
            if (!remote.transact(code, data, reply, 0)) {
                throw new ShizukuGateway.ShizukuException("IRemoteProcess 事务 " + code + " 被拒绝");
            }
            reply.readException();
            return reply.readInt() != 0;
        } catch (RemoteException e) {
            throw new ShizukuGateway.ShizukuException("IRemoteProcess 事务 " + code + " 失败：" + e.getMessage(), e);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void transactVoid(int code) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (!remote.transact(code, data, reply, 0)) {
                throw new ShizukuGateway.ShizukuException("IRemoteProcess 事务 " + code + " 被拒绝");
            }
            reply.readException();
        } catch (RemoteException e) {
            throw new ShizukuGateway.ShizukuException("IRemoteProcess 事务 " + code + " 失败：" + e.getMessage(), e);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
