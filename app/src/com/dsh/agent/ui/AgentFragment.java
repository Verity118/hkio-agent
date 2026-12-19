package com.dsh.agent.ui;

import android.app.Fragment;
import android.content.Context;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import com.dsh.agent.R;
import com.dsh.agent.automation.Action;
import com.dsh.agent.automation.AgentEngine;
import com.dsh.agent.core.EventBus;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.llm.Message;
import com.dsh.agent.llm.ModelConfig;
import com.dsh.agent.llm.ModelStore;

import java.util.ArrayList;
import java.util.List;

/**
 * Agent 任务页：选模型 → 写任务 → 跑 GUI Agent，右侧时间线实时显示每一步。
 *
 * <p>引擎的回调来自后台线程，所有 UI 改动都经 {@link Util#ui(Runnable)} 切主线程。
 * 引擎只在 Fragment 存活时保留引用；页面被销毁或用户离开 App 时
 * {@link #stopEngineIfRunning()} 会被 MainActivity 调用来收尾。</p>
 */
public class AgentFragment extends Fragment {

    private static final String TAG = "AgentFragment";

    /** 状态卡默认文案。 */
    private static final String IDLE_TEXT = "空闲：写一个任务，选好模型后点「开始」。";
    /** 没有模型时的提示。 */
    private static final String NO_MODEL_TEXT = "还没有配置模型。去「模型」页加一个，再回来跑任务。";

    /** 出错时状态卡用主题的 danger 色；正常时用普通正文色，别抢眼。 */
    private static int colorError(Context c) {
        try {
            return c.getResources().getColor(R.color.danger, c.getTheme());
        } catch (Throwable t) {
            return 0xFFB3261E;
        }
    }

    private static int colorNormal(Context c) {
        try {
            return c.getResources().getColor(R.color.on_surface, c.getTheme());
        } catch (Throwable t) {
            return 0xFF1A1C22;
        }
    }

    // ------------------------------------------------------------------ 视图

    private Spinner spinnerModel;
    private Button btnRun;
    private Button btnStop;
    private Button btnRefresh;
    private EditText etTask;
    private TextView tvStatus;
    private LinearLayout listSteps;
    private ScrollView svSteps;

    // ------------------------------------------------------------------ 数据

    private final List<ModelConfig> models = new ArrayList<ModelConfig>();
    private final List<String> labels = new ArrayList<String>();
    private ArrayAdapter<String> modelAdapter;

    /** 正在跑的引擎；结束/停止后置空。 */
    private AgentEngine engine;

    /** 步骤卡片的顺序表，onAction 按步数回填结果。 */
    private final List<StepCard> cards = new ArrayList<StepCard>();

    /** 时间线最多保留的卡片数，超了从头删（长任务别把内存吃掉）。 */
    private static final int MAX_CARDS = 300;

    /** 状态卡是否已经被写过有意义的内容（避免 onResume 刷新模型时把它冲回「空闲」）。 */
    private boolean statusTouched = false;

    /** 一步对应的卡片 + 它的步号。 */
    private static final class StepCard {
        View view;
        int step;
        String title;
        String action;
        String result;
    }

