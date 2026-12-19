package com.dsh.agent.ui;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.SpinnerAdapter;
import android.widget.TextView;

import com.dsh.agent.R;
import com.dsh.agent.llm.LlmFactory;
import com.dsh.agent.llm.Provider;

import java.util.ArrayList;
import java.util.List;

/**
 * 「兼容形式」下拉框的适配器。
 * <p>
 * 数据是 {@link LlmFactory#all()} 的 {@link Provider} 列表，每一项用
 * {@code item_provider.xml} 渲染两个 TextView：
 * <ul>
 *   <li>{@code tv_label} —— {@link LlmFactory#label(Provider)}，如「OpenAI 兼容网关」；</li>
 *   <li>{@code tv_desc} —— 该形式实际发出的 HTTP 请求路径，如 {@code POST /v1/chat/completions}。</li>
 * </ul>
 * <p>
 * 关闭态的 Spinner（{@link #getView}）只显示主标题：布局给它固定 48dp 高，
 * 两行文字会被裁掉；下拉展开态（{@link #getDropDownView}）才显示副标题。
 * <p>
 * 继承 {@link BaseAdapter} 并显式实现 {@link SpinnerAdapter}（BaseAdapter 本身已经实现了，
 * 这里写出来是为了把「这个 Adapter 是给 Spinner 用的」讲清楚）。
 */
public class ProviderAdapter extends BaseAdapter implements SpinnerAdapter {

    private final LayoutInflater inflater;
    private final List<Provider> items;

    /** 默认构造：数据来自 {@link LlmFactory#all()}。 */
    public ProviderAdapter(Context ctx) {
        this(ctx, LlmFactory.all());
    }

    /** 指定数据源（null 项会被丢掉）。 */
    public ProviderAdapter(Context ctx, List<Provider> providers) {
        this.inflater = LayoutInflater.from(ctx);
        this.items = new ArrayList<Provider>();
        List<Provider> src = (providers == null) ? LlmFactory.all() : providers;
        if (src != null) {
            for (int i = 0; i < src.size(); i++) {
                Provider p = src.get(i);
                if (p != null) items.add(p);
            }
        }
    }

    // ------------------------------------------------------------------ Adapter 契约

    @Override
    public int getCount() {
        return items.size();
    }

    @Override
    public Provider getItem(int position) {
        if (position < 0 || position >= items.size()) return null;
        return items.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        // Spinner 关闭态：只留主标题，避免 48dp 高度把副标题裁掉
        View row = obtain(convertView, parent);
        bind(row, getItem(position), false);
        return row;
    }

    @Override
    public View getDropDownView(int position, View convertView, ViewGroup parent) {
        // 下拉展开态：显示名 + 请求路径
        View row = obtain(convertView, parent);
        bind(row, getItem(position), true);
        return row;
    }

    // ------------------------------------------------------------------ 便于 Activity 使用

    /** provider 在下拉里的位置；找不到返回 -1。 */
    public int positionOf(Provider p) {
        if (p == null) return -1;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i) == p) return i;
        }
        return -1;
    }

    /** 某形式的请求路径文案（下拉副标题）。 */
    public static String pathOf(Provider p) {
        if (p == null) return "";
        switch (p) {
            case OPENAI_CHAT:
            case OPENAI_COMPATIBLE_CHAT:
            case DEEPSEEK_CHAT:
            case OPENROUTER:
            case OLLAMA:
            case LMSTUDIO:
                // 所有 OpenAI 兼容网关都是同一条端点
                return "POST /v1/chat/completions";
            case OPENAI_RESPONSES:
                return "POST /v1/responses";
            case ANTHROPIC_MESSAGES:
                return "POST /v1/messages";
            case GEMINI_GENERATE_CONTENT:
                return "POST /v1beta/models/{model}:generateContent";
            case CUSTOM_BASE_URL:
                return "POST {BaseURL}/chat/completions";
            default:
                return "";
        }
    }

    /** 主标题文案。 */
    public static String labelOf(Provider p) {
        try {
            return LlmFactory.label(p);
        } catch (Throwable t) {
            return p == null ? "未设置" : p.name();
        }
    }

    // ------------------------------------------------------------------ 内部

    private View obtain(View convertView, ViewGroup parent) {
        if (convertView != null && convertView.findViewById(R.id.tv_label) != null) {
            return convertView;
        }
        return inflater.inflate(R.layout.item_provider, parent, false);
    }

    private void bind(View row, Provider p, boolean withDesc) {
        if (row == null) return;
        TextView label = (TextView) row.findViewById(R.id.tv_label);
        if (label != null) label.setText(labelOf(p));

        TextView desc = (TextView) row.findViewById(R.id.tv_desc);
        if (desc != null) {
            if (withDesc) {
                String path = pathOf(p);
                desc.setText(path);
                desc.setVisibility(path.length() == 0 ? View.GONE : View.VISIBLE);
            } else {
                // 回收复用时也必须显式改回来
                desc.setText("");
                desc.setVisibility(View.GONE);
            }
        }
    }
}
