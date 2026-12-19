package com.dsh.agent.ui;

import android.app.AlertDialog;
import android.app.Fragment;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.dsh.agent.R;
import com.dsh.agent.core.App;
import com.dsh.agent.core.EventBus;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.shizuku.Shell;
import com.dsh.agent.shizuku.ShizukuGateway;
import com.dsh.agent.store.SecureStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Set;

/**
 * 设置页。
 *
 * <p>四块内容：Shizuku 状态与授权、系统权限入口、危险操作（清日志 / 导出日志 / 清除密钥）、
 * 关于信息；底部再追加一张「关于 GUI 自动化」说明卡（纯代码构建，不依赖额外布局文件）。
 *
 * <p>没有 AndroidX：Fragment / AlertDialog 都用 {@code android.app.*}，分享用
 * {@code Intent.ACTION_SEND + text/plain}。日志文件写到 {@code getExternalFilesDir(null)}，
 * 由于本工程没有 FileProvider，分享时把日志正文放在 EXTRA_TEXT 里，文件路径同时写在正文头部。
 */
public class SettingsFragment extends Fragment {

    private static final String TAG = "SettingsFragment";

    /** Shizuku 的应用包名。 */
    private static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    /** Shizuku 下载页。 */
    private static final String SHIZUKU_URL = "https://shizuku.rikka.app/download/";
    /** 清除密钥时要手输的确认词。 */
    private static final String WIPE_KEYWORD = "DELETE";
    /** 分享文本上限，避免 Binder 事务超限。 */
    private static final int SHARE_TEXT_LIMIT = 60000;
    /** 导出文件名前缀。 */
    private static final String LOG_FILE_PREFIX = "dsh-agent-log-";

    /** Shizuku 正常可用。 */
    private static final int ST_OK = 0;
    /** 没装 Shizuku。 */
    private static final int ST_NOT_INSTALLED = 1;
    /** 装了但服务没跑（典型：重启后没重新启动服务）。 */
    private static final int ST_NOT_RUNNING = 2;
    /** 服务在跑，但没有授权。 */
    private static final int ST_DENIED = 3;

    private TextView tvShizukuStatus;
    private TextView tvMode;
    private TextView tvAbout;

    /** 刷新序号：只接受最新一次后台探测的结果。 */
    private volatile int statusSeq;
    /** 当前弹出的对话框（Fragment 销毁时先关掉，避免 WindowLeaked）。 */
    private AlertDialog dialog;
    /** Shizuku 状态变化时自动刷新（Agent/命令页连上服务后，这里不用手动点）。 */
    private EventBus.Listener statusListener;

    public SettingsFragment() {
        // 必须保留 public 无参构造
    }

