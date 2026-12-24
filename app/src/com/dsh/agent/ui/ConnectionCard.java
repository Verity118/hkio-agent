package com.dsh.agent.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.dsh.agent.R;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;

/**
 * 设置页里的「连接公共 DSH」卡片：
 * <ul>
 *   <li>「连接公共 DSH」按钮：三重警告后，App 通过 {@code gh codespace ssh} 在码空间里运行
 *       {@link EngineLauncher} 的启动脚本——DSH 已在运行就直接进入，没运行就启动引擎，
 *       实时显示输出，成功拿到 WebUI 地址后打开；</li>
 *   <li>「连接设置」：修改公共 DSH 地址（自动推导码空间名称）或直接填写码空间名称。</li>
 * </ul>
 */
public final class ConnectionCard {

    private static final String TAG = "ConnectionCard";

    private final Context ctx;
    /** 当前正在显示的对话框；由 SettingsFragment 在离开页面时调用 {@link #dismiss()}。 */
    private AlertDialog currentDialog;

    /** 是否正在启动引擎（防止重复点击/重复执行远端脚本）。 */
    private boolean engineRunning = false;
    /** 正在运行的启动任务句柄（离开页面时可取消）。 */
    private EngineLauncher.Handle engineHandle = null;
    /** 启动序号：取消/重新启动后旧回调直接丢弃。 */
    private int engineAttempt = 0;

    /** 关闭当前对话框（Fragment 销毁/切页时调用，避免 WindowLeaked）。 */
    public void dismiss() {
        cancelEngine();
        try {
            if (currentDialog != null) currentDialog.dismiss();
        } catch (Throwable ignored) {}
        currentDialog = null;
    }

    private void cancelEngine() {
        engineAttempt++;
        EngineLauncher.Handle h = engineHandle;
        engineHandle = null;
        engineRunning = false;
        if (h != null) {
            try { h.cancel(); } catch (Throwable ignored) {}
        }
    }

    private AlertDialog show(AlertDialog d) {
        currentDialog = d;
        d.show();
        return d;
    }

    public ConnectionCard(Context ctx) {
        this.ctx = ctx;
    }

    public View attach(ViewGroup parent) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        int p = Util.dp(16);
        card.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Util.dp(12);
        card.setLayoutParams(lp);

        TextView title = new TextView(ctx);
        title.setText("连接公共 DSH");
        title.setTextSize(16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFF1A1C22);
        card.addView(title);

        TextView desc = new TextView(ctx);
        desc.setText("连接前会先弹出三重警告。确认后 App 会用自带的 gh / ssh 在码空间里运行启动脚本："
                + "DSH 已在运行就直接进入，没运行就启动引擎，并把输出显示出来，再打开它的 WebUI。"
                + "公共 DSH 是共享实例，可能看到别人的对话记录。");
        desc.setTextSize(12);
        desc.setTextColor(0xFF5A5F6B);
        desc.setPadding(0, Util.dp(6), 0, Util.dp(10));
        card.addView(desc);

