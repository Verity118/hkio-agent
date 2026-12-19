package com.dsh.agent.ui;

import android.app.Fragment;
import android.content.res.Resources;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.Spannable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.dsh.agent.R;
import com.dsh.agent.commander.CommandAssistant;
import com.dsh.agent.commander.CommandHistory;
import com.dsh.agent.commander.CommandSafety;
import com.dsh.agent.core.EventBus;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.llm.ModelConfig;
import com.dsh.agent.llm.ModelStore;
import com.dsh.agent.shizuku.Shell;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 命令页：shell 输入 + 危险预检 + 流式终端输出 + AI 点评 / 提问。
 *
 * <p>三条数据通道：</p>
 * <ul>
 *   <li>命令自身输出：{@link CommandAssistant} 经 {@link EventBus#CMD_OUTPUT} 推过来，
 *       payload 兼容 String 行与 {@code {phase,line,isErr,code}} 的 Map 两种形态。</li>
 *   <li>模型点评 / 回答：{@link CommandAssistant.Cb} 流式回调，写进 {@code list_review}
 *       里的「AI 点评」气泡。</li>
 *   <li>安全预检：{@link CommandSafety#check(String)}，纯函数，输入时实时刷新提示条。</li>
 * </ul>
 *
 * <p>危险命令二次确认：识别到 DANGER 后按钮文案改成「仍要执行」，第一次点击只置
 * {@code pendingDanger} 并提示，第二次点击才真正下发；命令文本一改就作废。</p>
 *
 * <p>注意：布局里 {@code btn_exec} 是 Button，而 {@code btn_clear / btn_copy /
 * btn_stop_cmd} 是 TextView（描边按钮样式），{@code btn_ask} 是 ImageButton，
 * 这里按实际类型取控件，不做跨类型强转。</p>
 */
public class CommandFragment extends Fragment {

    private static final String TAG = "CommandFragment";

    private static final String KEY_OUTPUT = "cmd_out_text";
    private static final String KEY_CMD = "cmd_input_text";

    /** 终端保留的字符上限，超了从头裁。 */
    private static final int KEEP_CHARS = 120000;

    /** AI 点评区最多保留的气泡数。 */
    private static final int MAX_BUBBLES = 60;

    /** 快捷命令：点一下填进输入框。 */
    private static final String[] QUICK_COMMANDS = {
            "id",
            "pm list packages",
            "dumpsys battery",
            "ip addr",
            "df -h",
            "getprop ro.build.version.release",
            "top -n 1 | head -20"
    };

    // ------------------------------------------------------------------ 视图

    private EditText etCmd;
    private Button btnExec;
    private TextView tvRisk;
    private TextView tvOutput;
    private ScrollView svOutput;
    private LinearLayout listReview;
    private ScrollView svReview;
    private EditText etAsk;
    private View btnAsk;
    private TextView btnClear;
    private TextView btnCopy;
    private TextView btnStop;

    private final List<TextView> chips = new ArrayList<TextView>();

    // ------------------------------------------------------------------ 状态

    /** 终端文本：tv_output 的 Editable，append 即刷新显示。 */
    private Editable out;

    /** 当前正在流式写入的 AI 气泡正文；没有则为 null。 */
    private TextView aiText;
    private final StringBuilder aiBuf = new StringBuilder();

    /** 危险命令是否已确认过一次（true = 下一次点击真执行）。 */
    private boolean pendingDanger;

    /** 最近一条命令历史的 id，用于回填退出码。 */
    private String lastHistoryId;

    /** 当前高亮的快捷 chip 下标。 */
    private int selectedChip = -1;

    /** 命令行输出流监听器。 */
    private final EventBus.Listener busListener = new EventBus.Listener() {
        @Override
        public void onEvent(String type, Object payload) {
            if (!EventBus.CMD_OUTPUT.equals(type)) return;
            handleCmdOutput(payload);
        }
    };

    public CommandFragment() {
    }

    // ------------------------------------------------------------------ 生命周期

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup parent, Bundle savedInstanceState) {
        try {
            View root = inflater.inflate(R.layout.fragment_command, parent, false);
            bind(root);
            applyStaticTexts(root);
            applyTerminalStyle();

            // 终端缓冲：用 Editable 直接写，避免每行都整段 setText
            if (tvOutput != null) {
                tvOutput.setText("", TextView.BufferType.EDITABLE);
                Editable e = tvOutput.getEditableText();
                out = e;
            }

            if (savedInstanceState != null) {
                String savedOut = savedInstanceState.getString(KEY_OUTPUT);
                if (savedOut != null && savedOut.length() > 0 && out != null) {
                    out.append(savedOut);
                    trimOutput();
                }
                String savedCmd = savedInstanceState.getString(KEY_CMD);
                if (savedCmd != null && etCmd != null) etCmd.setText(savedCmd);
            }

            buildQuickChips(root);
            wire();
            refreshRisk();
            scrollTerminalToEnd();
            return root;
        } catch (Throwable t) {
            Log.e(TAG, "onCreateView failed", t);
            return PageError.create(getActivity(), "命令", t);
        }
    }

    @Override
    public void onDestroyView() {
        EventBus.unregister(busListener);
        aiText = null;
        aiBuf.setLength(0);
        chips.clear();
        super.onDestroyView();
    }

    @Override
    public void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (tvOutput != null && tvOutput.getText() != null) {
            outState.putString(KEY_OUTPUT, tvOutput.getText().toString());
        }
        if (etCmd != null) outState.putString(KEY_CMD, etCmd.getText().toString());
    }

    /** 按布局里控件的真实类型绑定。 */
    private void bind(View root) {
        etCmd = (EditText) root.findViewById(R.id.et_cmd);
        btnExec = (Button) root.findViewById(R.id.btn_exec);
        tvRisk = (TextView) root.findViewById(R.id.tv_risk);
        tvOutput = (TextView) root.findViewById(R.id.tv_output);
        svOutput = (ScrollView) root.findViewById(R.id.sv_output);
        listReview = (LinearLayout) root.findViewById(R.id.list_review);
        etAsk = (EditText) root.findViewById(R.id.et_ask);

        // btn_ask 在布局里是 ImageButton；btn_clear / btn_copy / btn_stop_cmd 是 TextView
        btnAsk = root.findViewById(R.id.btn_ask);
        btnClear = valueTextView(root.findViewById(R.id.btn_clear));
        btnCopy = valueTextView(root.findViewById(R.id.btn_copy));
        btnStop = valueTextView(root.findViewById(R.id.btn_stop_cmd));

        View v = root.findViewById(R.id.sv_review);
        svReview = (v instanceof ScrollView) ? (ScrollView) v : null;
    }

    /** TextView / Button 共用一个引用；万一布局换成 Button 也能用。 */
    private static TextView valueTextView(View v) {
        return (v instanceof TextView) ? (TextView) v : null;
    }

    // ------------------------------------------------------------------ 文案 / 样式

    /** 布局里按钮、标题基本没字，中文文案统一写在 Java 里。 */
    private void applyStaticTexts(View root) {
        if (btnExec != null) btnExec.setText("执行");
        if (btnClear != null) btnClear.setText("清空");
        if (btnCopy != null) btnCopy.setText("复制");
        if (btnStop != null) btnStop.setText("停止");

        if (etCmd != null) {
            etCmd.setHint("输入 shell 命令，例如 pm list packages");
            etCmd.setTypeface(Typeface.MONOSPACE);
        }
        if (etAsk != null) etAsk.setHint("问问 AI：这段输出什么意思？");
        if (btnAsk != null) btnAsk.setContentDescription("发送提问");

        View v = root.findViewById(R.id.tv_output_title);
        if (v instanceof TextView) ((TextView) v).setText("终端输出");
        v = root.findViewById(R.id.tv_review_title);
        if (v instanceof TextView) ((TextView) v).setText("AI 点评");
    }

    /** 终端：等宽字体 + 深色底 + log_fg 正文色（重点行用 code_fg 高亮）。 */
    private void applyTerminalStyle() {
        if (tvOutput == null) return;
        tvOutput.setTypeface(Typeface.MONOSPACE);
        int fg = color(R.color.log_fg, 0xFFD6DAE6);
        if (fg != 0) tvOutput.setTextColor(fg);
        if (svOutput != null) {
            try {
                svOutput.setBackgroundResource(R.drawable.bg_log_terminal);
            } catch (Throwable t) {
                Log.e(TAG, "终端背景设置失败", t);
            }
        }
    }

    // ------------------------------------------------------------------ 事件接线

    private void wire() {
        if (btnExec != null) {
            btnExec.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onExecClicked();
                }
            });
        }

        if (etCmd != null) {
            etCmd.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int st, int c, int a) {
                }

                @Override
                public void onTextChanged(CharSequence s, int st, int b, int c) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    // 命令一改，先前的「危险已确认」作废
                    pendingDanger = false;
                    refreshRisk();
                }
            });
        }

        if (btnAsk != null) {
            btnAsk.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onAskClicked();
                }
            });
        }

        if (etAsk != null) {
            etAsk.setOnEditorActionListener(new TextView.OnEditorActionListener() {
                @Override
                public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                    onAskClicked();
                    return true;
                }
            });
        }

        if (btnClear != null) {
            btnClear.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    clearOutput();
                }
            });
        }

        if (btnCopy != null) {
            btnCopy.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    copyOutput();
                }
            });
        }

        if (btnStop != null) {
            btnStop.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    stopEverything();
                }
            });
        }

        EventBus.register(busListener);
    }

    // ------------------------------------------------------------------ 快捷命令

    /** 在工具行上方插一条横向「快捷命令」chip 行。 */
    private void buildQuickChips(View root) {
        if (!(root instanceof LinearLayout)) return;
        LinearLayout box = (LinearLayout) root;

        LinearLayout wrap = new LinearLayout(getActivity());
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wrapLp.topMargin = dimen(R.dimen.space_s, 8);
        wrap.setLayoutParams(wrapLp);

        TextView label = new TextView(getActivity());
        label.setText("快捷命令");
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(R.dimen.text_caption, 12));
        label.setTextColor(color(R.color.on_surface_variant, 0xFF5A5F6B));
        label.setIncludeFontPadding(false);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        labelLp.bottomMargin = dimen(R.dimen.space_xs, 4);
        label.setLayoutParams(labelLp);
        wrap.addView(label);

        HorizontalScrollView hs = new HorizontalScrollView(getActivity());
        hs.setHorizontalScrollBarEnabled(false);
        hs.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(getActivity());
        row.setOrientation(LinearLayout.HORIZONTAL);
        hs.addView(row);
        wrap.addView(hs);

        int hPad = dimen(R.dimen.space_12, 12);
        int chipH = dimen(R.dimen.chip_height, 34);
        for (int i = 0; i < QUICK_COMMANDS.length; i++) {
            final String cmd = QUICK_COMMANDS[i];
            final int index = i;

            TextView chip = new TextView(getActivity());
            chip.setText(cmd);
            chip.setSingleLine(true);
            chip.setGravity(Gravity.CENTER);
            chip.setTypeface(Typeface.MONOSPACE);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(R.dimen.text_caption, 12));
            chip.setPadding(hPad, 0, hPad, 0);
            chip.setBackgroundResource(R.drawable.bg_chip_normal);
            chip.setTextColor(color(R.color.on_surface_variant, 0xFF5A5F6B));

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, chipH);
            lp.rightMargin = dimen(R.dimen.space_s, 8);
            chip.setLayoutParams(lp);

            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectChip(index);
                    if (etCmd == null) return;
                    etCmd.setText(cmd);
                    etCmd.setSelection(etCmd.getText().length());
                }
            });

            chips.add(chip);
            row.addView(chip);
        }

        // 插在工具行（最后一个子 View）之前
        int index = Math.max(0, box.getChildCount() - 1);
        box.addView(wrap, index);
    }

    private void selectChip(int index) {
        selectedChip = index;
        for (int i = 0; i < chips.size(); i++) {
            TextView c = chips.get(i);
            boolean sel = i == index;
            c.setBackgroundResource(sel
                    ? R.drawable.bg_chip_selected : R.drawable.bg_chip_normal);
            c.setTextColor(sel
                    ? color(R.color.primary, 0xFF4F6BED)
                    : color(R.color.on_surface_variant, 0xFF5A5F6B));
        }
    }

    // ------------------------------------------------------------------ 风险预检

    /** 按当前输入刷新提示条与执行按钮文案 / 配色。 */
    private void refreshRisk() {
        if (etCmd == null) return;
        String cmd = etCmd.getText().toString().trim();
        CommandSafety.Risk risk = CommandSafety.check(cmd);
        renderRisk(risk);

        if (btnExec != null) {
            if (risk != null && risk.isDanger()) {
                btnExec.setText("仍要执行");
                try {
                    btnExec.setBackgroundResource(R.drawable.bg_button_danger);
                } catch (Throwable ignored) {
                }
                btnExec.setTextColor(color(R.color.on_danger, 0xFFFFFFFF));
            } else {
                btnExec.setText("执行");
                try {
                    btnExec.setBackgroundResource(R.drawable.bg_button_primary);
                } catch (Throwable ignored) {
                }
                btnExec.setTextColor(color(R.color.on_primary, 0xFFFFFFFF));
            }
        }
    }

    private void renderRisk(CommandSafety.Risk risk) {
        if (tvRisk == null) return;
        if (risk == null || risk.isSafe()) {
            tvRisk.setVisibility(View.GONE);
            tvRisk.setText("");
            return;
        }

        String reason = risk.reason == null ? "" : risk.reason.trim();
        String cmd = etCmd == null ? "" : etCmd.getText().toString().trim();
        String safer = CommandSafety.suggestSafe(cmd);

        if (risk.isDanger()) {
            StringBuilder sb = new StringBuilder("危险");
            if (reason.length() > 0) sb.append("：").append(reason);
            sb.append(pendingDanger
                    ? "\n再点一次「仍要执行」立即运行"
                    : "\n首次点击需二次确认");
            if (!TextUtils.isEmpty(safer)) sb.append("\n建议改成：").append(safer);
            tvRisk.setText(sb.toString());
            tvRisk.setTextColor(color(R.color.danger, 0xFFDC2626));
            try {
                tvRisk.setBackgroundResource(R.drawable.bg_pill_danger);
            } catch (Throwable ignored) {
            }
        } else {
            String msg = reason.length() > 0 ? ("注意：" + reason) : "注意：这条命令有副作用";
            if (!TextUtils.isEmpty(safer)) msg += "\n建议改成：" + safer;
            tvRisk.setText(msg);
            tvRisk.setTextColor(color(R.color.warning, 0xFFD97706));
            try {
                tvRisk.setBackgroundResource(R.drawable.bg_pill_warning);
            } catch (Throwable ignored) {
            }
        }
        tvRisk.setVisibility(View.VISIBLE);
    }

    // ------------------------------------------------------------------ 执行

    /** 危险命令第一次点击只做二次确认，第二次才真正下发。 */
    private void onExecClicked() {
        if (etCmd == null) return;
        String cmd = etCmd.getText().toString().trim();
        if (cmd.length() == 0) {
            Util.toast("先输入要执行的命令");
            return;
        }

        CommandSafety.Risk risk = CommandSafety.check(cmd);
        if (risk != null && risk.isDanger() && !pendingDanger) {
            pendingDanger = true;
            renderRisk(risk);
            Util.toast("危险命令：再点一次「仍要执行」才会运行");
            return;
        }

        if (risk != null && risk.isDanger()) {
            Log.d(TAG, "危险命令已二次确认：" + Util.ellipsize(cmd, 80));
        }
        pendingDanger = false;
        runCommand(cmd);
    }

    private void runCommand(final String cmd) {
        // 1) 命令历史
        try {
            CommandHistory.Entry e = CommandHistory.add(cmd);
            lastHistoryId = e == null ? null : e.id;
        } catch (Throwable t) {
            Log.e(TAG, "CommandHistory.add 失败", t);
        }

        // 2) 终端回显
        appendLine("$ " + cmd, color(R.color.code_fg, 0xFF7CE38B));

        // 3) 执行 + 点评（命令输出走 EventBus，模型输出走 Cb）
        ModelConfig model = activeModel();
        startAiBubble("AI 点评");

        try {
            CommandAssistant.runAndReview(cmd, model, new CommandAssistant.Cb() {
                @Override
                public void onChunk(String text) {
                    appendAiChunk(text);
                }

                @Override
                public void onDone(String full) {
                    finishAiBubble(full);
                }

                @Override
                public void onError(Throwable t) {
                    failAiBubble(t);
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "runAndReview 派发失败", t);
            failAiBubble(t);
            appendLine("[错误] " + describe(t), color(R.color.danger, 0xFFDC2626));
        }
    }

    private void onAskClicked() {
        if (etAsk == null) return;
        final String q = etAsk.getText().toString().trim();
        if (q.length() == 0) {
            Util.toast("先写一个问题");
            return;
        }
        String attached = (tvOutput == null || tvOutput.getText() == null)
                ? "" : tvOutput.getText().toString();

        addUserBubble("我", q);
        startAiBubble("AI 回答");

        try {
            CommandAssistant.ask(q, attached, activeModel(), new CommandAssistant.Cb() {
                @Override
                public void onChunk(String text) {
                    appendAiChunk(text);
                }

                @Override
                public void onDone(String full) {
                    finishAiBubble(full);
                }

                @Override
                public void onError(Throwable t) {
                    failAiBubble(t);
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "ask 派发失败", t);
            failAiBubble(t);
        }
        etAsk.setText("");
    }

    /** 当前激活模型；取不到时回落到 active()（命令仍能跑，只是没有点评）。 */
    private ModelConfig activeModel() {
        try {
            ModelConfig c = ModelStore.get(ModelStore.activeId());
            if (c != null) return c;
        } catch (Throwable t) {
            Log.e(TAG, "ModelStore.get(active) 失败", t);
        }
        try {
            return ModelStore.active();
        } catch (Throwable t) {
            Log.e(TAG, "ModelStore.active 失败", t);
            return null;
        }
    }

    // ------------------------------------------------------------------ 终端输出

    /** 兼容 String 行与 {phase,line,isErr,code} 的 Map 两种 payload。 */
    private void handleCmdOutput(Object payload) {
        if (payload == null) return;

        if (payload instanceof String) {
            String line = (String) payload;
            if (line.length() > 0) appendLine(line, color(R.color.log_fg, 0xFFD6DAE6));
            return;
        }
        if (!(payload instanceof Map)) return;

        Map<?, ?> m = (Map<?, ?>) payload;
        String phase = str(m.get("phase"));

        if ("line".equals(phase)) {
            String line = str(m.get("line"));
            if (line.length() == 0) return;
            appendLine(line, boolValue(m.get("isErr"))
                    ? color(R.color.danger, 0xFFDC2626)
                    : color(R.color.log_fg, 0xFFD6DAE6));
            return;
        }

        if ("done".equals(phase)) {
            int code = intValue(m.get("code"), -1);
            if (lastHistoryId != null) {
                try {
                    CommandHistory.setExitCode(lastHistoryId, code);
                } catch (Throwable t) {
                    Log.e(TAG, "setExitCode 失败", t);
                }
                lastHistoryId = null;
            }
            if (code > 0) {
                appendLine("[退出码 " + code + "]", color(R.color.warning, 0xFFD97706));
            } else if (code < 0) {
                appendLine("[命令被终止或未拿到退出码]", color(R.color.warning, 0xFFD97706));
            }
            return;
        }

        if ("error".equals(phase)) {
            String msg = str(m.get("line"));
            appendLine("[错误] " + (msg.length() == 0 ? "执行失败" : msg),
                    color(R.color.danger, 0xFFDC2626));
            return;
        }

        // "start"：命令回显本页已经做过，忽略
    }

    /** 追加一行（带颜色 span）、控制总量、滚到底。 */
    private void appendLine(String line, int textColor) {
        Editable buffer = currentOut();
        if (buffer == null) return;

        if (buffer.length() > 0) buffer.append('\n');
        int start = buffer.length();
        buffer.append(line == null ? "" : line);
        int end = buffer.length();

        try {
            buffer.setSpan(new ForegroundColorSpan(textColor), start, end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        } catch (Throwable t) {
            Log.e(TAG, "设置颜色 span 失败", t);
        }

        trimOutput();
        scrollTerminalToEnd();
    }

    /** 终端缓冲：优先用 tv_output 的 Editable；视图还没建好时返回 null。 */
    private Editable currentOut() {
        if (out != null && out == tvOutput.getEditableText()) return out;
        if (tvOutput != null) {
            try {
                out = tvOutput.getEditableText();
                return out;
            } catch (Throwable t) {
                Log.e(TAG, "取终端缓冲失败", t);
            }
        }
        return out;
    }

    /** 只保留最近 KEEP_CHARS 个字符，避免 dumpsys / logcat 把内存吃光。 */
    private void trimOutput() {
        if (out == null) return;
        if (out.length() <= KEEP_CHARS) return;
        try {
            out.delete(0, out.length() - KEEP_CHARS);
        } catch (Throwable t) {
            Log.e(TAG, "裁剪终端输出失败", t);
        }
    }

    private void scrollTerminalToEnd() {
        if (svOutput == null) return;
        svOutput.post(new Runnable() {
            @Override
            public void run() {
                try {
                    svOutput.fullScroll(View.FOCUS_DOWN);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void clearOutput() {
        if (out != null) {
            try {
                out.clear();
            } catch (Throwable t) {
                Log.e(TAG, "清空输出失败", t);
            }
        }
        if (listReview != null) listReview.removeAllViews();
        aiText = null;
        aiBuf.setLength(0);
        pendingDanger = false;
        refreshRisk();
        Util.toast("输出已清空");
    }

    private void copyOutput() {
        if (tvOutput == null) return;
        String text = tvOutput.getText() == null ? "" : tvOutput.getText().toString();
        if (text.trim().length() == 0) {
            Util.toast("还没有输出可复制");
            return;
        }
        Util.copyToClipboard(text);
        Util.toast("已复制输出（" + text.length() + " 字符）");
    }

    /** 停止：先掐 shell，再取消可能在跑的模型请求。 */
    private void stopEverything() {
        try {
            Shell.cancelAll();
        } catch (Throwable t) {
            Log.e(TAG, "Shell.cancelAll 失败", t);
        }
        try {
            CommandAssistant.cancel();
        } catch (Throwable t) {
            Log.e(TAG, "CommandAssistant.cancel 失败", t);
        }
        appendLine("[已停止]", color(R.color.warning, 0xFFD97706));
        Util.toast("已停止执行");
    }

    // ------------------------------------------------------------------ AI 气泡

    /** 开一个新的空 AI 气泡，后续 chunk 往里追加。 */
    private void startAiBubble(String role) {
        aiBuf.setLength(0);
        View bubble = addBubble(role, "", false);
        aiText = (bubble == null) ? null : (TextView) bubble.findViewById(R.id.tv_text);
        if (aiText != null) {
            aiText.setText("…");
            aiText.setTextColor(color(R.color.on_surface, 0xFF1A1C22));
        }
    }

    private void appendAiChunk(String chunk) {
        if (chunk == null || chunk.length() == 0) return;
        aiBuf.append(chunk);
        if (aiText != null) aiText.setText(aiBuf.toString());
        scrollReviewToEnd();
    }

    /** 结束：以完整回答覆盖一次，避免丢 chunk。 */
    private void finishAiBubble(String full) {
        if (aiText != null) {
            if (full != null && full.length() > 0) {
                aiText.setText(full);
            } else if (aiBuf.length() == 0) {
                aiText.setText("（模型没有返回内容）");
            }
        }
        scrollReviewToEnd();
        aiText = null;
        aiBuf.setLength(0);
    }

    private void failAiBubble(Throwable t) {
        String msg = "出错：" + describe(t);
        if (aiText != null) {
            aiText.setText(msg);
            aiText.setTextColor(color(R.color.danger, 0xFFDC2626));
        } else {
            View bubble = addBubble("AI 点评", msg, false);
            if (bubble != null) {
                TextView tv = (TextView) bubble.findViewById(R.id.tv_text);
                if (tv != null) tv.setTextColor(color(R.color.danger, 0xFFDC2626));
            }
        }
        scrollReviewToEnd();
        appendLine("[AI] " + msg, color(R.color.danger, 0xFFDC2626));
        Util.toast(msg);
        aiText = null;
        aiBuf.setLength(0);
    }

    private void addUserBubble(String role, String text) {
        addBubble(role, text, true);
    }

    /** 往 list_review 里加一个气泡（超过上限先删最老的）。 */
    private View addBubble(String role, String text, boolean isUser) {
        if (listReview == null || getActivity() == null) return null;
        View v;
        try {
            v = BubbleView.create(listReview, role, text, isUser);
        } catch (Throwable t) {
            Log.e(TAG, "BubbleView.create 失败", t);
            return null;
        }
        if (v == null) return null;

        while (listReview.getChildCount() >= MAX_BUBBLES) {
            listReview.removeViewAt(0);
        }
        listReview.addView(v);
        scrollReviewToEnd();
        return v;
    }

    private void scrollReviewToEnd() {
        if (svReview == null) return;
        svReview.post(new Runnable() {
            @Override
            public void run() {
                try {
                    svReview.fullScroll(View.FOCUS_DOWN);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    // ------------------------------------------------------------------ 小工具

    private static String describe(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m != null && m.trim().length() > 0) return m;
        return t.getClass().getSimpleName();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static boolean boolValue(Object o) {
        if (o instanceof Boolean) return ((Boolean) o).booleanValue();
        return o != null && "true".equalsIgnoreCase(String.valueOf(o));
    }

    private static int intValue(Object o, int def) {
        if (o instanceof Number) return ((Number) o).intValue();
        if (o != null) {
            try {
                return Integer.parseInt(String.valueOf(o).trim());
            } catch (Throwable ignored) {
            }
        }
        return def;
    }

    private int color(int resId) {
        return color(resId, 0);
    }

    /** 取颜色，失败时回落到 fallback，不让缺色把页面搞崩。 */
    private int color(int resId, int fallback) {
        try {
            Resources res = getResources();
            if (Build.VERSION.SDK_INT >= 23 && getActivity() != null) {
                return res.getColor(resId, getActivity().getTheme());
            }
            return res.getColor(resId);
        } catch (Throwable t) {
            return fallback;
        }
    }

    private int dimen(int resId, int fallback) {
        try {
            return getResources().getDimensionPixelSize(resId);
        } catch (Throwable t) {
            return fallback;
        }
    }
}
