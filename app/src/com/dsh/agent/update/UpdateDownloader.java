package com.dsh.agent.update;

import android.content.Context;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 下载更新 APK 到应用私有目录（{@code getExternalFilesDir("updates")}），
 * 优先走镜像站，失败时回退 GitHub 直连。
 */
public final class UpdateDownloader {

    private static final String TAG = "UpdateDownloader";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;

    public interface Cb {
        /** 进度：已下载字节 / 总字节（总字节未知时为 -1），百分比。 */
        void onProgress(long downloaded, long total, int percent);

        /** 完成：返回本地 APK 文件；失败时 error 非空。 */
        void onDone(File apk, String error);
    }

    private static volatile boolean sCancelled = false;
    private static volatile HttpURLConnection sConn;

    private UpdateDownloader() {}

    public static void cancel() {
        sCancelled = true;
        HttpURLConnection c = sConn;
        if (c != null) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    public static boolean isCancelled() { return sCancelled; }

    /** 下载指定 release 的 APK。回调都在主线程。 */
    public static void download(final UpdateChecker.ReleaseInfo info, final Cb cb) {
        sCancelled = false;
        App.io().execute(new Runnable() {
            public void run() {
                File out = null;
                String err = null;
                try {
                    out = downloadBlocking(info, new Progress() {
                        public void onProgress(final long d, final long total, final int pct) {
                            if (cb != null) {
                                Util.ui(new Runnable() {
                                    public void run() { cb.onProgress(d, total, pct); }
                                });
                            }
                        }
                    });
                } catch (Throwable t) {
                    err = t.getMessage() == null ? t.toString() : t.getMessage();
                    Log.e(TAG, "下载更新失败", t);
                }
                final File f = out;
                final String e = err;
                if (cb != null) {
                    Util.ui(new Runnable() {
                        public void run() { cb.onDone(f, e); }
                    });
                }
            }
        });
    }

    private interface Progress {
        void onProgress(long downloaded, long total, int percent);
    }

    private static File downloadBlocking(UpdateChecker.ReleaseInfo info, Progress p) throws Exception {
        if (info == null || info.apkUrl == null || info.apkUrl.isEmpty()) {
            throw new IOException("没有可下载的 APK 地址");
        }
        Context c = App.ctx();
        if (c == null) throw new IOException("App 上下文不可用");
        File dir = c.getExternalFilesDir("updates");
        if (dir == null) dir = new File(c.getFilesDir(), "updates");
        if (!dir.exists()) dir.mkdirs();
        String name = (info.apkName == null || info.apkName.isEmpty())
                ? ("HkioAgent-" + info.tag + ".apk") : info.apkName;
        File target = new File(dir, name);
        File tmp = new File(dir, name + ".part");

        Exception last = null;
        String[] urls = new String[] {
                UpdateChecker.mirrorUrl(info.apkUrl), info.apkUrl
        };
        for (int attempt = 0; attempt < urls.length; attempt++) {
            String url = urls[attempt];
            if (url == null || url.isEmpty()) continue;
            if (attempt > 0 && UpdateChecker.mirrorUrl(info.apkUrl).equals(info.apkUrl)) continue;
            try {
                downloadTo(url, tmp, p);
                if (tmp.length() <= 0) throw new IOException("下载内容为空");
                if (target.exists()) target.delete();
                if (!tmp.renameTo(target)) {
                    // 某些文件系统 rename 失败，退回复制
                    copy(tmp, target);
                    tmp.delete();
                }
                return target;
            } catch (Throwable t) {
                last = t instanceof Exception ? (Exception) t : new Exception(t);
                Log.d(TAG, "下载尝试失败(" + attempt + "): " + t.getMessage());
            }
        }
        if (last == null) last = new IOException("下载失败");
        throw last;
    }

    private static void downloadTo(String url, File tmp, Progress p) throws Exception {
        if (tmp.exists()) tmp.delete();
        HttpURLConnection c = null;
        FileOutputStream fos = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            sConn = c;
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "HkioAgent/" + UpdateChecker.currentVersionName());
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            long total = c.getContentLengthLong();
            if (total <= 0) total = -1;

            InputStream in = c.getInputStream();
            fos = new FileOutputStream(tmp);
            byte[] buf = new byte[16 * 1024];
            long done = 0;
            int lastPercent = -1;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (sCancelled) throw new IOException("已取消");
                fos.write(buf, 0, n);
                done += n;
                int pct = total > 0 ? (int) (done * 100 / total) : -1;
                if (pct != lastPercent) {
                    lastPercent = pct;
                    if (p != null) p.onProgress(done, total, pct);
                }
            }
            fos.flush();
            in.close();
            if (total > 0 && done < total) throw new IOException("下载不完整：" + done + "/" + total);
        } finally {
            sConn = null;
            if (fos != null) {
                try { fos.close(); } catch (Throwable ignored) {}
            }
            if (c != null) c.disconnect();
        }
    }

    private static void copy(File from, File to) throws IOException {
        InputStream in = new java.io.FileInputStream(from);
        FileOutputStream out = new FileOutputStream(to);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
            try { out.close(); } catch (Throwable ignored) {}
        }
    }
}
