package com.dsh.agent.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.MenuItem;
import android.view.View;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toolbar;

import com.dsh.agent.R;
import com.dsh.agent.core.App;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.llm.ChatClient;
import com.dsh.agent.llm.LlmFactory;
import com.dsh.agent.llm.Message;
import com.dsh.agent.llm.ModelConfig;
import com.dsh.agent.llm.ModelStore;
import com.dsh.agent.llm.Provider;
import com.dsh.agent.llm.Tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 模型编辑页：新建 / 编辑一条 {@link ModelConfig}。
 * <p>
 * 关键点：
 * <ul>
 *   <li><b>兼容形式下拉</b>：{@link ProviderAdapter} 渲染 {@link LlmFactory#all()}，
 *       选中且 BaseUrl 为空时自动填 {@link LlmFactory#defaultBaseUrl(Provider)}；</li>
 *   <li><b>密钥</b>：默认 {@code textPassword} 密文，{@code btn_toggle_key} 切换明文，
 *       切换后光标移到末尾；保存时交给 {@link ModelStore}（内部走 SecureStore 加密）；</li>
 *   <li><b>测试连接</b>：用临时 ModelConfig 在 {@link App#io()} 里发一条 "ping"，结果显示在
 *       {@code tv_test_result}（成功绿 / 失败红），不改动已保存的数据；</li>
 *   <li><b>温度</b>：SeekBar 0..20 映射 0.0..2.0，实时刷新 {@code tv_temp}（1 位小数）。</li>
 * </ul>
 */
public class ModelEditActivity extends Activity {

    private static final String TAG = "ModelEdit";

    /** 温度滑块的满量程：20 对应 2.0。 */
    private static final int TEMP_MAX = 20;

    /** 测试成功 / 失败的文字颜色（不依赖 color 资源，避免和主题互相牵制）。 */
    private static final int COLOR_OK = Color.parseColor("#2E7D32");
    private static final int COLOR_FAIL = Color.parseColor("#C62828");
    private static final int COLOR_BUSY = Color.parseColor("#616161");

    // ------------------------------------------------------------------ 视图

    private Toolbar toolbar;
    private EditText etName;
    private Spinner spProvider;
    private EditText etBase;
    private EditText etKey;
    private ImageView btnToggleKey;
    private EditText etModel;
    private SeekBar sbTemp;
    private TextView tvTemp;
    private EditText etMaxTokens;
    private EditText etSystem;
    private Switch swStream;
    private Button btnTest;
    private TextView tvTestResult;
    private Button btnSave;
    private Button btnDelete;

    // ------------------------------------------------------------------ 状态

    /** 正在编辑的配置 id；空串表示新建。 */
    private String editingId = "";
    /** 原始配置（编辑时来自 ModelStore，新建时为空白模板）。 */
    private ModelConfig cfg = new ModelConfig();

    private ProviderAdapter adapter;
    /** 加载表单 / 代码设置 Spinner 时抑制"选中变化"的副作用。 */
    private boolean suppressProviderCallback = false;
    /** 密钥当前是否明文显示。 */
    private boolean keyVisible = false;
    /** 正在进行的测试客户端（用于取消 + 防重入）。 */
    private ChatClient testing;

    // ------------------------------------------------------------------ 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_model_edit);

        bindViews();
        setupLabels();
        readIntent();
        setupToolbar();
        setupProviderSpinner();
        setupTemperature();
        setupKeyToggle();
        setupButtons();
        fillForm();
    }

    @Override
    protected void onDestroy() {
        cancelTest();
        super.onDestroy();
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item != null && item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    // ------------------------------------------------------------------ 绑定

    private void bindViews() {
        toolbar = (Toolbar) findViewById(R.id.toolbar);
        etName = (EditText) findViewById(R.id.et_name);
        spProvider = (Spinner) findViewById(R.id.sp_provider);
        etBase = (EditText) findViewById(R.id.et_base);
        etKey = (EditText) findViewById(R.id.et_key);
        btnToggleKey = (ImageView) findViewById(R.id.btn_toggle_key);
        etModel = (EditText) findViewById(R.id.et_model);
        sbTemp = (SeekBar) findViewById(R.id.sb_temp);
        tvTemp = (TextView) findViewById(R.id.tv_temp);
        etMaxTokens = (EditText) findViewById(R.id.et_maxtokens);
        etSystem = (EditText) findViewById(R.id.et_system);
        swStream = (Switch) findViewById(R.id.sw_stream);
        btnTest = (Button) findViewById(R.id.btn_test);
        tvTestResult = (TextView) findViewById(R.id.tv_test_result);
        btnSave = (Button) findViewById(R.id.btn_save);
        btnDelete = (Button) findViewById(R.id.btn_delete);
    }

    /**
     * 布局里的 lbl_* 没有写 android:text（文案统一走 strings.xml），这里补上，
     * 顺便给输入框加提示语——提示语告诉了用户该填成什么样，比校验报错更早起作用。
     */
    private void setupLabels() {
        setLabel(R.id.lbl_name, R.string.field_name);
        setLabel(R.id.lbl_provider, R.string.field_provider);
        setLabel(R.id.lbl_base, R.string.field_base_url);
        setLabel(R.id.lbl_key, R.string.field_api_key);
        setLabel(R.id.lbl_model, R.string.field_model);
        setLabel(R.id.lbl_temp, R.string.field_temperature);
        setLabel(R.id.lbl_maxtokens, R.string.field_max_tokens);
        setLabel(R.id.lbl_system, R.string.field_system_prompt);
        setLabel(R.id.lbl_stream, R.string.field_stream);

        hint(etName, getString(R.string.models_name_hint));
        hint(etBase, getString(R.string.hint_base_url));
        hint(etKey, getString(R.string.hint_api_key));
        hint(etModel, getString(R.string.hint_model_id));
        hint(etSystem, getString(R.string.hint_system_prompt));
        hint(etMaxTokens, "例如 2048");

        if (spProvider != null) {
            spProvider.setPrompt(getString(R.string.field_provider));
        }
        if (tvTemp != null && tvTemp.getText().length() == 0) {
            tvTemp.setText("0.7");
        }
    }

    private void setLabel(int id, int strId) {
        TextView tv = (TextView) findViewById(id);
        if (tv != null) tv.setText(strId);
    }

    private static void hint(EditText et, String s) {
        if (et != null) et.setHint(s);
    }

    /** 读取 "id"：有 → 编辑，无/空 → 新建；内置示例当作"另存为新配置"。 */
    private void readIntent() {
        String id = "";
        try {
            if (getIntent() != null) id = getIntent().getStringExtra("id");
        } catch (Throwable t) {
            Log.e(TAG, "read intent id failed", t);
        }
        if (id == null) id = "";
        id = id.trim();

        if (id.length() == 0) {
            editingId = "";
            cfg = new ModelConfig();
            return;
        }
        ModelConfig found = null;
        try {
            found = ModelStore.get(id);
        } catch (Throwable t) {
            Log.e(TAG, "ModelStore.get failed id=" + id, t);
        }
        if (found == null) {
            Util.toast("找不到该模型，将新建");
            editingId = "";
            cfg = new ModelConfig();
            return;
        }
        if (ModelStore.SAMPLE_ID.equals(found.id)) {
            // 示例配置还没落盘：编辑它等于新建一份，避免删掉示例
            editingId = "";
            cfg = found.copy();
            cfg.id = "";
            cfg.name = (found.name == null) ? "" : found.name;
        } else {
            editingId = found.id;
            cfg = found.copy();
        }
    }

    /**
     * Toolbar：标题「新建模型」/「编辑模型」+ 返回箭头。
     * <p>
     * 用 {@link #setActionBar} 把 Toolbar 交给窗口，这样 {@code android.R.id.home}
     * 与系统返回手势都会落到 {@link #onOptionsItemSelected(MenuItem)}；
     * 同时自己设一次导航图标和点击，避免个别 ROM 的 ActionBar 不响应。
     */
    private void setupToolbar() {
        if (toolbar == null) return;
        String title = getString(editingId.length() == 0
                ? R.string.models_new : R.string.models_edit);
        toolbar.setTitle(title);
        toolbar.setNavigationIcon(R.drawable.ic_back);
        toolbar.setNavigationContentDescription(R.string.action_back);
        // ic_back 的 path 是深色（给浅底用），Toolbar 是主色底，这里染成 on_primary 才看得清
        tintNavIcon();
        toolbar.setNavigationOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        try {
            setActionBar(toolbar);
        } catch (Throwable t) {
            // 已经设过 ActionBar（配置变更后重建）时忽略，Toolbar 自己也能用
            Log.e(TAG, "setActionBar failed", t);
        }
    }

    /** 把返回箭头染成工具栏前景色。 */
    private void tintNavIcon() {
        if (toolbar == null) return;
        try {
            android.graphics.drawable.Drawable icon = toolbar.getNavigationIcon();
            if (icon != null) {
                icon = icon.mutate();
                icon.setTint(getResources().getColor(R.color.on_primary, getTheme()));
                toolbar.setNavigationIcon(icon);
            }
        } catch (Throwable t) {
            // 染色失败不影响功能，箭头只是偏暗
            Log.e(TAG, "tint nav icon failed", t);
        }
    }

    // ------------------------------------------------------------------ 兼容形式下拉

    /**
     * Spinner 用 {@link ProviderAdapter}（{@code item_provider.xml}：显示名 + 请求路径）。
     * 选中时若 BaseUrl 为空，自动补该形式的默认地址。
     */
    private void setupProviderSpinner() {
        if (spProvider == null) return;
        adapter = new ProviderAdapter(this, LlmFactory.all());
        spProvider.setAdapter(adapter);

        spProvider.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                Provider p = adapter.getItem(position);
                if (p == null) return;
                cfg.provider = p;
                if (suppressProviderCallback) return;
                applyProviderDefaults(p);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                // 保持不变
            }
        });
    }

    /** 切换兼容形式：BaseUrl 为空时填默认地址（自定义 BaseURL 没有默认值，保持为空）。 */
    private void applyProviderDefaults(Provider p) {
        if (etBase == null) return;
        String cur = etBase.getText() == null ? "" : etBase.getText().toString().trim();
        if (cur.length() > 0) return;
        String def = LlmFactory.defaultBaseUrl(p);
        if (def != null && def.length() > 0) {
            etBase.setText(def);
            setCaretToEnd(etBase);
        }
    }

    /** 把下拉定位到 cfg.provider。 */
    private void selectProvider(Provider p) {
        if (spProvider == null || adapter == null) return;
        int pos = adapter.positionOf(p);
        if (pos < 0) pos = 0;
        suppressProviderCallback = true;
        try {
            spProvider.setSelection(pos, false);
        } finally {
            suppressProviderCallback = false;
        }
    }

    // ------------------------------------------------------------------ 温度

    private void setupTemperature() {
        if (sbTemp == null) return;
        sbTemp.setMax(TEMP_MAX);
        sbTemp.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                cfg.temperature = progress / 10.0;
                showTemp(cfg.temperature);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
    }

    /** 温度文案：保留 1 位小数。 */
    private void showTemp(double t) {
        if (tvTemp == null) return;
        if (t < 0) t = 0;
        if (t > 2) t = 2;
        tvTemp.setText(String.format(Locale.US, "%.1f", t));
    }

    private int tempToProgress(double t) {
        int p = (int) Math.round(t * 10.0);
        if (p < 0) p = 0;
        if (p > TEMP_MAX) p = TEMP_MAX;
        return p;
    }

    // ------------------------------------------------------------------ 密钥明文/密文

    private void setupKeyToggle() {
        if (btnToggleKey == null) return;
        btnToggleKey.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                keyVisible = !keyVisible;
                applyKeyInputType();
            }
        });
        applyKeyInputType();
    }

    /**
     * 切换密钥输入框的 inputType，并把光标移回末尾。
     * setInputType 会重置光标位置，所以必须显式 setSelection(len)。
     */
    private void applyKeyInputType() {
        if (etKey == null) return;
        int variant = keyVisible
                ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                : InputType.TYPE_TEXT_VARIATION_PASSWORD;
        int type = InputType.TYPE_CLASS_TEXT
                | variant
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        try {
            etKey.setInputType(type);
        } catch (Throwable t) {
            Log.e(TAG, "setInputType failed", t);
        }
        setCaretToEnd(etKey);

        if (btnToggleKey != null) {
            btnToggleKey.setContentDescription(keyVisible ? "隐藏密钥" : "显示密钥");
            // 用透明度做轻量视觉反馈，不依赖可能不存在的图标资源
            btnToggleKey.setAlpha(keyVisible ? 0.55f : 1.0f);
        }
    }

    /** 光标移到文本末尾。 */
    private void setCaretToEnd(EditText et) {
        if (et == null) return;
        try {
            CharSequence s = et.getText();
            int n = (s == null) ? 0 : s.length();
            et.setSelection(n);
        } catch (Throwable ignored) {
            // 没焦点时个别输入法会抛，忽略即可
        }
    }

    // ------------------------------------------------------------------ 按钮

    private void setupButtons() {
        if (btnTest != null) {
            btnTest.setText(R.string.models_test);
            btnTest.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onTestClick();
                }
            });
        }
        if (btnSave != null) {
            btnSave.setText(R.string.action_save);
            btnSave.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onSaveClick();
                }
            });
        }
        if (btnDelete != null) {
            btnDelete.setText(R.string.action_delete);
            // 新建时没有可删的东西
            btnDelete.setVisibility(editingId.length() == 0 ? View.GONE : View.VISIBLE);
            btnDelete.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onDeleteClick();
                }
            });
        }
        if (swStream != null) {
            swStream.setText(R.string.field_stream);
        }
        if (etMaxTokens != null) {
            etMaxTokens.setInputType(InputType.TYPE_CLASS_NUMBER);
        }
        if (tvTestResult != null) {
            tvTestResult.setText("");
        }
    }

    // ------------------------------------------------------------------ 表单填充

    private void fillForm() {
        if (etName != null) etName.setText(cfg.name == null ? "" : cfg.name);

        Provider p = (cfg.provider == null) ? Provider.OPENAI_CHAT : cfg.provider;
        selectProvider(p);

        if (etBase != null) etBase.setText(cfg.baseUrl == null ? "" : cfg.baseUrl);
        if (etKey != null) etKey.setText(cfg.apiKey == null ? "" : cfg.apiKey);
        if (etKey != null) setCaretToEnd(etKey);
        if (etModel != null) etModel.setText(cfg.model == null ? "" : cfg.model);
        if (etSystem != null) etSystem.setText(cfg.systemPrompt == null ? "" : cfg.systemPrompt);

        if (sbTemp != null) sbTemp.setProgress(tempToProgress(cfg.temperature));
        showTemp(cfg.temperature);

        if (etMaxTokens != null) {
            int mt = cfg.maxTokens > 0 ? cfg.maxTokens : 2048;
            etMaxTokens.setText(String.valueOf(mt));
        }
        if (swStream != null) swStream.setChecked(cfg.stream);
    }

    /** 把表单读回 cfg（校验前调用）。 */
    private void readForm() {
        cfg.name = textOf(etName).trim();

        if (adapter != null && spProvider != null) {
            Provider p = adapter.getItem(spProvider.getSelectedItemPosition());
            if (p != null) cfg.provider = p;
        }
        cfg.baseUrl = textOf(etBase).trim();
        cfg.apiKey = textOf(etKey).trim();
        cfg.model = textOf(etModel).trim();
        cfg.systemPrompt = textOf(etSystem);
        if (sbTemp != null) cfg.temperature = sbTemp.getProgress() / 10.0;
        cfg.maxTokens = parseInt(textOf(etMaxTokens), cfg.maxTokens > 0 ? cfg.maxTokens : 2048);
        if (swStream != null) cfg.stream = swStream.isChecked();
        if (cfg.timeoutSec <= 0) cfg.timeoutSec = 120;
    }

    private static String textOf(EditText et) {
        if (et == null) return "";
        CharSequence cs = et.getText();
        return cs == null ? "" : cs.toString();
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        s = s.trim();
        if (s.length() == 0) return def;
        try {
            int v = Integer.parseInt(s);
            return v > 0 ? v : def;
        } catch (Throwable t) {
            return def;
        }
    }

    // ------------------------------------------------------------------ 测试连接

    /** 测试连接：后台发一条 "ping"，结果写进 tv_test_result。 */
    private void onTestClick() {
        if (testing != null) {
            cancelTest();
            setTestBusy(false);
            showTestResult("已取消测试", COLOR_BUSY);
            return;
        }
        readForm();
        String err = validate(true);
        if (err != null) {
            showTestResult(err, COLOR_FAIL);
            return;
        }

        // 临时配置：改小 maxTokens，避免真的生成一大段；测试不影响已保存的值
        final ModelConfig probe = cfg.copy();
        probe.apiKey = textOf(etKey).trim();
        probe.maxTokens = 16;
        probe.stream = false;
        probe.normalize();

        setTestBusy(true);
        showTestResult("正在连接 " + describeTarget(probe) + " …", COLOR_BUSY);
        final long t0 = System.currentTimeMillis();

        // ChatClient.chat() 内部自己丢到 App.io() 执行，这里只负责创建客户端与展示结果
        final ChatClient client;
        try {
            client = LlmFactory.create(probe);
        } catch (Throwable t) {
            Log.e(TAG, "test create failed: " + describeTarget(probe), t);
            finishTest();
            showTestResult("连接失败：" + friendlyError(t), COLOR_FAIL);
            return;
        }
        testing = client;

        List<Message> msgs = new ArrayList<Message>();
        msgs.add(Message.user("ping"));
        List<Tool> noTools = new ArrayList<Tool>();

        client.chat(msgs, noTools, new ChatClient.StreamCb() {
            /** 流式增量（非流式时为空）。 */
            private final StringBuilder acc = new StringBuilder();

            @Override
            public void onDelta(String text) {
                // 工作线程：只累积文本，不碰视图
                if (text != null) acc.append(text);
            }

            @Override
            public void onReasoningDelta(String text) {
                // 推理模型的思考过程不展示
            }

            @Override
            public void onDone(String fullText) {
                String out = (fullText != null && fullText.trim().length() > 0)
                        ? fullText : acc.toString();
                long ms = System.currentTimeMillis() - t0;
                String text = (out == null || out.trim().length() == 0)
                        ? "(模型返回了空内容，但连接是通的)"
                        : Util.ellipsize(out.trim(), 300);
                final String msg = "连接成功（" + ms + " ms）\n"
                        + "模型：" + probe.model + "\n"
                        + "回复：" + text;
                Log.d(TAG, "test ok ms=" + ms + " impl=" + client.getClass().getSimpleName());
                // 客户端在工作线程回调，必须切回主线程再碰视图
                App.ui(new Runnable() {
                    @Override
                    public void run() {
                        finishTest();
                        showTestResult(msg, COLOR_OK);
                    }
                });
            }

            @Override
            public void onError(Throwable t) {
                final String msg = "连接失败：" + friendlyError(t);
                Log.e(TAG, "test failed: " + describeTarget(probe), t);
                App.ui(new Runnable() {
                    @Override
                    public void run() {
                        finishTest();
                        showTestResult(msg, COLOR_FAIL);
                    }
                });
            }
        });
    }

    /** 取消正在跑的测试（退出页面 / 再点一次按钮）。 */
    private void cancelTest() {
        ChatClient c = testing;
        testing = null;
        if (c != null) {
            try {
                c.cancel();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 测试中把按钮变成「取消测试」（保持可点，才能中途取消）。 */
    private void setTestBusy(boolean busy) {
        if (btnTest == null) return;
        btnTest.setText(busy ? "取消测试" : getString(R.string.models_test));
        btnTest.setEnabled(true);
    }

    /** 测试结束：清空引用并恢复按钮。 */
    private void finishTest() {
        testing = null;
        setTestBusy(false);
    }

    /** 结果统一入口：成功绿、失败红、进行中灰。 */
    private void showTestResult(String msg, int color) {
        if (tvTestResult == null) return;
        tvTestResult.setTextColor(color);
        tvTestResult.setText(msg == null ? "" : msg);
    }

    private String describeTarget(ModelConfig c) {
        String b = c.baseUrl == null ? "" : c.baseUrl;
        if (b.trim().length() == 0) b = LlmFactory.defaultBaseUrl(c.provider);
        return LlmFactory.label(c.provider) + " · " + (c.model == null ? "" : c.model) + " · " + b;
    }

    /** 把异常翻译成能看懂的一句话。 */
    private String friendlyError(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.trim().length() == 0) m = t.getClass().getSimpleName();
        String low = m.toLowerCase(Locale.US);
        if (low.indexOf("401") >= 0 || low.indexOf("unauthorized") >= 0) {
            return "API Key 无效或未授权（401）\n" + Util.ellipsize(m, 200);
        }
        if (low.indexOf("403") >= 0) return "没有权限（403），可能 Key 无该模型权限\n" + Util.ellipsize(m, 200);
        if (low.indexOf("404") >= 0) return "接口或模型不存在（404），检查 BaseUrl 与模型 id\n" + Util.ellipsize(m, 200);
        if (low.indexOf("429") >= 0) return "请求过于频繁或额度不足（429）\n" + Util.ellipsize(m, 200);
        if (low.indexOf("timeout") >= 0 || low.indexOf("timed out") >= 0) {
            return "请求超时，检查网络或 BaseUrl\n" + Util.ellipsize(m, 200);
        }
        if (low.indexOf("unknownhost") >= 0 || low.indexOf("unable to resolve") >= 0) {
            return "域名解析失败，检查网络或 BaseUrl\n" + Util.ellipsize(m, 200);
        }
        if (low.indexOf("connect") >= 0) return "无法连接服务器，检查网络或地址\n" + Util.ellipsize(m, 200);
        return Util.ellipsize(m, 300);
    }

    // ------------------------------------------------------------------ 保存 / 删除

    /**
     * 表单校验。{@code forTest} 为 true 时放宽名称（测试不要求先把名字填好）。
     * @return 错误文案，null 表示通过
     */
    private String validate(boolean forTest) {
        if (!forTest) {
            if (cfg.name == null || cfg.name.trim().length() == 0) {
                return "请填写模型名称";
            }
        }
        if (cfg.baseUrl == null || cfg.baseUrl.trim().length() == 0) {
            if (cfg.provider == null || LlmFactory.defaultBaseUrl(cfg.provider).length() == 0) {
                return "请填写 BaseUrl（如 https://api.openai.com/v1）";
            }
        }
        if (cfg.model == null || cfg.model.trim().length() == 0) {
            return "请填写模型 id（如 gpt-4o-mini）";
        }
        if (cfg.provider == null) return "请选择兼容形式";
        return null;
    }

    private void onSaveClick() {
        readForm();
        String err = validate(false);
        if (err != null) {
            Util.toast(err);
            return;
        }
        // 名称留空时用模型 id 兜底（ModelStore 也会兜底，这里给用户一个明确名字）
        if (cfg.name.length() == 0) cfg.name = cfg.model;
        cfg.id = editingId;
        try {
            ModelStore.save(cfg);
            Util.toast("已保存「" + cfg.name + "」");
            finish();
        } catch (Throwable t) {
            Log.e(TAG, "save failed", t);
            Util.toast("保存失败：" + friendlyError(t));
        }
    }

    private void onDeleteClick() {
        if (editingId.length() == 0) {
            Util.toast("尚未保存，无需删除");
            return;
        }
        final String name = (cfg.name == null || cfg.name.length() == 0) ? cfg.model : cfg.name;
        new AlertDialog.Builder(this)
                .setTitle(R.string.models_delete_title)
                .setMessage(getString(R.string.models_delete_confirm, name)
                        + "\n保存的 API Key 也会一起删除。")
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_delete, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        try {
                            ModelStore.delete(editingId);
                            Util.toast("已删除");
                            finish();
                        } catch (Throwable t) {
                            Log.e(TAG, "delete failed id=" + editingId, t);
                            Util.toast("删除失败：" + friendlyError(t));
                        }
                    }
                })
                .show();
    }
}
