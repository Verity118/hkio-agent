package com.dsh.agent.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.update.UpdateChecker;
import com.dsh.agent.update.UpdateDownloader;
import com.dsh.agent.update.UpdateInstaller;

import java.io.File;

/**
 * 更新弹窗与下载进度。负责：
 * <ul>
 *   <li>有新版本时弹窗询问（显示版本号、更新说明）；</li>
 *   <li>点「更新」后后台下载，弹窗内显示进度条；</li>
 *   <li>下载完成后启动系统安装器（若缺安装权限则先去设置页开启）。</li>
 * </ul>
 */
public final class UpdateDialogs {

    private static final String TAG = "UpdateDialogs";

    private static volatile boolean sShowing = false;
    private static volatile AlertDialog sDialog;

    private UpdateDialogs() {}

    /** 是否有更新弹窗正在显示（避免重复弹出）。 */
    public static boolean isShowing() { return sShowing; }

    /**
     * 检查结果：有更新就弹窗；没有更新或出错静默（由调用方决定是否要提示错误）。
     */
    public static void showIfUpdate(final Context ctx, final UpdateChecker.Result result,
                                   final boolean notifyNoUpdate) {
        if (ctx == null || result == null) return;
        if (result.error != null) {
            if (notifyNoUpdate) Util.toast("检查更新失败：" + result.error);
            return;
        }
        if (!result.updateAvailable || result.release == null) {
            if (notifyNoUpdate) Util.toast("当前已是最新版本（v" + result.currentVersion + "）");
            return;
        }
        showUpdateDialog(ctx, result);
    }

    /** 手动检查更新（通过设置页入口调用），会提示「已是最新」或错误。 */
    public static void manualCheck(final Context ctx) {
        if (ctx == null) return;
        Util.ui(new Runnable() {
            public void run() {
                Util.toast("正在检查更新…");
            }
        });
        UpdateChecker.check(new UpdateChecker.Cb() {
            public void onResult(UpdateChecker.Result r) {
                showIfUpdate(ctx, r, true);
            }
        });
    }

    private static void showUpdateDialog(final Context ctx, final UpdateChecker.Result result) {
        if (sShowing) return;
        sShowing = true;
        try {
            final UpdateChecker.ReleaseInfo rel = result.release;
            StringBuilder msg = new StringBuilder();
            msg.append("发现新版本 ").append(rel.tag);
            if (rel.prerelease) msg.append("（预发布）");
            msg.append("\n当前版本：v").append(result.currentVersion);
            if (rel.apkSize > 0) msg.append("    大小：").append(Util.bytes(rel.apkSize));
            if (rel.notes != null && rel.notes.trim().length() > 0) {
                msg.append("\n\n").append(Util.ellipsize(rel.notes, 1200));
            }

            AlertDialog.Builder b = new AlertDialog.Builder(ctx);
            b.setTitle("发现新版本");
            b.setMessage(msg.toString());
            b.setNegativeButton("以后再说", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int w) { finish(); }
            });
            b.setPositiveButton("更新", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int w) {
                    finish();
                    startDownload(ctx, rel);
                }
            });
            b.setOnCancelListener(new DialogInterface.OnCancelListener() {
                public void onCancel(DialogInterface d) { finish(); }
            });
            sDialog = b.show();
        } catch (Throwable t) {
            sShowing = false;
            Log.e(TAG, "显示更新弹窗失败", t);
        }
    }

    private static void finish() {
        sShowing = false;
        try {
            if (sDialog != null) sDialog.dismiss();
        } catch (Throwable ignored) {}
        sDialog = null;
    }

    private static void startDownload(final Context ctx, final UpdateChecker.ReleaseInfo rel) {
        final Handler main = new Handler(Looper.getMainLooper());
        final ProgressBar bar = new ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        final TextView tv = new TextView(ctx);
        tv.setText("准备下载…");
        tv.setTextSize(13);
        tv.setTextColor(0xFFE7E9F0);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Util.dp(20);
        box.setPadding(pad, Util.dp(12), pad, Util.dp(8));
        box.addView(tv);
        box.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Util.dp(8)));

        final AlertDialog dialog = new AlertDialog.Builder(ctx)
                .setTitle("正在下载更新")
                .setView(box)
                .setNegativeButton("取消下载", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        UpdateDownloader.cancel();
                    }
                })
                .setCancelable(false)
                .show();
        sDialog = dialog;
        sShowing = true;

        UpdateDownloader.download(rel, new UpdateDownloader.Cb() {
            public void onProgress(long downloaded, long total, final int percent) {
                main.post(new Runnable() {
                    public void run() {
                        if (!dialog.isShowing()) return;
                        if (percent >= 0) {
                            bar.setIndeterminate(false);
                            bar.setProgress(percent);
                            tv.setText("已下载 " + percent + "%");
                        } else {
                            bar.setIndeterminate(true);
                            tv.setText("已下载 " + Util.bytes(rel.apkSize <= 0 ? 0 : rel.apkSize));
                        }
                    }
                });
            }

            public void onDone(final File apk, final String error) {
                main.post(new Runnable() {
                    public void run() {
                        try { dialog.dismiss(); } catch (Throwable ignored) {}
                        sShowing = false;
                        sDialog = null;
                        if (error != null || apk == null) {
                            if (error != null && error.contains("取消")) {
                                Util.toast("已取消下载");
                            } else {
                                new AlertDialog.Builder(ctx)
                                        .setTitle("下载失败")
                                        .setMessage(error == null ? "下载失败" : error)
                                        .setPositiveButton("知道了", null)
                                        .show();
                            }
                            return;
                        }
                        String err = UpdateInstaller.install(ctx, apk);
                        if (err != null) {
                            new AlertDialog.Builder(ctx)
                                    .setTitle("无法安装")
                                    .setMessage(err + "\n\n安装包已下载到：\n" + apk.getAbsolutePath())
                                    .setPositiveButton("知道了", null)
                                    .show();
                        }
                    }
                });
            }
        });
    }
}