        // 公共 DSH 按钮
        Button btnPublic = new Button(ctx);
        btnPublic.setText("连接公共 DSH（WebUI）");
        btnPublic.setTextSize(13);
        btnPublic.setBackgroundResource(R.drawable.bg_button_primary);
        btnPublic.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams publicLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        publicLp.topMargin = Util.dp(8);
        btnPublic.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                connectPublicDsh();
            }
        });
        card.addView(btnPublic, publicLp);

        // 地址设置行
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, Util.dp(10), 0, 0);
        TextView lbl = new TextView(ctx);
        lbl.setText("地址");
        lbl.setTextSize(13);
        lbl.setTextColor(0xFF1A1C22);
        row.addView(lbl);
        Button btnEdit = new Button(ctx);
        btnEdit.setText("连接设置");
        btnEdit.setTextSize(12);
        btnEdit.setBackgroundResource(R.drawable.bg_button_outlined);
        btnEdit.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { editUrls(); }
        });
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        editLp.leftMargin = Util.dp(10);
        row.addView(btnEdit, editLp);
        card.addView(row);

        parent.addView(card);
        return card;
    }

    private void connectPublicDsh() {
        String cs = ConnectionConfig.resolvePublicCodespaceName();
        if (cs == null || cs.trim().isEmpty()) {
            Util.toast("请先在「连接设置」里填写公共 DSH 地址（或码空间名称）");
            editUrls();
            return;
        }
        final String codespace = cs.trim();
        final String fallback = ConnectionConfig.publicDshUrl();
        tripleWarn(
                "可能有别人的对话记录",
                "公共 DSH 是共享实例，其他人也在使用。里面可能包含别人的对话记录、文件和工作区，"
                        + "你看到的内容不一定属于你，也请勿删除或修改别人的东西。",
                "服务器存储空间有限",
                "公共 DSH 所在的服务器存储空间有限（共享资源），上传大文件或保存太多对话可能导致空间用满、"
                        + "服务不可用。",
                "确认连接公共 DSH？",
                "点击「继续连接」后，App 会用自带的 gh codespace ssh 在码空间（" + codespace
                        + "）里运行启动脚本并显示输出：DSH 已在运行就直接返回 WebUI 地址；没运行就启动引擎，"
                        + "等它就绪后再打开 WebUI。内置运行时随 APK 安装，不需要 Termux、Shizuku 或 Root。",
                new Runnable() {
                    public void run() {
                        startEngine("公共 DSH 引擎", codespace, fallback);
                    }
                });
    }

    /**
     * 启动（或复用）码空间里的 DSH 引擎：弹出一个深色输出对话框，实时显示 gh codespace ssh 的
     * 全部输出；成功拿到 DSH_URL 后用浏览器打开；失败留在对话框里展示原因。
     */
    private void startEngine(final String label, final String codespace, final String fallbackUrl) {
        if (engineRunning) {
            Util.toast("引擎正在启动，请稍候…");
            return;
        }

        final StringBuilder log = new StringBuilder();
        final TextView output = new TextView(ctx);
        output.setTextSize(11);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextColor(0xFFE7E9F0);
        output.setBackgroundResource(R.drawable.bg_log_terminal);
        int op = Util.dp(10);
        output.setPadding(op, op, op, op);
        output.setTextIsSelectable(true);

        final ScrollView scroll = new ScrollView(ctx);
        scroll.addView(output);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Util.dp(220));
        scrollLp.topMargin = Util.dp(10);

        final ProgressBar progress = new ProgressBar(ctx);
        progress.setIndeterminate(true);

        final TextView status = new TextView(ctx);
        status.setTextSize(12);
        status.setTextColor(0xFFE7E9F0);
        status.setText("正在连接码空间…");

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Util.dp(16), Util.dp(12), Util.dp(16), Util.dp(8));
        box.addView(status);
        box.addView(progress);
        box.addView(scroll, scrollLp);

        final AlertDialog dlg = new AlertDialog.Builder(ctx)
                .setTitle(label)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("取消", null)
                .setPositiveButton("仍然打开网页", null)
                .create();

        // 自定义监听：需要控制「取消是否 dismiss」「仍然打开网页前先取消启动」
        dlg.setOnShowListener(new DialogInterface.OnShowListener() {
            public void onShow(DialogInterface di) {
                Button cancel = dlg.getButton(AlertDialog.BUTTON_NEGATIVE);
                if (cancel != null) {
                    cancel.setOnClickListener(new View.OnClickListener() {
                        public void onClick(View v) {
                            cancelEngine();
                            try { dlg.dismiss(); } catch (Throwable ignored) {}
                        }
                    });
                }
                Button open = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
                if (open != null) {
                    open.setEnabled(fallbackUrl != null && !fallbackUrl.trim().isEmpty());
                    open.setOnClickListener(new View.OnClickListener() {
                        public void onClick(View v) {
                            String url = fallbackUrl == null ? "" : fallbackUrl.trim();
                            cancelEngine();
                            try { dlg.dismiss(); } catch (Throwable ignored) {}
                            if (url.length() > 0) openUrl(url);
                        }
                    });
                }
            }
        });

        final int attempt = ++engineAttempt;
        final Runnable appendLine = new Runnable() {
            public void run() {
                output.setText(log.toString());
                try {
                    scroll.post(new Runnable() {
                        public void run() { scroll.fullScroll(View.FOCUS_DOWN); }
                    });
                } catch (Throwable ignored) {}
            }
        };

        show(dlg);
        engineRunning = true;
        try {
            engineHandle = EngineLauncher.start(ctx, codespace, new EngineLauncher.Cb() {
                public void onLine(String line) {
                    if (line == null || attempt != engineAttempt) return;
                    if (log.length() > 60 * 1024) {
                        log.setLength(0);
                        log.append("…（输出过长，前面已省略）…\n");
                    }
                    log.append(line).append('\n');
                    status.setText("正在启动/检查引擎…（可继续查看输出）");
                    Util.ui(new Runnable() {
                        public void run() { appendLine.run(); }
                    });
                }

                public void onDone(EngineLauncher.Out out) {
                    if (attempt != engineAttempt) return;
                    engineRunning = false;
                    engineHandle = null;
                    try { progress.setVisibility(View.GONE); } catch (Throwable ignored) {}
                    if (out == null) {
                        status.setText("启动失败：没有结果");
                        return;
                    }
                    if (log.length() == 0 && out.text != null && out.text.length() > 0) {
                        // 有些失败路径没有逐行输出，至少把完整结果贴出来
                        log.append(out.text);
                        appendLine.run();
                    }
                    if (out.url != null && out.url.length() > 0) {
                        status.setText(out.alreadyRunning
                                ? "引擎已在运行，正在打开 WebUI…"
                                : "引擎已启动，正在打开 WebUI…");
                        try { dlg.dismiss(); } catch (Throwable ignored) {}
                        openUrl(out.url);
                        return;
                    }
                    if (out.alreadyRunning) {
                        status.setText("DSH 已在运行，但脚本没有返回登录地址。可以点「仍然打开网页」，"
                                + "或点「连接设置」更新地址后重试。");
                    } else {
                        status.setText("启动失败（退出码 " + out.code + "）。可查看上面的输出，"
                                + "或点「仍然打开网页」。");
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "启动引擎失败", t);
            engineRunning = false;
            engineHandle = null;
            progress.setVisibility(View.GONE);
            status.setText("启动失败：" + t.getMessage());
        }
    }

    /** 三重警告：依次弹三个对话框，前两个只是「警告」，第三个是「确认连接」。 */
    private void tripleWarn(String t1, String m1, String t2, String m2,
                            String t3, String m3, final Runnable onConfirm) {
        show(new AlertDialog.Builder(ctx)
                .setTitle("⚠ 警告 1/3：" + t1)
                .setMessage(m1)
                .setNegativeButton("取消", null)
                .setPositiveButton("我知道了", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        warn2(t2, m2, t3, m3, onConfirm);
                    }
                })
                .create());
    }

    private void warn2(final String t2, final String m2, final String t3, final String m3,
                       final Runnable onConfirm) {
        show(new AlertDialog.Builder(ctx)
                .setTitle("⚠ 警告 2/3：" + t2)
                .setMessage(m2)
                .setNegativeButton("取消", null)
                .setPositiveButton("我知道了", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        confirm3(t3, m3, onConfirm);
                    }
                })
                .create());
    }

    private void confirm3(String t3, String m3, final Runnable onConfirm) {
        show(new AlertDialog.Builder(ctx)
                .setTitle("⚠ 最后确认 3/3：" + t3)
                .setMessage(m3)
                .setNegativeButton("取消", null)
                .setPositiveButton("继续连接", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        try {
                            onConfirm.run();
                        } catch (Throwable t) {
                            Log.e(TAG, "连接操作失败", t);
                            Util.toast("连接失败：" + t.getMessage());
                        }
                    }
                })
                .create());
    }

    private void editUrls() {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Util.dp(16);
        box.setPadding(pad, pad, pad, pad);
        TextView lbl1 = new TextView(ctx);
        lbl1.setText("公共 DSH WebUI 地址");
        lbl1.setTextSize(12);
        lbl1.setTextColor(0xFFE7E9F0);
        box.addView(lbl1);
        final EditText et1 = new EditText(ctx);
        et1.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        et1.setHint("https://<码空间>-3080.app.github.dev/?token=…");
        et1.setText(ConnectionConfig.publicDshUrl());
        et1.setTextColor(0xFFE7E9F0);
        et1.setHintTextColor(0xFFA3A9B8);
        et1.setBackgroundResource(R.drawable.bg_input_dark);
        box.addView(et1);
        TextView lbl2 = new TextView(ctx);
        lbl2.setText("码空间名称（可选，留空则从地址推导）");
        lbl2.setTextSize(12);
        lbl2.setTextColor(0xFFE7E9F0);
        lbl2.setPadding(0, Util.dp(10), 0, 0);
        box.addView(lbl2);
        final EditText et2 = new EditText(ctx);
        et2.setInputType(InputType.TYPE_CLASS_TEXT);
        et2.setHint("stunning-space-…");
        et2.setText(ConnectionConfig.codespaceName());
        et2.setTextColor(0xFFE7E9F0);
        et2.setHintTextColor(0xFFA3A9B8);
        et2.setBackgroundResource(R.drawable.bg_input_dark);
        box.addView(et2);

        show(new AlertDialog.Builder(ctx)
                .setTitle("公共 DSH 连接设置")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        ConnectionConfig.setPublicDshUrl(et1.getText().toString().trim());
                        ConnectionConfig.setCodespaceName(et2.getText().toString().trim());
                        Util.toast("已保存");
                    }
                })
                .create());
    }

    private void openUrl(String url) {
        try {
            Uri uri = Uri.parse(url.trim());
            Intent i = new Intent(Intent.ACTION_VIEW, uri);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            Log.e(TAG, "打开地址失败", t);
            Util.toast("无法打开浏览器：" + t.getMessage());
        }
    }
}
