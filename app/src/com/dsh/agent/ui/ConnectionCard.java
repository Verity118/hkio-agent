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
import android.widget.TextView;

import com.dsh.agent.R;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;

/**
 * 设置页里的「连接服务器」卡片：
 * <ul>
 *   <li>连接我的码空间（GitHub Codespaces）——码空间由 devcontainer 安装并启动 DSH，确认后打开它的 WebUI；</li>
 *   <li>连接公共 DSH——同样的三重警告，提示可能看到别人的对话记录、存储有限，确认后打开 WebUI。</li>
 * </ul>
 * 两个地址都可在卡片里修改（默认值见 {@link ConnectionConfig}）。
 */
public final class ConnectionCard {

    private static final String TAG = "ConnectionCard";

    private final Context ctx;
    /** 当前正在显示的对话框；由 SettingsFragment 在离开页面时调用 {@link #dismiss()}。 */
    private AlertDialog currentDialog;

    /** 关闭当前对话框（Fragment 销毁/切页时调用，避免 WindowLeaked）。 */
    public void dismiss() {
        try {
            if (currentDialog != null) currentDialog.dismiss();
        } catch (Throwable ignored) {}
        currentDialog = null;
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
        title.setText("连接服务器");
        title.setTextSize(16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFF1A1C22);
        card.addView(title);

        TextView desc = new TextView(ctx);
        desc.setText("连接前会先弹出三重警告。服务器是你自己的 GitHub Codespaces，"
                + "里面的 DSH 由码空间的 devcontainer 安装并启动，确认后打开它的 WebUI；"
                + "公共 DSH 是共享实例，可能看到别人的对话记录。");
        desc.setTextSize(12);
        desc.setTextColor(0xFF5A5F6B);
        desc.setPadding(0, Util.dp(6), 0, Util.dp(10));
        card.addView(desc);

        // 码空间按钮
        Button btnCodespace = new Button(ctx);
        btnCodespace.setText("连接我的码空间（DSH WebUI）");
        btnCodespace.setTextSize(13);
        btnCodespace.setBackgroundResource(R.drawable.bg_button_primary);
        btnCodespace.setTextColor(Color.WHITE);
        btnCodespace.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                connectCodespace();
            }
        });
        card.addView(btnCodespace, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
        btnEdit.setText("修改 WebUI 地址");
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

    private void connectCodespace() {
        String url = ConnectionConfig.codespaceUrl();
        if (url == null || url.trim().isEmpty()) {
            Util.toast("请先在设置里填写码空间地址");
            editUrls();
            return;
        }
        // 三重警告：逐一确认
        tripleWarn(
                "存储空间有限",
                "你的码空间的存储空间很少（通常只有几 GB）。在码空间里下载、构建、保存文件都可能把空间用满，"
                        + "空间满后服务会无法启动或数据丢失。",
                "GitHub 访问很慢",
                "GitHub 的服务器在境外，国内直接访问常常很慢、连接不稳定，打开 CodeSpace 和下载文件可能需要等很久，"
                        + "甚至连接失败。",
                "确认连接码空间？",
                "点击「继续连接」后将用浏览器打开码空间里的 DSH WebUI（" + shorten(url) + "）。"
                        + "首次打开前请确认码空间已启动，DSH 可能还在安装中（通常需要一两分钟）。",
                new Runnable() {
                    public void run() {
                        openUrl(ConnectionConfig.codespaceUrl());
                    }
                });
    }

    private void connectPublicDsh() {
        String url = ConnectionConfig.publicDshUrl();
        if (url == null || url.trim().isEmpty()) {
            Util.toast("还没有公共 DSH 地址，请先修改地址");
            editUrls();
            return;
        }
        tripleWarn(
                "可能有别人的对话记录",
                "公共 DSH 是共享实例，其他人也在使用。里面可能包含别人的对话记录、文件和工作区，"
                        + "你看到的内容不一定属于你，也请勿删除或修改别人的东西。",
                "服务器存储空间有限",
                "公共 DSH 所在的服务器存储空间有限（共享资源），上传大文件或保存太多对话可能导致空间用满、"
                        + "服务不可用。",
                "确认连接公共 DSH？",
                "点击「继续连接」后将用浏览器打开公共 DSH 的 WebUI（" + shorten(url) + "）。",
                new Runnable() {
                    public void run() {
                        openUrl(ConnectionConfig.publicDshUrl());
                    }
                });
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
        lbl1.setText("码空间 DSH WebUI 地址");
        lbl1.setTextSize(12);
        lbl1.setTextColor(0xFFE7E9F0);
        box.addView(lbl1);
        final EditText et1 = new EditText(ctx);
        et1.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        et1.setText(ConnectionConfig.codespaceUrl());
        et1.setTextColor(0xFFE7E9F0);
        et1.setHintTextColor(0xFFA3A9B8);
        et1.setBackgroundResource(R.drawable.bg_input_dark);
        box.addView(et1);
        TextView lbl2 = new TextView(ctx);
        lbl2.setText("公共 DSH WebUI 地址");
        lbl2.setTextSize(12);
        lbl2.setTextColor(0xFFE7E9F0);
        lbl2.setPadding(0, Util.dp(10), 0, 0);
        box.addView(lbl2);
        final EditText et2 = new EditText(ctx);
        et2.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        et2.setHint("https://…");
        et2.setText(ConnectionConfig.publicDshUrl());
        et2.setTextColor(0xFFE7E9F0);
        et2.setHintTextColor(0xFFA3A9B8);
        et2.setBackgroundResource(R.drawable.bg_input_dark);
        box.addView(et2);

        show(new AlertDialog.Builder(ctx)
                .setTitle("连接地址")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        ConnectionConfig.setCodespaceUrl(et1.getText().toString().trim());
                        ConnectionConfig.setPublicDshUrl(et2.getText().toString().trim());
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

    private static String shorten(String s) {
        if (s == null) return "";
        s = s.trim();
        return s.length() > 48 ? s.substring(0, 45) + "…" : s;
    }
}
