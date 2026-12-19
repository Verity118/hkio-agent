package com.dsh.agent.ui;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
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
import com.dsh.agent.gateway.GatewayConfig;
import com.dsh.agent.gateway.LocalGateway;
import com.dsh.agent.llm.ModelStore;

/**
 * 设置页里的「本地 OpenAI 兼容网关」卡片。
 * 代码构建 UI，避免依赖布局文件里没有的 id。
 */
public final class GatewayCard {

    private final Context ctx;
    private final GatewayConfig cfg;

    private TextView tvStatus;
    private TextView tvEndpoint;
    private TextView tvAnthropic;
    private TextView tvKey;
    private Switch swEnable;
    private Switch swLan;
    private EditText etPort;
    private Button btnSave;
    private Button btnCopy;

    public GatewayCard(Context ctx) {
        this.ctx = ctx;
        this.cfg = GatewayConfig.read();
    }

    /** 在 parent 里追加卡片，返回卡片根 View。 */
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

        // 标题
        TextView title = new TextView(ctx);
        title.setText("本地模型网关（多协议兼容）");
        title.setTextSize(16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFF1A1C22);
        card.addView(title);

        TextView desc = new TextView(ctx);
        desc.setText("开启后，其他软件可以把 Base URL 指向下面的地址，直接使用本应用的模型。"
                + "支持 OpenAI Chat、OpenAI Responses、Anthropic 和 Gemini 四种接口。");
        desc.setTextSize(12);
        desc.setTextColor(0xFF5A5F6B);
        desc.setPadding(0, Util.dp(6), 0, Util.dp(10));
        card.addView(desc);

        // 状态
        tvStatus = new TextView(ctx);
        tvStatus.setTextSize(13);
        tvStatus.setPadding(Util.dp(10), Util.dp(6), Util.dp(10), Util.dp(6));
        tvStatus.setBackgroundResource(R.drawable.bg_pill);
        card.addView(tvStatus);

        // 地址
        tvEndpoint = new TextView(ctx);
        tvEndpoint.setTextSize(12);
        tvEndpoint.setTypeface(Typeface.MONOSPACE);
        tvEndpoint.setTextColor(0xFF4F6BED);
        tvEndpoint.setTextIsSelectable(true);
        tvEndpoint.setPadding(0, Util.dp(8), 0, Util.dp(4));
        card.addView(tvEndpoint);

        // Anthropic 地址
        tvAnthropic = new TextView(ctx);
        tvAnthropic.setTextSize(12);
        tvAnthropic.setTypeface(Typeface.MONOSPACE);
        tvAnthropic.setTextColor(0xFF4F6BED);
        tvAnthropic.setTextIsSelectable(true);
        tvAnthropic.setPadding(0, 0, 0, Util.dp(4));
        card.addView(tvAnthropic);

        // Key
        tvKey = new TextView(ctx);
        tvKey.setTextSize(12);
        tvKey.setTypeface(Typeface.MONOSPACE);
        tvKey.setTextColor(0xFF5A5F6B);
        tvKey.setTextIsSelectable(true);
        card.addView(tvKey);

        // 开关行
        LinearLayout row1 = new LinearLayout(ctx);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        row1.setPadding(0, Util.dp(10), 0, 0);

