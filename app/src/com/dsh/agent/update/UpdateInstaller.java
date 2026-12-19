package com.dsh.agent.update;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;

import java.io.File;

/**
 * 把下载好的 APK 交给系统安装器。
 * Android 8+ 需要「安装未知应用」权限；没有时引导用户去设置页开启。
 */
public final class UpdateInstaller {

    private static final String TAG = "UpdateInstaller";

    private UpdateInstaller() {}

    /** 是否已有「安装未知应用」权限。 */
    public static boolean canInstall(Context ctx) {
        if (ctx == null) return false;
        if (Build.VERSION.SDK_INT < 26) return true;
        try {
            return ctx.getPackageManager().canRequestPackageInstalls();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 打开本应用的「安装未知应用」设置页。 */
    public static void openInstallPermissionSettings(Context ctx) {
        if (ctx == null) return;
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + ctx.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            Log.e(TAG, "打开安装权限设置失败", t);
            Util.toast("无法打开设置页，请手动到系统设置里允许本应用安装应用");
        }
    }

    /**
     * 启动系统安装器。
     *
     * @return null 表示成功启动，否则是给用户看的错误说明
     */
    public static String install(Context ctx, File apk) {
        if (ctx == null || apk == null || !apk.exists()) return "安装包不存在";
        if (!canInstall(ctx)) {
            openInstallPermissionSettings(ctx);
            return "需要先允许本应用安装应用";
        }
        try {
            Uri uri = ApkProvider.uriFor(ctx, apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ctx.startActivity(i);
            return null;
        } catch (Throwable t) {
            Log.e(TAG, "启动安装器失败", t);
            return "无法启动安装器：" + t.getMessage();
        }
    }
}
