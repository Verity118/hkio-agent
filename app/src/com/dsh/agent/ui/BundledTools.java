package com.dsh.agent.ui;

import android.content.Context;
import android.system.Os;

import com.dsh.agent.core.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * App 内置的 gh / ssh 运行时（Termux 的 Android aarch64 二进制，已用 patchelf 改成
 * {@code $ORIGIN} 依赖，放在 APK 的 {@code lib/arm64-v8a/} 里，安装时由系统解压到
 * nativeLibraryDir）。
 *
 * <p>这些 {@code lib*.so} 位于 {@code /data/app/.../lib/arm64}（SELinux: apk_data_file），
 * 应用进程有执行权限；系统解压后权限为 755。首次使用时在应用私有目录建
 * {@code gh / ssh / ssh-keygen} 三个符号链接，并把该 bin 目录放进 PATH，这样 gh 内部调用
 * ssh / ssh-keygen 时也能通过 PATH 找到内置版本。</p>
 *
 * <p>运行数据（$HOME、TMPDIR）放在应用私有目录，不依赖 Termux、Shizuku、Root 或 /data/local。</p>
 */
public final class BundledTools {

    private static final String TAG = "BundledTools";

    /** nativeLibraryDir 里的库名 → 应用内要用的命令名。 */
    private static final String[][] BINARIES = {
            { "libgh.so", "gh" },
            { "libssh.so", "ssh" },
            { "libsshkeygen.so", "ssh-keygen" },
    };

    /** 必需的运行时库（缺一个就明确报错，不做降级）。 */
    private static final String[] REQUIRED_LIBS = {
            "libgh.so", "libssh.so", "libsshkeygen.so",
            "libghio_crypto.so", "libghio_ssl.so", "libldns.so",
            "libghio_gssapi_krb5.so", "libghio_krb5.so", "libghio_k5crypto.so",
            "libghio_krb5support.so", "libghio_com_err.so", "libghio_z.so",
            "libandroid-support.so", "libandroid-glob.so", "libghio_resolv_wrapper.so",
    };

    /** 准备好后的路径。 */
    public static final class Runtime {
        /** 里面有 gh / ssh / ssh-keygen 符号链接的目录，放在 PATH 最前面。 */
        public final String binDir;
        /** gh 的 $HOME（.ssh 在这里）。 */
        public final String homeDir;
        /** 可写的临时目录（TMPDIR）。 */
        public final String tmpDir;

        Runtime(String binDir, String homeDir, String tmpDir) {
            this.binDir = binDir;
            this.homeDir = homeDir;
            this.tmpDir = tmpDir;
        }
    }

    private static final Object LOCK = new Object();
    private static Runtime cached;

    private BundledTools() {}

    /**
     * 准备运行环境（同步，必须在后台线程调用）。首次会建目录与符号链接，之后返回缓存。
     *
     * @throws Exception 内置运行时缺失/无法链接时抛出，信息可直接展示给用户
     */
    public static Runtime prepare(Context ctx) throws Exception {
        if (ctx == null) throw new Exception("上下文为空");
        synchronized (LOCK) {
            if (cached != null && isUsable(cached)) return cached;
            cached = null;

            String nativeDir = null;
            try {
                nativeDir = ctx.getApplicationInfo().nativeLibraryDir;
            } catch (Throwable t) {
                Log.e(TAG, "读取 nativeLibraryDir 失败", t);
            }
            if (nativeDir == null || nativeDir.length() == 0) {
                throw new Exception("拿不到 nativeLibraryDir（APK 里没有内置 arm64 运行时？）");
            }
            File nd = new File(nativeDir);
            List<String> missing = new ArrayList<String>();
            for (int i = 0; i < REQUIRED_LIBS.length; i++) {
                if (!new File(nd, REQUIRED_LIBS[i]).exists()) missing.add(REQUIRED_LIBS[i]);
            }
            if (!missing.isEmpty()) {
                throw new Exception("内置运行时缺少文件（此 APK 只带 arm64-v8a，或安装时被剥离）: "
                        + missing);
            }

            File runtimeDir = new File(ctx.getFilesDir(), "runtime");
            File binDir = new File(runtimeDir, "bin");
            File homeDir = new File(ctx.getFilesDir(), "gh-home");
            File tmpDir = new File(runtimeDir, "tmp");
            File sshDir = new File(homeDir, ".ssh");
            mkdirs(binDir);
            mkdirs(homeDir);
            mkdirs(tmpDir);
            mkdirs(sshDir);
            try { Os.chmod(sshDir.getAbsolutePath(), 0700); } catch (Throwable ignored) {}

            // 每次进程内首次准备都重建链接：应用升级后 nativeLibraryDir 路径会变。
            for (int i = 0; i < BINARIES.length; i++) {
                File link = new File(binDir, BINARIES[i][1]);
                File target = new File(nd, BINARIES[i][0]);
                // 无条件删除旧链接（dangling symlink 的 exists() 是 false，必须直接删）。
                try { link.delete(); } catch (Throwable ignored) {}
                try {
                    Os.symlink(target.getAbsolutePath(), link.getAbsolutePath());
                } catch (Throwable t) {
                    throw new Exception("无法创建内置命令链接 " + link.getName() + " → "
                            + target.getAbsolutePath() + "：" + t.getMessage());
                }
            }

            cached = new Runtime(binDir.getAbsolutePath(), homeDir.getAbsolutePath(),
                    tmpDir.getAbsolutePath());
            return cached;
        }
    }

    private static boolean isUsable(Runtime r) {
        return new File(r.binDir, "gh").exists()
                && new File(r.binDir, "ssh").exists()
                && new File(r.binDir, "ssh-keygen").exists()
                && new File(r.homeDir).isDirectory()
                && new File(r.tmpDir).isDirectory();
    }

    private static void mkdirs(File d) throws Exception {
        if (d.isDirectory()) return;
        if (!d.mkdirs() && !d.isDirectory()) throw new Exception("无法创建目录 " + d.getAbsolutePath());
    }
}