        swEnable = new Switch(ctx);
        swEnable.setText("启用网关");
        swEnable.setTextSize(13);
        swEnable.setTextColor(0xFF1A1C22);
        row1.addView(swEnable, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        swLan = new Switch(ctx);
        swLan.setText("允许局域网");
        swLan.setTextSize(13);
        swLan.setTextColor(0xFF1A1C22);
        row1.addView(swLan);
        card.addView(row1);

        // 端口
        LinearLayout row2 = new LinearLayout(ctx);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        row2.setPadding(0, Util.dp(10), 0, 0);

        TextView lblPort = new TextView(ctx);
        lblPort.setText("端口");
        lblPort.setTextSize(13);
        lblPort.setTextColor(0xFF1A1C22);
        row2.addView(lblPort);

        etPort = new EditText(ctx);
        etPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        etPort.setTextSize(14);
        etPort.setBackgroundResource(R.drawable.bg_input);
        etPort.setPadding(Util.dp(10), Util.dp(4), Util.dp(10), Util.dp(4));
        LinearLayout.LayoutParams portLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        portLp.leftMargin = Util.dp(10);
        row2.addView(etPort, portLp);

        btnSave = new Button(ctx);
        btnSave.setText("保存并启动");
        btnSave.setTextSize(13);
        btnSave.setBackgroundResource(R.drawable.bg_button_primary);
        btnSave.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        saveLp.leftMargin = Util.dp(8);
        row2.addView(btnSave, saveLp);
        card.addView(row2);

        // 复制按钮行
        btnCopy = new Button(ctx);
        btnCopy.setText("复制连接信息");
        btnCopy.setTextSize(13);
        btnCopy.setBackgroundResource(R.drawable.bg_button_outlined);
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        copyLp.topMargin = Util.dp(10);
        card.addView(btnCopy, copyLp);

        parent.addView(card);

        // ---- 初始化 ----
        swEnable.setChecked(cfg.enabled);
        swLan.setChecked(cfg.allowLan);
        etPort.setText(String.valueOf(cfg.port));
        if (cfg.apiKey == null || cfg.apiKey.isEmpty()) cfg.ensureKey();

        swEnable.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                applyAndRestart();
            }
        });
        swLan.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                applyAndRestart();
            }
        });
        btnSave.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                applyAndRestart();
                Util.toast("已保存");
            }
        });
        btnCopy.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                copyInfo();
            }
        });

        refreshInfo();
        if (cfg.enabled && !LocalGateway.isRunning()) {
            startGateway();
        }
        return card;
    }

    private void applyAndRestart() {
        int port = cfg.port;
        try {
            port = Integer.parseInt(etPort.getText().toString().trim());
        } catch (Throwable ignored) {}
        if (port < GatewayConfig.MIN_PORT || port > GatewayConfig.MAX_PORT) {
            Util.toast("端口需在 " + GatewayConfig.MIN_PORT + "–" + GatewayConfig.MAX_PORT + " 之间");
            etPort.setText(String.valueOf(cfg.port));
            return;
        }
        cfg.port = port;
        cfg.allowLan = swLan.isChecked();
        cfg.enabled = swEnable.isChecked();
        cfg.save();

        if (cfg.enabled) {
            startGateway();
        } else {
            LocalGateway.stop();
            refreshInfo();
        }
    }

    private void startGateway() {
        LocalGateway.stop();
        LocalGateway.start(cfg, new LocalGateway.StateCb() {
            public void onState(final boolean running, final int port, final String err) {
                Util.ui(new Runnable() {
                    public void run() {
                        refreshInfo();
                        if (!running && err != null && !err.isEmpty()) {
                            new AlertDialog.Builder(ctx)
                                    .setTitle("网关启动失败")
                                    .setMessage(err)
                                    .setPositiveButton("知道了", null)
                                    .show();
                        }
                    }
                });
            }
        });
        refreshInfo();
    }

    public void refreshInfo() {
        if (tvStatus == null) return;
        boolean running = LocalGateway.isRunning();
        if (running) {
            tvStatus.setText("● 运行中 · 端口 " + LocalGateway.port()
                    + " · 请求 " + LocalGateway.requestCount());
            tvStatus.setTextColor(Color.WHITE);
            tvStatus.setBackgroundResource(R.drawable.bg_pill_success);
        } else {
            String err = LocalGateway.lastError();
            tvStatus.setText(err != null && !err.isEmpty() ? "○ 已停止（" + err + "）" : "○ 已停止");
            tvStatus.setTextColor(0xFF5A5F6B);
            tvStatus.setBackgroundResource(R.drawable.bg_pill);
        }
        String host = cfg.allowLan ? localIp() : "127.0.0.1";
        tvEndpoint.setText("OpenAI Base URL: http://" + host + ":" + cfg.port + "/v1"
                + "\nResponses 路径: /v1/responses");
        tvAnthropic.setText("Anthropic Base URL: http://" + host + ":" + cfg.port
                + "（也可写 /v1/anthropic）\nGemini Base URL: http://" + host + ":" + cfg.port
                + "/v1beta");
        tvKey.setText("API Key: " + (cfg.requireKey ? cfg.apiKey : "（未启用校验）"));
        if (swEnable != null && swEnable.isChecked() != running) {
            // 状态与开关不一致时以实际状态为准显示
        }
    }

    private String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as != null && as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a == null || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip != null && ip.indexOf(':') < 0 && !ip.startsWith("169.254")) {
                        return ip;
                    }
                }
            }
        } catch (Throwable t) {
            Log.d("GatewayCard", "localIp failed: " + t);
        }
        return "127.0.0.1";
    }

    private void copyInfo() {
        String host = cfg.allowLan ? localIp() : "127.0.0.1";
        String text = "OpenAI Base URL: http://" + host + ":" + cfg.port + "/v1\n"
                + "Anthropic Base URL: http://" + host + ":" + cfg.port + "\n"
                + "（Anthropic 路径也接受 /v1/anthropic 前缀）\n"
                + "Responses 路径: http://" + host + ":" + cfg.port + "/v1/responses\n"
                + "Gemini Base URL: http://" + host + ":" + cfg.port + "/v1beta\n"
                + "（Gemini 的 Key 可用 x-goog-api-key 头或 ?key= 参数）\n"
                + "API Key: " + (cfg.requireKey ? cfg.apiKey : "（未启用校验）") + "\n"
                + "模型名: " + defaultModelName()
                + "\n（也可用别名 hkio-agent 指向当前默认模型）";
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("gateway", text));
            Util.toast("已复制连接信息");
        } catch (Throwable t) {
            Util.toast("复制失败");
        }
    }

    private String defaultModelName() {
        try {
            com.dsh.agent.llm.ModelConfig m = ModelStore.active();
            if (m != null && m.model != null && !m.model.isEmpty()) return m.model;
        } catch (Throwable ignored) {}
        return "gpt-4o-mini";
    }
}