    // ------------------------------------------------------------------ 生命周期

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        try {
            return inflater.inflate(R.layout.fragment_settings, container, false);
        } catch (Throwable t) {
            Log.e(TAG, "onCreateView failed", t);
            return PageError.create(getActivity(), "设置", t);
        }
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        try {
            setupView(view);
        } catch (Throwable t) {
            Log.e(TAG, "onViewCreated failed", t);
        }
    }

    private void setupView(View view) {
        tvShizukuStatus = (TextView) view.findViewById(R.id.tv_shizuku_status);
        tvMode = (TextView) view.findViewById(R.id.tv_mode);
        tvAbout = (TextView) view.findViewById(R.id.tv_about);

        // ---- Shizuku 区 ----
        View btnShizuku = view.findViewById(R.id.btn_shizuku);
        if (btnShizuku != null) {
            btnShizuku.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    onShizukuButton();
                }
            });
        }

        // ---- 权限区 ----
        View btnOverlay = view.findViewById(R.id.btn_overlay);
        if (btnOverlay != null) {
            btnOverlay.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    openOverlaySettings();
                }
            });
        }
        View btnNotification = view.findViewById(R.id.btn_notification);
        if (btnNotification != null) {
            btnNotification.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    openNotificationSettings();
                }
            });
        }

        // ---- 危险区 ----
        View btnClearLog = view.findViewById(R.id.btn_clear_log);
        if (btnClearLog != null) {
            btnClearLog.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    confirmClearLog();
                }
            });
        }
        View btnExportLog = view.findViewById(R.id.btn_export_log);
        if (btnExportLog != null) {
            btnExportLog.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    exportLog();
                }
            });
        }
        View btnWipeKeys = view.findViewById(R.id.btn_wipe_keys);
        if (btnWipeKeys != null) {
            btnWipeKeys.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    confirmWipeKeys();
                }
            });
        }

        fillLabels(view);

        // ---- 关于 + 说明卡 ----
        fillAbout();
        attachGuiAutomationCard(view);
        attachGatewayCard(view);
        attachUpdateCard(view);
        attachConnectionCard(view);
        refreshStatus();
    }

    @Override
    public void onResume() {
        super.onResume();
        // 从系统设置页返回、或 Shizuku 服务刚启动时，状态都会变：每次回到前台都重新探测
        refreshStatus();
        fillAbout();
        // 别的页面连上 Shizuku / 切换执行模式时会 post STATUS，这里跟着刷新
        if (statusListener != null) EventBus.unregister(statusListener);
        statusListener = new EventBus.Listener() {
            public void onEvent(String type, Object payload) {
                if (EventBus.STATUS.equals(type) && isAdded()) refreshStatus();
            }
        };
        EventBus.register(statusListener);
    }

    @Override
    public void onPause() {
        if (statusListener != null) {
            EventBus.unregister(statusListener);
            statusListener = null;
        }
        if (connectionCard != null) connectionCard.dismiss();
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        statusSeq++;
        dismissDialog();
        if (connectionCard != null) connectionCard.dismiss();
        tvShizukuStatus = null;
        tvMode = null;
        tvAbout = null;
        super.onDestroyView();
    }

    // ------------------------------------------------------------------ 文案

    /**
     * 布局里的分区标题和按钮文字是空的（文案统一写在 Java 里），这里补上。
     * 用 getIdentifier 按名字找，布局里没有的 id 自动跳过，不会因为布局少一个 id 就崩。
     */
    private void fillLabels(View root) {
        if (root == null) return;
        setTextIfBlank(root, "tv_shizuku_title", "Shizuku 授权");
        setTextIfBlank(root, "btn_shizuku", "授权 / 连接 Shizuku");
        setTextIfBlank(root, "tv_permission_title", "系统权限");
        setTextIfBlank(root, "tv_overlay_title", "悬浮窗（屏幕预览 / 悬浮按钮）");
        setTextIfBlank(root, "btn_overlay", "去设置");
        setTextIfBlank(root, "tv_notification_title", "通知（运行状态、常驻提示）");
        setTextIfBlank(root, "btn_notification", "去设置");
        setTextIfBlank(root, "tv_danger_title", "危险操作");
        setTextIfBlank(root, "btn_clear_log", "清空日志");
        setTextIfBlank(root, "btn_export_log", "导出日志并分享");
        setTextIfBlank(root, "btn_wipe_keys", "清除所有密钥");
    }

    private void setTextIfBlank(View root, String idName, String text) {
        View v = viewById(root, idName);
        if (!(v instanceof TextView)) return;
        TextView tv = (TextView) v;
        CharSequence cur = tv.getText();
        if (cur == null || cur.toString().trim().length() == 0) tv.setText(text);
    }

    /** 按 id 名取 View；找不到返回 null（不抛异常）。 */
    private View viewById(View root, String idName) {
        if (root == null || idName == null) return null;
        Context c = root.getContext();
        if (c == null) return null;
        try {
            int id = c.getResources().getIdentifier(idName, "id", c.getPackageName());
            if (id == 0) return null;
            return root.findViewById(id);
        } catch (Throwable t) {
            Log.e(TAG, "找不到 id：" + idName, t);
            return null;
        }
    }

    // ------------------------------------------------------------------ Shizuku 状态

    /**
     * 后台读取 Shizuku / Shell 状态再回主线程刷新。
     * statusText()、describeMode() 都可能走 IPC，不能直接在主线程反复调用。
     */
    private void refreshStatus() {
        final int seq = ++statusSeq;
        postIo(new Runnable() {
            public void run() {
                String status;
                String mode;
                try {
                    String s = ShizukuGateway.statusText();
                    status = isBlank(s) ? "Shizuku 状态未知" : s;
                } catch (Throwable t) {
                    Log.e(TAG, "ShizukuGateway.statusText() 失败", t);
                    status = "Shizuku 状态读取失败：" + shortError(t);
                }
                try {
                    String m = Shell.describeMode();
                    mode = isBlank(m) ? "未知" : m;
                } catch (Throwable t) {
                    Log.e(TAG, "Shell.describeMode() 失败", t);
                    mode = "读取失败：" + shortError(t);
                }
                final String fStatus = status;
                final String fMode = mode;
                Util.ui(new Runnable() {
                    public void run() {
                        if (seq != statusSeq) return;      // 已被更新的刷新取代
                        if (!isAdded()) return;
                        if (tvShizukuStatus != null) tvShizukuStatus.setText(fStatus);
                        if (tvMode != null) tvMode.setText(fMode);
                    }
                });
            }
        });
    }

    private void onShizukuButton() {
        if (getActivity() == null) return;
        toast("正在请求 Shizuku 授权…");
        try {
            ShizukuGateway.ensure(new ShizukuGateway.Cb() {
                public void onResult(final boolean ok, final String msg) {
                    Util.ui(new Runnable() {
                        public void run() {
                            if (!isAdded()) return;
                            refreshStatus();
                            if (ok) {
                                toast(isBlank(msg) ? "Shizuku 已就绪" : msg);
                                return;
                            }
                            toast(isBlank(msg) ? "Shizuku 不可用" : msg);
                            // 失败原因要在后台探测（PackageManager / Binder），再回主线程弹窗
                            postIo(new Runnable() {
                                public void run() {
                                    final int state = shizukuState();
                                    Util.ui(new Runnable() {
                                        public void run() {
                                            if (state != ST_OK && isAdded()) showShizukuHelpDialog(state, msg);
                                        }
                                    });
                                }
                            });
                        }
                    });
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "ShizukuGateway.ensure() 失败", t);
            final String detail = shortError(t);
            toast("请求 Shizuku 授权失败：" + detail);
            postIo(new Runnable() {
                public void run() {
                    final int state = shizukuState();
                    Util.ui(new Runnable() {
                        public void run() {
                            if (state != ST_OK && isAdded()) showShizukuHelpDialog(state, detail);
                        }
                    });
                }
            });
        }
    }

    /**
     * 探测 Shizuku 状态。会走 PackageManager 与 Binder，必须在后台线程调用。
     */
    private int shizukuState() {
        Context c;
        try {
            c = App.ctx();
        } catch (Throwable t) {
            c = getActivity();
        }
        if (c == null) return ST_OK;
        if (!isShizukuInstalled(c)) return ST_NOT_INSTALLED;
        try {
            if (ShizukuGateway.isAlive()) return ST_OK;
            ShizukuGateway.Mode mode = ShizukuGateway.mode();
            if (mode == null || mode == ShizukuGateway.Mode.NONE) {
                // 模式为空：服务没起来，或起来但没给权限 —— 用 statusText 区分
                String st = ShizukuGateway.statusText();
                if (st != null) {
                    String low = st.toLowerCase(Locale.US);
                    if (st.indexOf("未授权") >= 0 || st.indexOf("未获得") >= 0
                            || st.indexOf("无权限") >= 0 || low.indexOf("denied") >= 0
                            || low.indexOf("not granted") >= 0) {
                        return ST_DENIED;
                    }
                }
                return ST_NOT_RUNNING;
            }
            return ST_OK;
        } catch (Throwable t) {
            Log.e(TAG, "探测 Shizuku 运行状态失败", t);
            return ST_NOT_RUNNING;
        }
    }

    private boolean isShizukuInstalled(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
            return pi != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 连不上时的说明对话框。
     *
     * @param state  {@link #shizukuState()} 的结果
     * @param detail 失败原因（可为空）
     */
    private void showShizukuHelpDialog(final int state, String detail) {
        final Context c = getActivity();
        if (c == null) return;

        String title;
        StringBuilder sb = new StringBuilder();
        if (state == ST_NOT_INSTALLED) {
            title = "请先安装 Shizuku";
            sb.append("没有检测到 Shizuku。\n\n");
            sb.append("请先安装 Shizuku 并启动服务，否则 GUI 自动化无法执行点击、输入、读取界面等操作。\n\n");
            sb.append("步骤：\n");
            sb.append("1. 点下面的「打开下载页」安装 Shizuku（Android 11+ 可直接启动，低版本需用电脑 ADB 启动一次）；\n");
            sb.append("2. 在 Shizuku 里点「启动服务」；\n");
            sb.append("3. 回到本应用，点「授权 / 连接 Shizuku」并允许授权。");
        } else if (state == ST_DENIED) {
            title = "Shizuku 还没有授权本应用";
            sb.append("Shizuku 服务在运行，但本应用没有拿到授权。\n\n");
            sb.append("请在弹出的授权框里点「允许」；如果没有弹出，回到本页重新点「授权 / 连接 Shizuku」，"
                    + "或到 Shizuku 应用里把本应用加入已授权列表。");
        } else {
            title = "Shizuku 服务没有运行";
            sb.append("已检测到 Shizuku，但服务没有启动。\n\n");
            sb.append("请打开 Shizuku 点「启动服务」（手机重启后需要重新启动），然后回到本页重新授权。\n\n");
            sb.append("如果 Shizuku 版本太旧或已损坏，也可以从下载页重装。");
        }
        if (!isBlank(detail)) {
            sb.append("\n\n详细信息：").append(detail);
        }

        AlertDialog.Builder b = new AlertDialog.Builder(c)
                .setTitle(title)
                .setMessage(sb.toString())
                .setPositiveButton("打开下载页", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        openShizukuDownload();
                    }
                })
                .setNegativeButton("知道了", null);
        if (state != ST_NOT_INSTALLED) {
            b.setNeutralButton("打开 Shizuku", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int which) {
                    openShizukuApp();
                }
            });
        }
        showDialog(b.create());
    }

    /** 直接拉起 Shizuku 应用（启动服务 / 看授权列表）。 */
    private void openShizukuApp() {
        Context c = getActivity();
        if (c == null) return;
        try {
            Intent i = c.getPackageManager().getLaunchIntentForPackage(SHIZUKU_PKG);
            if (i == null) {
                toast("没有找到 Shizuku 应用，请先从下载页安装");
                openShizukuDownload();
                return;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            Log.e(TAG, "打开 Shizuku 应用失败", t);
            toast("打不开 Shizuku，请手动到桌面启动");
        }
    }

    /** 打开 Shizuku 下载页；没有浏览器/跳转失败就把链接复制到剪贴板。 */
    private void openShizukuDownload() {
        Context c = getActivity();
        if (c == null) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_URL));
            startActivity(i);
        } catch (Throwable t) {
            Log.e(TAG, "打开 Shizuku 下载页失败，改为复制链接", t);
            copyShizukuLink();
        }
    }

    /** 后台任务用的稳定 Context：优先 Application，避免持有已销毁的 Activity。 */
    private Context stableContext() {
        try {
            Context app = App.ctx();
            if (app != null) return app;
        } catch (Throwable ignored) {}
        return getActivity();
    }

    private void copyShizukuLink() {
        Util.copyToClipboard(SHIZUKU_URL);
        toast("打不开下载页，链接已复制：" + SHIZUKU_URL);
    }

    // ------------------------------------------------------------------ 系统权限

    private void openOverlaySettings() {
        Context c = getActivity();
        if (c == null) return;
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + c.getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            Log.e(TAG, "跳转悬浮窗权限页失败，尝试无包名跳转", t);
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
            } catch (Throwable t2) {
                Log.e(TAG, "跳转悬浮窗权限页彻底失败", t2);
                toast("打不开悬浮窗设置，请到系统设置 → 应用 → 特殊权限里手动授权");
            }
        }
    }

    private void openNotificationSettings() {
        Context c = getActivity();
        if (c == null) return;
        String pkg = c.getPackageName();
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, pkg);
            startActivity(i);
            return;
        } catch (Throwable t) {
            Log.e(TAG, "跳转通知设置失败，尝试应用详情页", t);
        }
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
            startActivity(i);
        } catch (Throwable t) {
            Log.e(TAG, "跳转应用详情页失败", t);
            toast("打不开通知设置，请到系统设置 → 通知里手动调整");
        }
    }

    // ------------------------------------------------------------------ 危险操作

    private void confirmClearLog() {
        Context c = getActivity();
        if (c == null) return;
        AlertDialog dlg = new AlertDialog.Builder(c)
                .setTitle("清空日志")
                .setMessage("将清空内存中的运行日志（环形缓冲，最多 3000 行）。已导出的文本文件不受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        try {
                            Log.clear();
                            toast("日志已清空");
                        } catch (Throwable t) {
                            Log.e(TAG, "Log.clear() 失败", t);
                            toast("清空失败：" + shortError(t));
                        }
                    }
                })
                .create();
        showDialog(dlg);
    }

    /**
     * 导出日志：后台拼内容 + 写文件，主线程弹分享。
     * 文件：getExternalFilesDir(null)/dsh-agent-log-&lt;yyyyMMdd-HHmmss&gt;.txt
     */
    private void exportLog() {
        final Context c = stableContext();
        if (c == null) return;
        toast("正在生成日志文件…");

        final String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        postIo(new Runnable() {
            public void run() {
                StringBuilder head = new StringBuilder();
                head.append("DSH Agent 日志导出\n");
                head.append("时间：").append(Util.humanTime(System.currentTimeMillis())).append('\n');
                head.append("应用：").append(appLabel(c)).append('\n');
                head.append("设备：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
                head.append("系统：").append(Util.sdkName()).append('\n');
                head.append("Shizuku：").append(safeShizukuText()).append('\n');
                head.append("Shell：").append(safeShellMode()).append('\n');
                head.append("已保存密钥条目：").append(safeKeyCount()).append('\n');
                head.append("（此文件不含密钥明文）\n");
                head.append("---------------- 日志 ----------------\n");

                String dump;
                try {
                    dump = Log.dump();
                } catch (Throwable t) {
                    Log.e(TAG, "Log.dump() 失败", t);
                    dump = "(日志读取失败：" + shortError(t) + ")\n";
                }
                if (dump == null) dump = "";
                String content = head.toString() + dump;

                File dir;
                try {
                    dir = c.getExternalFilesDir(null);
                } catch (Throwable t) {
                    dir = null;
                }
                if (dir == null) {
                    try {
                        dir = c.getFilesDir();
                    } catch (Throwable t) {
                        dir = null;
                    }
                }

                File file = null;
                String err = null;
                if (dir == null) {
                    err = "没有可用的应用目录";
                } else {
                    try {
                        if (!dir.exists() && !dir.mkdirs()) {
                            throw new java.io.IOException("无法创建目录 " + dir.getAbsolutePath());
                        }
                        File f = new File(dir, LOG_FILE_PREFIX + stamp + ".txt");
                        Writer w = new OutputStreamWriter(new FileOutputStream(f), "UTF-8");
                        try {
                            w.write(content);
                            w.flush();
                        } finally {
                            w.close();
                        }
                        file = f;
                    } catch (Throwable t) {
                        Log.e(TAG, "写日志文件失败", t);
                        err = shortError(t);
                        file = null;
                    }
                }

                final File fFile = file;
                final String fErr = err;
                final String fContent = content;
                Util.ui(new Runnable() {
                    public void run() {
                        if (!isAdded()) return;
                        if (fFile != null) {
                            toast("日志已保存：" + fFile.getAbsolutePath());
                        } else {
                            toast("保存文件失败（" + fErr + "），改为直接分享文本");
                        }
                        shareLog(stamp, fFile, fContent);
                    }
                });
            }
        });
    }

    /**
     * 分享日志。纯 framework 没有 FileProvider，file:// 会被 StrictMode 拦，
     * 所以正文（含文件路径）走 EXTRA_TEXT，MIME 用 text/plain。
     */
    private void shareLog(String stamp, File file, String content) {
        if (getActivity() == null) return;
        String text = content == null ? "" : content;
        if (text.length() > SHARE_TEXT_LIMIT) {
            text = text.substring(0, SHARE_TEXT_LIMIT) + "\n…（正文过长已截断，完整内容见上面保存的文件）";
        }
        StringBuilder body = new StringBuilder();
        if (file != null) {
            body.append("日志文件：").append(file.getAbsolutePath()).append("\n\n");
        } else {
            body.append("日志文件保存失败，以下为内存中的日志内容。\n\n");
        }
        body.append(text);

        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "DSH Agent 日志 " + stamp);
        send.putExtra(Intent.EXTRA_TEXT, body.toString());
        try {
            startActivity(Intent.createChooser(send, "分享日志"));
        } catch (Throwable t) {
            Log.e(TAG, "分享日志失败，改为复制到剪贴板", t);
            Util.copyToClipboard(body.toString());
            toast("没有可用的分享应用，日志已复制到剪贴板");
        }
    }

    /** 强确认：必须输入 DELETE 才清除全部密钥。条目数在后台读，避免主线程碰 Keystore。 */
    private void confirmWipeKeys() {
        if (getActivity() == null) return;
        postIo(new Runnable() {
            public void run() {
                final int count = safeKeyCount();
                Util.ui(new Runnable() {
                    public void run() {
                        if (isAdded()) buildWipeDialog(count);
                    }
                });
            }
        });
    }

    private void buildWipeDialog(int count) {
        final Context c = getActivity();
        if (c == null) return;

        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, dp(6), pad, 0);

        TextView warn = new TextView(c);
        warn.setText("将删除本机保存的全部 API Key 与密钥（当前 " + count + " 项），并销毁 AndroidKeyStore 里的主密钥。"
                + "删除后无法恢复，已保存的模型会因缺少密钥而调用失败。");
        warn.setTextSize(14);
        warn.setTextColor(0xFFF87171);
        box.addView(warn);

        TextView hint = new TextView(c);
        hint.setText("请输入 " + WIPE_KEYWORD + " 以确认：");
        hint.setTextSize(14);
        hint.setTextColor(0xFFE7E9F0);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(14);
        box.addView(hint, hintLp);

        final EditText input = new EditText(c);
        input.setSingleLine(true);
        input.setHint(WIPE_KEYWORD);
        input.setTextColor(0xFFE7E9F0);
        input.setHintTextColor(0xFFA3A9B8);
        input.setBackgroundResource(R.drawable.bg_input_dark);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputLp.topMargin = dp(6);
        box.addView(input, inputLp);

        final AlertDialog dlg = new AlertDialog.Builder(c)
                .setTitle("清除所有密钥")
                .setView(box)
                .setPositiveButton("确认清除", null)
                .setNegativeButton("取消", null)
                .create();

        dlg.setOnShowListener(new DialogInterface.OnShowListener() {
            public void onShow(DialogInterface d) {
                AlertDialog a = (AlertDialog) d;
                View ok = a.getButton(AlertDialog.BUTTON_POSITIVE);
                if (ok == null) return;
                ok.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        String typed = input.getText() == null ? "" : input.getText().toString().trim();
                        if (!WIPE_KEYWORD.equals(typed)) {
                            toast("输入不匹配，请完整输入 " + WIPE_KEYWORD + "（区分大小写）");
                            return;
                        }
                        dlg.dismiss();
                        doWipeKeys();
                    }
                });
            }
        });
        showDialog(dlg);
    }

    private void doWipeKeys() {
        postIo(new Runnable() {
            public void run() {
                final int before = safeKeyCount();
                String err = null;
                try {
                    SecureStore.wipe();
                } catch (Throwable t) {
                    Log.e(TAG, "SecureStore.wipe() 失败", t);
                    err = shortError(t);
                }
                final String fErr = err;
                Util.ui(new Runnable() {
                    public void run() {
                        if (fErr != null) {
                            toast("清除失败：" + fErr);
                            return;
                        }
                        refreshStatus();
                        // 模型页要跟着刷新（密钥没了，列表里的状态会变）
                        EventBus.post(EventBus.CONFIG_CHANGED, "secure-store.wiped");
                        toast("已清除 " + before + " 项密钥，请重新填写 API Key");
                    }
                });
            }
        });
    }

    // ------------------------------------------------------------------ 关于

    private void fillAbout() {
        Context c = getActivity();
        if (c == null || tvAbout == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append(appLabel(c)).append('\n');
        sb.append("签名：Hkio（v1+v2+v3）").append('\n');
        sb.append(Util.sdkName()).append('\n');
        sb.append("用大模型驱动 Android 界面：在 Shizuku 授权下读取屏幕、点击、输入，把一句话变成一串界面操作。");
        tvAbout.setText(sb.toString());
    }

    /** 「应用名 v版本(版本号)」，读不到就退回包名。 */
    private String appLabel(Context c) {
        String name = "DSH Agent";
        String version = "?";
        String code = "?";
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            version = pi.versionName == null ? "?" : pi.versionName;
            code = String.valueOf(pi.versionCode);
            if (pi.applicationInfo != null) {
                CharSequence label = pi.applicationInfo.loadLabel(c.getPackageManager());
                if (label != null && label.length() > 0) name = label.toString();
            }
        } catch (Throwable t) {
            Log.e(TAG, "读取版本信息失败", t);
            return c.getPackageName();
        }
        return name + " v" + version + "(" + code + ")";
    }

    // ------------------------------------------------------------------ GUI 自动化说明卡

    /** 说明卡直接追加到页面内容容器底部（布局里没有预留占位）。 */
    private void attachGuiAutomationCard(View root) {
        ViewGroup host = contentHost(root);
        if (host == null) return;
        View card = buildGuiAutomationCard(host.getContext());
        ViewGroup.MarginLayoutParams lp = new ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(16);
        lp.bottomMargin = dp(12);
        host.addView(card, lp);
    }

    /** ScrollView 只能有一个子 View，所以往它的内容 LinearLayout 里加。 */
    private GatewayCard gatewayCard;
    private UpdateCard updateCard;
    private ConnectionCard connectionCard;

    private void attachConnectionCard(View root) {
        ViewGroup host = contentHost(root);
        if (host == null) return;
        try {
            connectionCard = new ConnectionCard(getActivity());
            connectionCard.attach(host);
        } catch (Throwable t) {
            Log.e(TAG, "连接卡片创建失败", t);
        }
    }

    private void attachUpdateCard(View root) {
        ViewGroup host = contentHost(root);
        if (host == null) return;
        try {
            updateCard = new UpdateCard(getActivity());
            updateCard.attach(host);
        } catch (Throwable t) {
            Log.e(TAG, "更新卡片创建失败", t);
        }
    }

    private void attachGatewayCard(View root) {
        ViewGroup host = contentHost(root);
        if (host == null) return;
        try {
            gatewayCard = new GatewayCard(getActivity());
            gatewayCard.attach(host);
        } catch (Throwable t) {
            Log.e("SettingsFragment", "网关卡片创建失败", t);
        }
    }

    private ViewGroup contentHost(View root) {
        if (!(root instanceof ViewGroup)) return null;
        if (root instanceof ScrollView) {
            ViewGroup sv = (ViewGroup) root;
            if (sv.getChildCount() > 0 && sv.getChildAt(0) instanceof ViewGroup) {
                return (ViewGroup) sv.getChildAt(0);
            }
            return null;
        }
        if (root instanceof LinearLayout) return (LinearLayout) root;
        ViewGroup vertical = findVertical(root, 0);
        return vertical != null ? vertical : (ViewGroup) root;
    }

    private ViewGroup findVertical(View v, int depth) {
        if (depth > 8 || !(v instanceof ViewGroup)) return null;
        ViewGroup g = (ViewGroup) v;
        if (g instanceof LinearLayout && ((LinearLayout) g).getOrientation() == LinearLayout.VERTICAL) {
            return g;
        }
        for (int i = 0; i < g.getChildCount(); i++) {
            ViewGroup found = findVertical(g.getChildAt(i), depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    private View buildGuiAutomationCard(Context c) {
        int pad = dp(14);

        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(12));
        bg.setColor(0xFFF3F5F8);
        bg.setStroke(dp(1), 0xFFE1E5EB);
        card.setBackground(bg);

        TextView title = new TextView(c);
        title.setText("关于 GUI 自动化");
        title.setTextSize(15);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFF1F2328);
        card.addView(title);

        TextView sub = new TextView(c);
        sub.setText("这一页的开关决定 Agent 能不能真的动你的手机。");
        sub.setTextSize(12);
        sub.setTextColor(0xFF6B7280);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(4);
        card.addView(sub, subLp);

        String[] items = new String[]{
                "需要 Shizuku 授权：点击、输入、读界面都靠 Shizuku 以 shell（或 root）身份执行 input / am / uiautomator 命令。第一次用要装 Shizuku 并启动服务，再回本页点「授权 / 连接 Shizuku」。手机重启、Shizuku 服务被停掉后，需要重新启动并重新授权。",
                "无障碍与截图限制：没开无障碍服务时只能靠 uiautomator dump 读界面节点，速度慢且拿不到部分自绘内容。系统权限弹窗、锁屏、支付与银行类页面、部分游戏会禁止截屏和读取，Agent 只能等待或请你手动操作。MIUI / ColorOS / HarmonyOS 等厂商系统还可能额外限制后台运行和截屏，需要单独放开权限。",
                "中文输入的已知限制：shell 的 input text 只支持 ASCII，直接输入中文会失败或变成问号。要往输入框里打中文，需要先安装 ADBKeyboard 并把它设为当前输入法（或先用「写入剪贴板 + 粘贴」的方式绕过）。",
                "日志与排障：每一步动作都会写进日志。出问题时先看 Agent 页的步骤时间线，再回到上面的「导出日志」，把文件或正文发给开发者。",
                "风险提示：GUI Agent 会真的按屏幕坐标点，可能误点。涉及删除、支付、发消息的操作，请在 Agent 页打开「点击前确认」。"
        };
        for (int i = 0; i < items.length; i++) {
            TextView tv = new TextView(c);
            tv.setText("• " + items[i]);
            tv.setTextSize(13);
            tv.setTextColor(0xFF4A5058);
            tv.setLineSpacing(dp(2), 1.0f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(i == 0 ? 10 : 8);
            card.addView(tv, lp);
        }
        return card;
    }

    // ------------------------------------------------------------------ 小工具

    /** 弹窗统一登记：同一时间只留一个，页面销毁时一起关掉。 */
    private void showDialog(AlertDialog d) {
        if (d == null) return;
        dismissDialog();
        dialog = d;
        try {
            d.show();
        } catch (Throwable t) {
            Log.e(TAG, "显示对话框失败", t);
            dialog = null;
        }
    }

    private void dismissDialog() {
        AlertDialog d = dialog;
        dialog = null;
        if (d == null) return;
        try {
            if (d.isShowing()) d.dismiss();
        } catch (Throwable ignored) {}
    }

    private int dp(float v) {
        Context c = getActivity();
        if (c == null) return Math.round(v);
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /** 必须运行在后台：状态探测、文件写入、Keystore 操作都不放主线程。 */
    private void postIo(Runnable r) {
        try {
            App.io().execute(r);
        } catch (Throwable t) {
            Log.e(TAG, "App.io() 不可用，改用临时线程", t);
            try {
                new Thread(r, "settings-io").start();
            } catch (Throwable t2) {
                Log.e(TAG, "临时线程也起不来", t2);
            }
        }
    }

    private void toast(String s) {
        if (s == null || s.length() == 0) return;
        Context c = getActivity();
        if (c == null) {
            Util.toast(s);
            return;
        }
        try {
            Toast.makeText(c.getApplicationContext(), s, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Util.toast(s);
        }
    }

    private String safeShizukuText() {
        try {
            String s = ShizukuGateway.statusText();
            return isBlank(s) ? "未知" : s;
        } catch (Throwable t) {
            return "读取失败（" + shortError(t) + "）";
        }
    }

    private String safeShellMode() {
        try {
            String m = Shell.describeMode();
            return isBlank(m) ? "未知" : m;
        } catch (Throwable t) {
            return "读取失败（" + shortError(t) + "）";
        }
    }

    private int safeKeyCount() {
        try {
            Set<String> keys = SecureStore.keys();
            return keys == null ? 0 : keys.size();
        } catch (Throwable t) {
            Log.e(TAG, "读取密钥条目数失败", t);
            return 0;
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().length() == 0;
    }

    private static String shortError(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        String cls = t.getClass().getSimpleName();
        return (m == null || m.length() == 0) ? cls : (cls + "：" + m);
    }
}
