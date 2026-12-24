package com.dsh.agent.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import com.dsh.agent.R;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.update.UpdateChecker;
import com.dsh.agent.update.BuiltinToken;
import com.dsh.agent.update.UpdateConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * 设置页里的「检查更新」卡片：手动检查更新、接受预发布版、下载镜像、GitHub 令牌（可多个）。
 * 纯代码构建 UI。
 */
public final class UpdateCard {

    private static final String TAG = "UpdateCard";

    private final Context ctx;

    private TextView tvVersion;
    private TextView tvMirror;
    private TextView tvTokens;
    private Switch swPrerelease;

    public UpdateCard(Context ctx) {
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
        title.setText("检查更新");
        title.setTextSize(16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFF1A1C22);
        card.addView(title);

        TextView desc = new TextView(ctx);
        desc.setText("每次打开应用会静默检查 GitHub 是否有新版本；只有发现更新才会弹窗。");
        desc.setTextSize(12);
        desc.setTextColor(0xFF5A5F6B);
        desc.setPadding(0, Util.dp(6), 0, Util.dp(10));
        card.addView(desc);

        // 当前版本
        tvVersion = new TextView(ctx);
        tvVersion.setTextSize(13);
        tvVersion.setTextColor(0xFF1A1C22);
        tvVersion.setPadding(0, 0, 0, Util.dp(8));
        card.addView(tvVersion);

        // 检查更新按钮
        Button btnCheck = new Button(ctx);
        btnCheck.setText("检查更新");
        btnCheck.setTextSize(13);
        btnCheck.setBackgroundResource(R.drawable.bg_button_primary);
        btnCheck.setTextColor(Color.WHITE);
        btnCheck.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                UpdateDialogs.manualCheck(ctx);
            }
        });
        card.addView(btnCheck, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 接受预发布版
        swPrerelease = new Switch(ctx);
        swPrerelease.setText("接受预发布版更新");
        swPrerelease.setTextSize(13);
        swPrerelease.setTextColor(0xFF1A1C22);
        swPrerelease.setPadding(0, Util.dp(10), 0, 0);
        swPrerelease.setChecked(UpdateConfig.acceptPrerelease());
        swPrerelease.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                UpdateConfig.setAcceptPrerelease(swPrerelease.isChecked());
            }
        });
        card.addView(swPrerelease);

        // 下载镜像
        LinearLayout rowMirror = new LinearLayout(ctx);
        rowMirror.setOrientation(LinearLayout.HORIZONTAL);
        rowMirror.setGravity(Gravity.CENTER_VERTICAL);
        rowMirror.setPadding(0, Util.dp(8), 0, 0);
        TextView lblMirror = new TextView(ctx);
        lblMirror.setText("下载镜像");
        lblMirror.setTextSize(13);
        lblMirror.setTextColor(0xFF1A1C22);
        rowMirror.addView(lblMirror);
        tvMirror = new TextView(ctx);
        tvMirror.setTextSize(12);
        tvMirror.setTypeface(Typeface.MONOSPACE);
        tvMirror.setTextColor(0xFF4F6BED);
        tvMirror.setSingleLine(true);
        tvMirror.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvMirror.setPadding(Util.dp(10), 0, Util.dp(10), 0);
        rowMirror.addView(tvMirror, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button btnMirror = new Button(ctx);
        btnMirror.setText("修改");
        btnMirror.setTextSize(12);
        btnMirror.setBackgroundResource(R.drawable.bg_button_outlined);
        btnMirror.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { editMirror(); }
        });
        rowMirror.addView(btnMirror);
        card.addView(rowMirror);

        // GitHub 令牌
        LinearLayout rowTokens = new LinearLayout(ctx);
        rowTokens.setOrientation(LinearLayout.HORIZONTAL);
        rowTokens.setGravity(Gravity.CENTER_VERTICAL);
        rowTokens.setPadding(0, Util.dp(8), 0, 0);
        TextView lblTokens = new TextView(ctx);
        lblTokens.setText("GitHub 令牌");
        lblTokens.setTextSize(13);
        lblTokens.setTextColor(0xFF1A1C22);
        rowTokens.addView(lblTokens, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tvTokens = new TextView(ctx);
        tvTokens.setTextSize(12);
        tvTokens.setTextColor(0xFF5A5F6B);
        rowTokens.addView(tvTokens);
        card.addView(rowTokens);

        Button btnTokens = new Button(ctx);
        btnTokens.setText("管理 GitHub 令牌");
        btnTokens.setTextSize(13);
        btnTokens.setBackgroundResource(R.drawable.bg_button_outlined);
        btnTokens.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { manageTokens(); }
        });
        card.addView(btnTokens, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(ctx);
        hint.setText("匿名调用 GitHub API 每小时 60 次；设置多个令牌后会轮换使用，每个令牌每小时 5000 次。"
                + "经典 PAT 和细粒度 PAT 都可以，只需要读公开仓库的权限。令牌加密保存在本机。\n"
                + "这个安装包内置了一个仅用于连接码空间的令牌（加密存放，不会显示）；"
                + "这里留空时会自动使用它，填了自己的令牌就优先用自己的。");
        hint.setTextSize(11);
        hint.setTextColor(0xFF5A5F6B);
        hint.setPadding(0, Util.dp(8), 0, 0);
        card.addView(hint);

        parent.addView(card);
        refreshInfo();
        return card;
    }

    public void refreshInfo() {
        if (tvVersion != null) {
            tvVersion.setText("当前版本：v" + UpdateChecker.currentVersionName());
        }
        if (tvMirror != null) {
            String m = UpdateConfig.mirror();
            tvMirror.setText((m == null || m.trim().isEmpty()) ? "直连 GitHub" : m);
        }
        if (tvTokens != null) {
            int n = UpdateConfig.tokenCount();
            boolean builtin = n <= 0 && BuiltinToken.available(ctx);
            tvTokens.setText(n > 0 ? ("已设置 " + n + " 个")
                    : (builtin ? "使用安装包内置令牌" : "未设置"));
        }
        if (swPrerelease != null) {
            swPrerelease.setChecked(UpdateConfig.acceptPrerelease());
        }
    }

    // ------------------------------------------------------------------ 镜像编辑

    private void editMirror() {
        final EditText et = new EditText(ctx);
        et.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        et.setText(UpdateConfig.mirror());
        et.setHint("https://cdn.gh-proxy.org/");
        et.setTextColor(0xFFE7E9F0);
        et.setHintTextColor(0xFFA3A9B8);
        et.setBackgroundResource(R.drawable.bg_input_dark);
        int pad = Util.dp(16);
        LinearLayout box = new LinearLayout(ctx);
        box.setPadding(pad, pad, pad, pad);
        box.addView(et);

        new AlertDialog.Builder(ctx)
                .setTitle("下载镜像")
                .setMessage("在原始 GitHub 下载地址前拼接这个前缀。留空表示直连 GitHub。")
                .setView(box)
                .setNegativeButton("取消", null)
                .setNeutralButton("恢复默认", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        UpdateConfig.setMirror(UpdateConfig.DEFAULT_MIRROR);
                        refreshInfo();
                    }
                })
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String v = et.getText().toString().trim();
                        if (v.length() > 0 && !v.startsWith("http://") && !v.startsWith("https://")) {
                            Util.toast("镜像地址需要以 http:// 或 https:// 开头");
                            return;
                        }
                        UpdateConfig.setMirror(v);
                        refreshInfo();
                        Util.toast("已保存");
                    }
                })
                .show();
    }

    // ------------------------------------------------------------------ 令牌管理

    private void manageTokens() {
        final List<String> tokens = UpdateConfig.tokens();
        final List<String> items = new ArrayList<String>();
        for (int i = 0; i < tokens.size(); i++) {
            items.add("令牌 " + (i + 1) + "：" + UpdateConfig.mask(tokens.get(i)));
        }
        items.add("＋ 添加令牌");
        if (!tokens.isEmpty()) items.add("清空全部令牌");

        new AlertDialog.Builder(ctx)
                .setTitle("GitHub 令牌")
                .setItems(items.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == tokens.size()) {
                            addTokenDialog();
                        } else if (!tokens.isEmpty() && which == tokens.size() + 1) {
                            confirmClearTokens();
                        } else {
                            tokenActionDialog(which);
                        }
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void addTokenDialog() {
        final EditText et = new EditText(ctx);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        et.setHint("ghp_… 或 github_pat_…");
        et.setTextColor(0xFFE7E9F0);
        et.setHintTextColor(0xFFA3A9B8);
        et.setBackgroundResource(R.drawable.bg_input_dark);
        int pad = Util.dp(16);
        LinearLayout box = new LinearLayout(ctx);
        box.setPadding(pad, pad, pad, pad);
        box.addView(et);

        new AlertDialog.Builder(ctx)
                .setTitle("添加 GitHub 令牌")
                .setMessage("支持经典 PAT（ghp_）和细粒度 PAT（github_pat_）。只需要能读公开仓库。")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("添加", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String v = et.getText().toString().trim();
                        if (v.length() == 0) {
                            Util.toast("令牌不能为空");
                            return;
                        }
                        UpdateConfig.addToken(v);
                        refreshInfo();
                        Util.toast("已添加");
                    }
                })
                .show();
    }

    private void tokenActionDialog(final int index) {
        String[] actions = { "删除这个令牌" };
        new AlertDialog.Builder(ctx)
                .setTitle("令牌 " + (index + 1))
                .setItems(actions, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        UpdateConfig.removeToken(index);
                        refreshInfo();
                        Util.toast("已删除");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmClearTokens() {
        new AlertDialog.Builder(ctx)
                .setTitle("清空全部令牌")
                .setMessage("确定删除所有 GitHub 令牌吗？删除后会回到匿名请求（每小时 60 次）。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        UpdateConfig.clearTokens();
                        refreshInfo();
                        Util.toast("已清空");
                    }
                })
                .show();
    }
}