    // ------------------------------------------------------------------ 生命周期

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup parent, Bundle savedInstanceState) {
        View root = inflater.inflate(R.layout.fragment_agent, parent, false);

        spinnerModel = (Spinner) root.findViewById(R.id.spinner_model);
        btnRun = (Button) root.findViewById(R.id.btn_run);
        btnStop = (Button) root.findViewById(R.id.btn_stop);
        etTask = (EditText) root.findViewById(R.id.et_task);
        tvStatus = (TextView) root.findViewById(R.id.tv_status);
        listSteps = (LinearLayout) root.findViewById(R.id.list_steps);
        svSteps = (ScrollView) root.findViewById(R.id.sv_steps);

        // 布局里的按钮没有文字，这里补（接口契约要求文案写在 Java 里）
        btnRun.setText("开始");
        btnStop.setText("停止");
        etTask.setHint("要手机做什么？例如：打开设置，把亮度调到一半");
        tvStatus.setText(IDLE_TEXT);

        // 布局里有一个「刷新模型」TextView（btn_refresh_model，style 是描边按钮）
        View refresh = root.findViewById(R.id.btn_refresh_model);
        if (refresh instanceof TextView) {
            TextView tv = (TextView) refresh;
            tv.setText("刷新");
            tv.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    refreshModels();
                    Util.toast("模型列表已刷新");
                }
            });
        }

        modelAdapter = new ArrayAdapter<String>(getActivity(),
                android.R.layout.simple_spinner_item, labels);
        modelAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerModel.setAdapter(modelAdapter);

        btnRun.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startRun();
            }
        });
        btnStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopRun();
            }
        });

        setRunningUi(false);
        refreshModels();
        return root;
    }

    @Override
    public void onResume() {
        super.onResume();
        // 用户可能刚从「模型」页回来，模型列表变了但 Fragment 没重建
        refreshModels();
        setRunningUi(engine != null && engine.isRunning());
    }

    @Override
    public void onPause() {
        super.onPause();
        // 切到别的 tab 不停止任务；真正的停止交给 onDestroyView / MainActivity，
        // 这里只把输入法收起来，避免遮挡时间线。
        if (getActivity() != null && etTask != null) {
            try {
                etTask.clearFocus();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 主界面用 hide/show 切页，onResume 不会再次触发，所以「离开这一页就停引擎」
     * 挂在这里；回到这一页时顺手刷新模型（用户可能刚在「模型」页加了一个）。
     */
    @Override
    public void onHiddenChanged(boolean hidden) {
        super.onHiddenChanged(hidden);
        if (hidden) {
            stopEngineIfRunning();
        } else {
            refreshModels();
            setRunningUi(engine != null && engine.isRunning());
        }
    }

    @Override
    public void setUserVisibleHint(boolean isVisibleToUser) {
        super.setUserVisibleHint(isVisibleToUser);
        if (!isVisibleToUser) stopEngineIfRunning();
    }

    @Override
    public void onDestroyView() {
        stopEngineIfRunning();
        super.onDestroyView();
    }

    // ------------------------------------------------------------------ 模型

    /** 重新读 ModelStore，尽量保持当前选中项不变。 */
    private void refreshModels() {
        if (spinnerModel == null) return;

        String keepId = null;
        int sel = spinnerModel.getSelectedItemPosition();
        if (sel >= 0 && sel < models.size()) keepId = models.get(sel).id;

        models.clear();
        labels.clear();
        List<ModelConfig> all;
        try {
            all = ModelStore.list();
        } catch (Throwable t) {
            Log.e(TAG, "ModelStore.list failed", t);
            all = null;
        }
        if (all != null) {
            for (ModelConfig c : all) {
                if (c == null) continue;
                models.add(c);
                labels.add(describeSafely(c));
            }
        }

        String activeId = null;
        try {
            activeId = ModelStore.activeId();
        } catch (Throwable t) {
            Log.e(TAG, "ModelStore.activeId failed", t);
        }

        modelAdapter.notifyDataSetChanged();

        // 选择顺序：保持原选择 → 全局激活模型 → 第一项
        int target = -1;
        if (!models.isEmpty()) {
            if (keepId != null) {
                for (int i = 0; i < models.size(); i++) {
                    if (keepId.equals(models.get(i).id)) {
                        target = i;
                        break;
                    }
                }
            }
            if (target < 0 && activeId != null) {
                for (int i = 0; i < models.size(); i++) {
                    if (activeId.equals(models.get(i).id)) {
                        target = i;
                        break;
                    }
                }
            }
            if (target < 0) target = 0;
            spinnerModel.setSelection(target, false);
        }

        if (models.isEmpty()) {
            setStatus(NO_MODEL_TEXT, false);
        } else if (!statusTouched) {
            // 还没执行过任何任务才写空闲提示，别把上一次的运行结果冲掉
            setStatus(IDLE_TEXT, true);
        }
    }

    /** describe() 里可能因为 LlmFactory 没加载而抛，兜一下。 */
    private static String describeSafely(ModelConfig c) {
        try {
            String s = c.describe();
            if (s != null && s.trim().length() > 0) return s;
        } catch (Throwable t) {
            Log.e(TAG, "describe failed", t);
        }
        String n = c.name == null ? "" : c.name;
        if (n.length() == 0) n = c.model == null ? "(未命名)" : c.model;
        return n;
    }

    private ModelConfig selectedModel() {
        if (models.isEmpty()) return null;
        int pos = spinnerModel == null ? -1 : spinnerModel.getSelectedItemPosition();
        if (pos < 0 || pos >= models.size()) pos = 0;
        return models.get(pos);
    }

    // ------------------------------------------------------------------ 运行

    private boolean isRunning() {
        return engine != null && engine.isRunning();
    }

    private void startRun() {
        if (isRunning()) {
            Util.toast("任务正在运行");
            return;
        }

        final ModelConfig model = selectedModel();
        if (model == null) {
            setStatus(NO_MODEL_TEXT, false);
            Util.toast("请先添加模型");
            return;
        }

        String task = etTask == null ? "" : etTask.getText().toString().trim();
        if (task.length() == 0) {
            etTask.requestFocus();
            setStatus("先写一个任务再开始。", false);
            Util.toast("任务不能为空");
            return;
        }

        // 换一个任务就清空上一次的时间线
        clearSteps();
        cards.clear();

        AgentEngine.Options opts = new AgentEngine.Options();
        opts.model = model;
        opts.userTask = task;

        try {
            engine = new AgentEngine(opts, engineListener);
        } catch (Throwable t) {
            Log.e(TAG, "create AgentEngine failed", t);
            engine = null;
            setStatus("启动失败：" + msgOf(t), false);
            return;
        }

        setRunningUi(true);
        setStatus("运行中… 模型：" + describeSafely(model), true);
        EventBus.post(EventBus.RUN_UPDATE, "running");

        try {
            engine.start();
        } catch (Throwable t) {
            Log.e(TAG, "engine.start failed", t);
            setRunningUi(false);
            setStatus("启动失败：" + msgOf(t), false);
            engine = null;
        }
    }

    private void stopRun() {
        if (engine == null) return;
        try {
            engine.stop();
        } catch (Throwable t) {
            Log.e(TAG, "engine.stop failed", t);
        }
        setStatus("已请求停止，等待当前动作结束…", true);
        setRunningUi(false);
        Util.toast("已停止");
        EventBus.post(EventBus.RUN_UPDATE, "stopped");
    }

    /** 给 MainActivity 用：页面销毁或 App 退出时停掉还在跑的引擎。 */
    public void stopEngineIfRunning() {
        if (engine == null) return;
        if (engine.isRunning()) {
            try {
                engine.stop();
            } catch (Throwable t) {
                Log.e(TAG, "stopEngineIfRunning failed", t);
            }
        }
        engine = null;
    }

    /** 运行中禁用 run、启用 stop；结束恢复。 */
    private void setRunningUi(final boolean running) {
        Util.ui(new Runnable() {
            @Override
            public void run() {
                if (btnRun != null) {
                    btnRun.setEnabled(!running);
                    btnRun.setAlpha(running ? 0.5f : 1f);
                }
                if (btnStop != null) {
                    btnStop.setEnabled(running);
                    btnStop.setAlpha(running ? 1f : 0.5f);
                }
                if (spinnerModel != null) spinnerModel.setEnabled(!running);
            }
        });
    }

    // ------------------------------------------------------------------ 引擎回调（后台线程）

    private final AgentEngine.Listener engineListener = new AgentEngine.Listener() {

        @Override
        public void onStep(final int i, final String thought) {
            Util.ui(new Runnable() {
                @Override
                public void run() {
                    addStepCard(i, thought);
                    setStatus("第 " + i + " 步 · " + Util.ellipsize(thought == null ? "" : thought, 60), true);
                }
            });
        }

        @Override
        public void onAction(final Action a, final String result) {
            Util.ui(new Runnable() {
                @Override
                public void run() {
                    bindAction(a, result);
                }
            });
        }

        @Override
        public void onChat(final Message m) {
            Util.ui(new Runnable() {
                @Override
                public void run() {
                    // 完整对话主要给命令页 / 日志用；Agent 页只把 AI 文本落到状态行
                    if (m == null || m.text == null || m.text.trim().length() == 0) return;
                    if (m.role == Message.Role.ASSISTANT) {
                        setStatus(Util.ellipsize(m.text, 160), true);
                    }
                }
            });
        }

        @Override
        public void onFinish(final boolean ok, final String summary) {
            Util.ui(new Runnable() {
                @Override
                public void run() {
                    setRunningUi(false);
                    String s = summary == null ? "" : summary.trim();
                    if (s.length() == 0) s = ok ? "任务完成" : "任务结束（未成功）";
                    setStatus((ok ? "✅ " : "⚠️ ") + s, ok);
                    Util.toast(ok ? "任务完成" : "任务结束");
                    EventBus.post(EventBus.RUN_UPDATE, ok ? "finished" : "aborted");
                    engine = null;
                }
            });
        }

        @Override
        public void onError(final Throwable t) {
            Util.ui(new Runnable() {
                @Override
                public void run() {
                    setRunningUi(false);
                    String m = "运行出错：" + msgOf(t);
                    setStatus(m, false);
                    Util.toast("运行出错，详见日志");
                    EventBus.post(EventBus.RUN_UPDATE, "error");
                    engine = null;
                }
            });
        }
    };

    // ------------------------------------------------------------------ 时间线

    /** 加一张步骤卡片（onStep）。 */
    private void addStepCard(int i, String thought) {
        if (listSteps == null) return;

        StepCard c = new StepCard();
        c.step = i;
        String title = thought == null ? "" : thought.trim();
        if (title.length() == 0) title = "第 " + i + " 步";
        c.title = Util.ellipsize(title, 120);
        c.view = StepView.inflate(listSteps);
        StepView.bind(c.view, i, c.title, "", "", Util.humanTimeShort(System.currentTimeMillis()));
        listSteps.addView(c.view);
        cards.add(c);

        while (cards.size() > MAX_CARDS) {
            StepCard old = cards.remove(0);
            if (old != null && old.view != null) {
                try {
                    listSteps.removeView(old.view);
                } catch (Throwable ignored) {
                }
            }
        }
        scrollStepsToEnd();
    }

    /** 把动作与结果回填到当前这一步行（onAction）。 */
    private void bindAction(Action a, String result) {
        String act = "";
        try {
            act = a == null ? "" : a.describe();
        } catch (Throwable t) {
            Log.e(TAG, "Action.describe failed", t);
            act = a == null ? "" : String.valueOf(a.kind);
        }
        final String actionText = act;
        final String resultText = result == null ? "" : result;

        StepCard c = cards.isEmpty() ? null : cards.get(cards.size() - 1);

        // 同一步里模型可能连发多个工具调用：上一张卡已经有结果了就再开一张，
        // 否则后来的动作会把前一个的结果覆盖掉。
        boolean needNew = (c == null) || (c.result != null && c.result.length() > 0);
        if (needNew) {
            if (listSteps == null) return;
            int stepNo = stepOfLastOrOne();
            c = new StepCard();
            c.step = stepNo;
            c.title = "执行动作";
            c.view = StepView.inflate(listSteps);
            c.action = actionText;
            c.result = resultText;
            StepView.bind(c.view, c.step, c.title, actionText,
                    Util.ellipsize(resultText, 300), Util.humanTimeShort(System.currentTimeMillis()));
            listSteps.addView(c.view);
            cards.add(c);

            while (cards.size() > MAX_CARDS) {
                StepCard old = cards.remove(0);
                if (old != null && old.view != null) {
                    try {
                        listSteps.removeView(old.view);
                    } catch (Throwable ignored) {
                    }
                }
            }
            scrollStepsToEnd();
            return;
        }

        c.action = actionText;
        c.result = resultText;
        StepView.setAction(c.view, actionText);
        // 结果太长时截断，完整内容在日志里
        StepView.setResult(c.view, Util.ellipsize(resultText, 300));
        scrollStepsToEnd();
    }

    /** 取最后一张卡的步号（找不到就返回 1）。 */
    private int stepOfLastOrOne() {
        for (int i = cards.size() - 1; i >= 0; i--) {
            StepCard s = cards.get(i);
            if (s != null && s.step > 0) return s.step;
        }
        return 1;
    }

    private void clearSteps() {
        if (listSteps != null) listSteps.removeAllViews();
    }

    private void scrollStepsToEnd() {
        if (svSteps == null) return;
        svSteps.post(new Runnable() {
            @Override
            public void run() {
                try {
                    svSteps.fullScroll(View.FOCUS_DOWN);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    // ------------------------------------------------------------------ 小工具

    /** 更新状态卡：normal 为 true 时正常色，false 时红字提示。 */
    private void setStatus(final String text, final boolean normal) {
        // 只有「空闲」提示不算用户关心的结果，其它都算写过
        String s = text == null ? "" : text;
        if (s.length() > 0 && !IDLE_TEXT.equals(s) && !NO_MODEL_TEXT.equals(s)) statusTouched = true;
        Util.ui(new Runnable() {
            @Override
            public void run() {
                if (tvStatus == null) return;
                Context c = tvStatus.getContext();
                tvStatus.setText(text == null ? "" : text);
                tvStatus.setTextColor(normal ? colorNormal(c) : colorError(c));
            }
        });
    }

    private static String msgOf(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.trim().length() == 0) m = t.getClass().getSimpleName();
        return m;
    }
}
