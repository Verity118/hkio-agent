package com.dsh.agent.ui;

import android.content.res.Resources;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.dsh.agent.R;
import com.dsh.agent.core.Log;

/**
 * 聊天气泡渲染：用户靠右，AI 靠左。
 *
 * <p>{@code item_bubble} 用左右两个 {@code weight=1} 的 spacer 控制对齐，这里通过隐藏
 * 其中一个 spacer 实现靠左 / 靠右；气泡底色则按角色换 drawable（bg_bubble_user /
 * bg_bubble_ai），缺失时退回布局自带的 AI 底色。</p>
 */
public final class BubbleView {

    private static final String TAG = "BubbleView";

    /** 气泡占屏宽的上限比例，避免长文本把左右对齐感撑没。 */
    private static final float WIDTH_FRACTION = 0.82f;

    private BubbleView() {}

    /**
     * 造一个气泡 View（内容已填好，尚未加入父容器）。调用方随后
     * {@code parent.addView(v)}。
     *
     * @param parent 将来的父容器，用来取 LayoutInflater 与主题
     * @param role   小字角色名，可空（空则不显示那行）
     * @param text   正文，可空
     * @param isUser true = 用户气泡（靠右），false = AI 气泡（靠左）
     */
    public static View create(ViewGroup parent, String role, String text, boolean isUser) {
        LayoutInflater inf = LayoutInflater.from(parent.getContext());
        View v = inf.inflate(R.layout.item_bubble, parent, false);

        // ---- 对齐：用户靠右 → 留左边 spacer、去掉右边；AI 反之
        View spacerLeft = v.findViewById(R.id.spacer_left);
        View spacerRight = v.findViewById(R.id.spacer_right);
        if (spacerLeft != null) spacerLeft.setVisibility(isUser ? View.VISIBLE : View.GONE);
        if (spacerRight != null) spacerRight.setVisibility(isUser ? View.GONE : View.VISIBLE);

        // ---- 气泡容器：换底色（布局默认是 AI 气泡）
        LinearLayout bubble = bubbleOf(v);
        if (bubble != null) {
            if (isUser) {
                int bg = drawableId("bg_bubble_user");
                if (bg != 0) bubble.setBackgroundResource(bg);
            }
            // 布局里气泡是 layout_weight=4（写死 80% 宽），短句会撑成大块；
            // 改成按内容自适应，超长时由正文的 maxWidth 兜住，仍不超过屏幕 80%。
            ViewGroup.LayoutParams old = bubble.getLayoutParams();
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (old instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams olp = (LinearLayout.LayoutParams) old;
                lp.setMargins(olp.leftMargin, olp.topMargin, olp.rightMargin, olp.bottomMargin);
            }
            bubble.setLayoutParams(lp);
        }

        // ---- 角色小字
        TextView tvRole = (TextView) v.findViewById(R.id.tv_role);
        if (tvRole != null) {
            String r = role == null ? "" : role.trim();
            tvRole.setText(r);
            tvRole.setVisibility(r.length() == 0 ? View.GONE : View.VISIBLE);
        }

        // ---- 正文
        TextView tvText = (TextView) v.findViewById(R.id.tv_text);
        if (tvText != null) {
            tvText.setText(text == null ? "" : text);
            tvText.setMaxLines(Integer.MAX_VALUE);
            // 单行超长文本别把气泡顶满整屏
            tvText.setMaxWidth(maxBubbleWidth(parent));
        }

        return v;
    }

    /** 气泡最大宽度：屏幕宽度的 82%，至少留出一点边距。 */
    private static int maxBubbleWidth(ViewGroup parent) {
        try {
            int screen = parent.getResources().getDisplayMetrics().widthPixels;
            return Math.max(120, Math.round(screen * WIDTH_FRACTION));
        } catch (Throwable t) {
            return 600;
        }
    }

    /** 便捷：只给正文，角色名用「我」/「AI」。 */
    public static View create(ViewGroup parent, String text, boolean isUser) {
        return create(parent, isUser ? "我" : "AI", text, isUser);
    }

    /**
     * 按名字取 drawable。资源 id 在编译期生成，而「用户气泡」这个底色由另一个子代理
     * 决定是否提供，所以这里按名字查，取不到就保持布局默认，不让整个工程编译失败。
     */
    private static int drawableId(String name) {
        try {
            Resources res = com.dsh.agent.core.App.ctx().getResources();
            return res.getIdentifier(name, "drawable", com.dsh.agent.core.App.ctx().getPackageName());
        } catch (Throwable t) {
            Log.e(TAG, "resolve drawable " + name + " failed", t);
            return 0;
        }
    }

    /** 找到气泡容器：tv_role 的父 LinearLayout。 */
    private static LinearLayout bubbleOf(View v) {
        TextView role = (TextView) v.findViewById(R.id.tv_role);
        if (role == null) return null;
        android.view.ViewParent p = role.getParent();
        if (p instanceof LinearLayout) return (LinearLayout) p;
        return null;
    }
}
