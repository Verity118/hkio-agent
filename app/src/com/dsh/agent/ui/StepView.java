package com.dsh.agent.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.dsh.agent.R;

/**
 * 步骤时间线卡片的渲染工具。
 *
 * <p>Agent 页每执行一步就往 {@code list_steps} 里加一张卡片；动作结果晚于标题到达，
 * 所以拆成 {@link #inflate(ViewGroup)} + {@link #bind} 两步：先占位，再回填。</p>
 */
public final class StepView {

    private StepView() {}

    /** 造一张空卡片，调用方用 {@link #bind} 填内容。 */
    public static View inflate(ViewGroup parent) {
        LayoutInflater inf = LayoutInflater.from(parent.getContext());
        View v = inf.inflate(R.layout.item_step, parent, false);
        // 布局里右侧内容卡已经带 bg_card；这里再兜一次，保证动态加的卡片也是圆角的
        View card = cardOf(v);
        if (card != null) {
            card.setBackgroundResource(R.drawable.bg_card);
            card.setElevation(dp(v, 1));
        }
        View dot = v.findViewById(R.id.tv_index);
        if (dot != null) {
            dot.setBackgroundResource(R.drawable.bg_pill);
        }
        return v;
    }

    /**
     * 回填一张卡片。
     *
     * @param v      {@link #inflate(ViewGroup)} 出来的 View
     * @param index  显示用的序号（从 1 开始）
     * @param title  这一步的标题（一般是模型的思考）
     * @param action 动作描述，可空（空则隐藏该行）
     * @param result 执行结果，可空（空则隐藏该行）
     * @param time   时间文本，可空
     */
    public static void bind(View v, int index, String title, String action, String result, String time) {
        if (v == null) return;

        TextView tvIndex = (TextView) v.findViewById(R.id.tv_index);
        if (tvIndex != null) tvIndex.setText(index <= 0 ? "·" : String.valueOf(index));

        TextView tvTitle = (TextView) v.findViewById(R.id.tv_title);
        if (tvTitle != null) {
            tvTitle.setText(title == null || title.trim().length() == 0 ? "（思考中…）" : title.trim());
        }

        TextView tvAction = (TextView) v.findViewById(R.id.tv_action);
        if (tvAction != null) {
            String a = action == null ? "" : action.trim();
            if (a.length() == 0) {
                tvAction.setVisibility(View.GONE);
            } else {
                tvAction.setVisibility(View.VISIBLE);
                tvAction.setText(a);
            }
        }

        TextView tvResult = (TextView) v.findViewById(R.id.tv_result);
        if (tvResult != null) {
            String r = result == null ? "" : result.trim();
            if (r.length() == 0) {
                tvResult.setVisibility(View.GONE);
            } else {
                tvResult.setVisibility(View.VISIBLE);
                tvResult.setText(r);
            }
        }

        TextView tvTime = (TextView) v.findViewById(R.id.tv_time);
        if (tvTime != null) {
            String t = time == null ? "" : time;
            tvTime.setText(t);
            tvTime.setVisibility(t.length() == 0 ? View.GONE : View.VISIBLE);
        }
    }

    /** 给某张卡片的结果行单独改文字（onAction 时用），空文本则隐藏。 */
    public static void setResult(View v, String result) {
        if (v == null) return;
        TextView tvResult = (TextView) v.findViewById(R.id.tv_result);
        if (tvResult == null) return;
        String r = result == null ? "" : result.trim();
        tvResult.setVisibility(r.length() == 0 ? View.GONE : View.VISIBLE);
        tvResult.setText(r);
    }

    /** 给某张卡片的动作行单独改文字。 */
    public static void setAction(View v, String action) {
        if (v == null) return;
        TextView tvAction = (TextView) v.findViewById(R.id.tv_action);
        if (tvAction == null) return;
        String a = action == null ? "" : action.trim();
        tvAction.setVisibility(a.length() == 0 ? View.GONE : View.VISIBLE);
        tvAction.setText(a);
    }

    /** 给某张卡片的标题行单独改文字。 */
    public static void setTitle(View v, String title) {
        if (v == null) return;
        TextView tvTitle = (TextView) v.findViewById(R.id.tv_title);
        if (tvTitle != null) tvTitle.setText(title == null ? "" : title);
    }

    /**
     * 找到卡片内容区：从 tv_title 往上走，第一个竖向 LinearLayout 就是那张卡
     * （title 的直接父级是「标题 + 时间」的横排行，不能当成卡）。
     */
    private static View cardOf(View v) {
        TextView title = (TextView) v.findViewById(R.id.tv_title);
        if (title == null) return null;
        android.view.ViewParent p = title.getParent();
        while (p instanceof LinearLayout) {
            LinearLayout ll = (LinearLayout) p;
            if (ll.getOrientation() == LinearLayout.VERTICAL) return ll;
            p = ll.getParent();
        }
        return null;
    }

    private static int dp(View v, int value) {
        return Math.round(v.getResources().getDisplayMetrics().density * value);
    }
}
