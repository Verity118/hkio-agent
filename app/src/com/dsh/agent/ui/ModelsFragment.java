package com.dsh.agent.ui;

import android.app.AlertDialog;
import android.app.Fragment;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.dsh.agent.R;
import com.dsh.agent.core.App;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.llm.LlmFactory;
import com.dsh.agent.llm.ModelConfig;
import com.dsh.agent.llm.ModelStore;

import java.util.ArrayList;
import java.util.List;

/**
 * 「模型」页：列出全部模型配置，短按设为默认，长按弹出编辑 / 删除 / 复制。
 * <p>
 * 本工程没有 RecyclerView，列表是 {@code ScrollView + LinearLayout} 手动 addView，
 * 每行充气 {@code item_model.xml}；{@link #onResume()} 每次都重刷，从编辑页返回立即同步。
 * <p>
 * 空状态注意：{@link ModelStore#list()} 在一条都没保存时会返回「内置示例」，
 * 所以不能用 {@code list.isEmpty()} 判空，要用 {@link ModelStore#isOnlySample()}。
 */
public class ModelsFragment extends Fragment {

    private Button btnAdd;
    private LinearLayout list;
    private TextView tvEmpty;
    private TextView tvDesc;
    private View emptyBox;

    /** 当前渲染的数据，与 list 里的行下标一一对应。 */
    private final List<ModelConfig> rows = new ArrayList<ModelConfig>();

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle saved) {
        try {
            View root = inflater.inflate(R.layout.fragment_models, container, false);
            btnAdd = (Button) root.findViewById(R.id.btn_add_model);
            list = (LinearLayout) root.findViewById(R.id.list_models);
            tvEmpty = (TextView) root.findViewById(R.id.tv_empty);
            tvDesc = (TextView) root.findViewById(R.id.tv_models_desc);
            emptyBox = root.findViewById(R.id.empty_box);
            return root;
        } catch (Throwable t) {
            Log.e("ModelsFragment", "onCreateView failed", t);
            return PageError.create(getActivity(), "模型", t);
        }
    }

    @Override
    public void onViewCreated(View view, Bundle saved) {
        try {
            setupView(view);
        } catch (Throwable t) {
            Log.e("ModelsFragment", "onViewCreated failed", t);
        }
    }

    private void setupView(View view) {
        if (btnAdd != null) {
            btnAdd.setText(R.string.models_add);
            btnAdd.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    // 空 id 表示新建
                    openEditor("");
                }
            });
        }
        if (tvDesc != null) {
            tvDesc.setText(R.string.models_subtitle);
        }
        if (tvEmpty != null) {
            tvEmpty.setText(getString(R.string.models_empty_title) + "\n"
                    + getString(R.string.models_empty_desc));
        }
        refresh();
    }

    @Override
    public void onResume() {
        super.onResume();
        // 从编辑页（保存 / 删除）返回后同步
        refresh();
    }

    // ------------------------------------------------------------------ 列表

    private void refresh() {
        if (list == null) return;

        List<ModelConfig> models;
        try {
            models = ModelStore.list();
        } catch (Throwable t) {
            Log.e("ModelsFragment", "ModelStore.list failed", t);
            models = new ArrayList<ModelConfig>();
        }
        if (models == null) models = new ArrayList<ModelConfig>();

        String active;
        try {
            active = ModelStore.activeId();
        } catch (Throwable t) {
            active = "";
        }

        // list() 会拿内置示例兜底，判空必须用 isOnlySample()
        boolean onlySample;
        try {
            onlySample = ModelStore.isOnlySample();
        } catch (Throwable t) {
            onlySample = models.isEmpty();
        }

        rows.clear();
        list.removeAllViews();

        LayoutInflater inflater = (getActivity() != null)
                ? LayoutInflater.from(getActivity())
                : LayoutInflater.from(App.ctx());

        for (int i = 0; i < models.size(); i++) {
            final ModelConfig cfg = models.get(i);
            if (cfg == null) continue;

            View row = inflater.inflate(R.layout.item_model, list, false);
            TextView name = (TextView) row.findViewById(R.id.tv_name);
            TextView desc = (TextView) row.findViewById(R.id.tv_desc);
            TextView badge = (TextView) row.findViewById(R.id.tv_active);

            boolean isActive = cfg.id != null && cfg.id.equals(active);
            // 只有内置示例时，「默认」标记没有意义（它还没落盘）
            if (onlySample) isActive = false;

            if (name != null) {
                String n = (cfg.name == null || cfg.name.length() == 0) ? cfg.model : cfg.name;
                name.setText((n == null || n.length() == 0) ? "未命名模型" : n);
            }
            if (desc != null) desc.setText(safeDescribe(cfg));
            if (badge != null) {
                badge.setText(R.string.models_active);
                badge.setVisibility(isActive ? View.VISIBLE : View.GONE);
            }

            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    onRowClick(cfg);
                }
            });
            row.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    showMenu(cfg);
                    return true;
                }
            });

            rows.add(cfg);
            list.addView(row);
        }

        // 空状态：一条都没保存（只剩内置示例）
        boolean empty = onlySample || rows.isEmpty();
        if (emptyBox != null) emptyBox.setVisibility(empty ? View.VISIBLE : View.GONE);
        else if (tvEmpty != null) tvEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
    }

    /** 行的副标题："兼容形式 · 模型 id"，任何异常都不能让整页崩掉。 */
    private String safeDescribe(ModelConfig cfg) {
        try {
            String label = LlmFactory.label(cfg.provider);
            String model = (cfg.model == null || cfg.model.length() == 0) ? "未填模型 id" : cfg.model;
            return label + " · " + model;
        } catch (Throwable t) {
            Log.e("ModelsFragment", "describe failed", t);
            return cfg.model == null ? "" : cfg.model;
        }
    }

    // ------------------------------------------------------------------ 交互

    /** 短按：设为默认模型（内置示例先打开编辑页）。 */
    private void onRowClick(ModelConfig cfg) {
        if (cfg == null) return;
        if (ModelStore.SAMPLE_ID.equals(cfg.id)) {
            openEditor(ModelStore.SAMPLE_ID);
            return;
        }
        try {
            ModelStore.setActiveId(cfg.id);
            String n = (cfg.name == null || cfg.name.length() == 0) ? cfg.model : cfg.name;
            Util.toast("已设为默认：" + (n == null ? "" : n));
        } catch (Throwable t) {
            Log.e("ModelsFragment", "setActiveId failed id=" + cfg.id, t);
            Util.toast("设置失败：" + t.getMessage());
        }
        refresh();
    }

    /** 长按：编辑 / 复制 / 删除。 */
    private void showMenu(final ModelConfig cfg) {
        if (cfg == null) return;
        final boolean isSample = ModelStore.SAMPLE_ID.equals(cfg.id);
        final String edit = getString(R.string.action_edit);
        final String dup = getString(R.string.action_copy);
        final String del = getString(R.string.action_delete);
        // 内置示例还没落盘，没有可删的东西，只给「编辑」
        final String[] items = isSample
                ? new String[]{edit}
                : new String[]{edit, dup, del};

        new AlertDialog.Builder(getActivity())
                .setTitle(cfg.describe())
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            openEditor(cfg.id);
                        } else if (which == 1) {
                            duplicate(cfg);
                        } else {
                            confirmDelete(cfg);
                        }
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    /** 复制一份：新 id + 名称加「副本」。 */
    private void duplicate(ModelConfig cfg) {
        try {
            ModelConfig copy = cfg.copy();
            copy.id = "";                    // 交给 ModelStore.save 生成新 uuid
            String base = (cfg.name == null || cfg.name.length() == 0) ? cfg.model : cfg.name;
            copy.name = (base == null ? "" : base) + " 副本";
            ModelStore.save(copy);
            Util.toast("已复制为「" + copy.name + "」");
        } catch (Throwable t) {
            Log.e("ModelsFragment", "duplicate failed", t);
            Util.toast("复制失败：" + t.getMessage());
        }
        refresh();
    }

    private void confirmDelete(final ModelConfig cfg) {
        String n = (cfg.name == null || cfg.name.length() == 0) ? cfg.model : cfg.name;
        new AlertDialog.Builder(getActivity())
                .setTitle(R.string.models_delete_title)
                .setMessage(getString(R.string.models_delete_confirm, n == null ? "" : n)
                        + "\n保存的 API Key 也会一起删除。")
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_delete, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        try {
                            ModelStore.delete(cfg.id);
                            Util.toast(getString(R.string.state_deleted));
                        } catch (Throwable t) {
                            Log.e("ModelsFragment", "delete failed id=" + cfg.id, t);
                            Util.toast("删除失败：" + t.getMessage());
                        }
                        refresh();
                    }
                })
                .show();
    }

    /** 打开编辑页；id 为空串表示新建。 */
    private void openEditor(String id) {
        if (getActivity() == null) return;
        Intent it = new Intent(getActivity(), ModelEditActivity.class);
        it.putExtra("id", id == null ? "" : id);
        startActivity(it);
    }
}
