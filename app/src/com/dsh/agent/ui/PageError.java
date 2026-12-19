package com.dsh.agent.ui;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 页面创建失败时的兜底视图：把异常栈直接显示在页面上，
 * 用户看一眼（或截图）就能定位问题，而不是整个 App 闪退。
 */
public final class PageError {

    private PageError() {}

    public static View create(Context c, String pageName, Throwable t) {
        TextView tv = new TextView(c);
        tv.setTextSize(12);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        StringBuilder sb = new StringBuilder();
        sb.append("页面「").append(pageName).append("」创建失败\n\n");
        if (t != null) {
            java.io.StringWriter sw = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(sw));
            sb.append(sw.toString());
        }
        tv.setText(sb.toString());
        int pad = 24;
        try {
            pad = Math.round(16 * c.getResources().getDisplayMetrics().density);
        } catch (Throwable ignored) {}
        tv.setPadding(pad, pad, pad, pad);

        ScrollView sv = new ScrollView(c);
        sv.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        sv.addView(tv);
        return sv;
    }
}
