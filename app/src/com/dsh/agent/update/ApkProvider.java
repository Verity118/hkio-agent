package com.dsh.agent.update;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import android.content.Context;
import com.dsh.agent.core.Log;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 极简 APK 文件 ContentProvider（替代 AndroidX FileProvider）。
 *
 * <p>URI 形如 {@code content://com.dsh.agent.apk/updates/<文件名>}，只允许访问
 * {@code getExternalFilesDir("updates")}（或 {@code files/updates}）里的 .apk 文件，
 * 且必须由本应用通过 {@code FLAG_GRANT_READ_URI_PERMISSION} 授权给系统安装器。</p>
 */
public class ApkProvider extends ContentProvider {

    private static final String TAG = "ApkProvider";
    public static final String AUTHORITY = "com.dsh.agent.apk";
    public static final String PATH = "updates";

    @Override
    public boolean onCreate() {
        return true;
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        if (uri == null) throw new FileNotFoundException("uri 为空");
        String path = uri.getPath();
        if (path == null) throw new FileNotFoundException("path 为空");
        // 去掉前导 /，要求形如 updates/<name>.apk
        while (path.startsWith("/")) path = path.substring(1);
        if (!path.startsWith(PATH + "/")) throw new FileNotFoundException("不允许的路径: " + path);
        String name = path.substring(PATH.length() + 1);
        if (name.contains("/") || name.contains("..") || !name.toLowerCase().endsWith(".apk")) {
            throw new FileNotFoundException("非法文件名: " + name);
        }
        File dir = null;
        try {
            android.content.Context c = getContext();
            if (c != null) dir = c.getExternalFilesDir("updates");
            if (dir == null && c != null) dir = new File(c.getFilesDir(), "updates");
        } catch (Throwable t) {
            Log.e(TAG, "获取更新目录失败", t);
        }
        if (dir == null) throw new FileNotFoundException("更新目录不可用");
        File f = new File(dir, name);
        if (!f.exists() || !f.isFile()) throw new FileNotFoundException("找不到文件: " + name);
        return f;
    }

    /** 生成给系统安装器用的 content:// URI。 */
    public static Uri uriFor(android.content.Context ctx, File apk) {
        String name = apk == null ? "" : apk.getName();
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(PATH)
                .appendPath(name)
                .build();
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolve(uri);
        int flags = mode != null && mode.contains("w")
                ? ParcelFileDescriptor.MODE_READ_WRITE : ParcelFileDescriptor.MODE_READ_ONLY;
        return ParcelFileDescriptor.open(f, flags);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        try {
            File f = resolve(uri);
            String[] cols = projection != null ? projection
                    : new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };
            MatrixCursor cursor = new MatrixCursor(cols, 1);
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                String col = cols[i];
                if (OpenableColumns.DISPLAY_NAME.equals(col)) row[i] = f.getName();
                else if (OpenableColumns.SIZE.equals(col)) row[i] = Long.valueOf(f.length());
                else row[i] = null;
            }
            cursor.addRow(row);
            return cursor;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
