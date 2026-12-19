package com.dsh.agent.ui;

import android.Manifest;
import android.app.Activity;
import android.app.Fragment;
import android.app.FragmentManager;
import android.app.FragmentTransaction;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.PorterDuff;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.LayoutInflater;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toolbar;

import com.dsh.agent.R;
import com.dsh.agent.core.EventBus;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;

import java.lang.ref.WeakReference;

/**
 * 主界面：顶部 Toolbar + 中部容器 + 底部四项导航。
 *
 * <p>四个页面是 {@link android.app.Fragment}（Agent / 命令 / 模型 / 设置），
 * 首次切换时才创建，之后用 {@code hide/show} 保留各自状态（滚动位置、输入内容、
 * 正在运行的 Agent 引擎）。</p>
 *
 * <p>另外负责三件全局事：Toast 事件转发、通知权限申请、悬浮窗特殊权限跳转。</p>
 */
public class MainActivity extends Activity {

    private static final String TAG = "MainActivity";

    // ------------------------------------------------------------------ 页面常量

    public static final int PAGE_AGENT = 0;
    public static final int PAGE_CMD = 1;
    public static final int PAGE_MODELS = 2;
    public static final int PAGE_SETTINGS = 3;
    private static final int PAGE_COUNT = 4;

    /** 每个页面的 Fragment tag（FragmentManager 用它找已经存在的实例）。 */
    private static final String[] TAGS = {"page_agent", "page_cmd", "page_models", "page_settings"};

    /** 底部导航项根 View 的 id。 */
    private static final int[] NAV_IDS = {
            R.id.nav_agent, R.id.nav_cmd, R.id.nav_models, R.id.nav_settings
    };

    /** 底部导航文字（布局里的 TextView 没写 text，由这里填）。 */
    private static final String[] NAV_LABELS = {"Agent", "命令", "模型", "设置"};

    /** Toolbar 副标题。 */
    private static final String[] PAGE_TITLES = {"自动操作", "命令助手", "模型配置", "设置"};

    private static final int REQ_NOTIF = 3001;
    private static final int REQ_OVERLAY = 3002;

    /** 双击退出窗口（毫秒）。 */
    private static final long DOUBLE_BACK_MS = 2000L;

    /** 设置页通知里「还没有设置模型」之类的错误红。 */
    private static final int ERROR_RED = 0xFFB3261E;

    // ------------------------------------------------------------------ 状态

    private final Fragment[] pages = new Fragment[PAGE_COUNT];
    private int currentPage = PAGE_AGENT;
    private long lastBackPressed = 0L;

    private Toolbar toolbar;

    /** 供其他页面（设置页、命令页）取当前 Activity，只用弱引用，不阻止回收。 */
    private static WeakReference<MainActivity> INSTANCE = new WeakReference<MainActivity>(null);

    public static MainActivity instance() {
        return INSTANCE == null ? null : INSTANCE.get();
    }

    // ------------------------------------------------------------------ 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        INSTANCE = new WeakReference<MainActivity>(this);

        setContentView(R.layout.activity_main);

        toolbar = (Toolbar) findViewById(R.id.toolbar);

        if (savedInstanceState != null) {
            currentPage = savedInstanceState.getInt("page", PAGE_AGENT);
        }
        if (currentPage < 0 || currentPage >= PAGE_COUNT) currentPage = PAGE_AGENT;

        setupNav();
        showPage(currentPage, false);

        EventBus.register(busListener);
        ensureNotificationPermission();
        checkUpdateOnStart();
    }

    /**
     * 每次打开应用都静默检查一次更新：没有新版本或检查失败都不打扰用户；
     * 有新版本才弹窗（由 {@link UpdateDialogs} 负责）。
     */
    private void checkUpdateOnStart() {
        try {
            com.dsh.agent.update.UpdateChecker.check(new com.dsh.agent.update.UpdateChecker.Cb() {
                public void onResult(final com.dsh.agent.update.UpdateChecker.Result r) {
                    if (isFinishing() || isDestroyed()) return;
                    if (r != null && r.updateAvailable && r.release != null) {
                        UpdateDialogs.showIfUpdate(MainActivity.this, r, false);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "startup update check failed", t);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("page", currentPage);
    }

    @Override
    protected void onDestroy() {
        EventBus.unregister(busListener);
        // 退出时停掉可能还在跑的 Agent，避免服务在后台继续点屏幕
        Fragment agent = getPage(PAGE_AGENT);
        if (agent instanceof AgentFragment) {
            try {
                ((AgentFragment) agent).stopEngineIfRunning();
            } catch (Throwable t) {
                Log.e(TAG, "stop agent failed", t);
            }
        }
        if (instance() == this) INSTANCE = new WeakReference<MainActivity>(null);
        super.onDestroy();
    }

    // ------------------------------------------------------------------ 底部导航

    private void setupNav() {
        for (int i = 0; i < PAGE_COUNT; i++) {
            View item = findViewById(NAV_IDS[i]);
            if (item == null) {
                Log.e(TAG, "nav item missing: " + i, null);
                continue;
            }
            setFirstText(item, NAV_LABELS[i]);
            final int index = i;
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (currentPage != index) showPage(index, true);
                }
            });
        }
    }

    /** 把导航项里第一个 TextView 的文字设成 label（布局里没写 text）。 */
    private void setFirstText(View root, String text) {
        TextView tv = findFirst(root, TextView.class);
        if (tv != null) tv.setText(text);
    }

    /** 递归找第一个指定类型的子 View。 */
    private static <T extends View> T findFirst(View root, Class<T> type) {
        if (root == null) return null;
        if (type.isInstance(root)) return type.cast(root);
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                T found = findFirst(g.getChildAt(i), type);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** 选中项着色 primary，其余 on_surface_variant。 */
    private void styleNav(int selectedIndex) {
        for (int i = 0; i < PAGE_COUNT; i++) {
            View item = findViewById(NAV_IDS[i]);
            if (item == null) continue;
            boolean on = (i == selectedIndex);
            int color = on ? getColor(R.color.primary) : getColor(R.color.on_surface_variant);
            tint(item, color);
            item.setSelected(on);
        }
    }

    /** ImageView 走 tint，TextView 走文字颜色。 */
    private static void tint(View root, int color) {
        if (root instanceof ImageView) {
            ((ImageView) root).setColorFilter(color, PorterDuff.Mode.SRC_IN);
        } else if (root instanceof TextView) {
            ((TextView) root).setTextColor(color);
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) tint(g.getChildAt(i), color);
        }
    }

    // ------------------------------------------------------------------ 页面切换

    public int currentPage() {
        return currentPage;
    }

    /** 让外部（例如命令页的「去设置里授权」按钮）也能跳页。 */
    public void openPage(int page) {
        if (page < 0 || page >= PAGE_COUNT) return;
        if (page != currentPage) showPage(page, true);
    }

    /**
     * 切换页面：首次 add，之后 hide/show。用 hide/show 是为了保住每页的输入内容、
     * 滚动位置和 Agent 引擎的步骤列表，不用每次重建。
     */
    private void showPage(int page, boolean animate) {
        FragmentManager fm = getFragmentManager();
        FragmentTransaction ft = fm.beginTransaction();

        for (int i = 0; i < PAGE_COUNT; i++) {
            Fragment f = getPage(i);
            boolean isTarget = (i == page);

            if (isTarget) {
                if (f == null) {
                    f = createPage(i);
                    pages[i] = f;
                }
                if (!f.isAdded()) {
                    ft.add(R.id.container, f, TAGS[i]);
                } else if (f.isHidden()) {
                    ft.show(f);
                }
                // 兼容只看 setUserVisibleHint / onHiddenChanged 的实现
                f.setUserVisibleHint(true);
            } else if (f != null) {
                if (f.isAdded() && !f.isHidden()) ft.hide(f);
                f.setUserVisibleHint(false);
            }
        }

        ft.commitAllowingStateLoss();

        currentPage = page;
        styleNav(page);
        if (toolbar != null) {
            toolbar.setTitle(getString(R.string.app_name));
            toolbar.setSubtitle(PAGE_TITLES[page]);
        }
    }

    private Fragment createPage(int index) {
        switch (index) {
            case PAGE_CMD:
                return new CommandFragment();
            case PAGE_MODELS:
                return new ModelsFragment();
            case PAGE_SETTINGS:
                return new SettingsFragment();
            case PAGE_AGENT:
            default:
                return new AgentFragment();
        }
    }

    /** 找已存在的页面实例（FragmentManager 里恢复出来的优先）。 */
    private Fragment getPage(int index) {
        if (pages[index] != null) return pages[index];
        Fragment f = getFragmentManager().findFragmentByTag(TAGS[index]);
        if (f != null) pages[index] = f;
        return f;
    }

    // ------------------------------------------------------------------ 返回键

    @Override
    public void onBackPressed() {
        if (currentPage != PAGE_AGENT) {
            openPage(PAGE_AGENT);
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastBackPressed < DOUBLE_BACK_MS) {
            super.onBackPressed();
        } else {
            lastBackPressed = now;
            Util.toast("再按一次退出");
        }
    }

    // ------------------------------------------------------------------ 权限

    /** Android 13+ 的通知权限：只在第一次进入时问一次，之后交给设置页。 */
    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            SharedPreferences sp = getSharedPreferences("main", MODE_PRIVATE);
            if (sp.getBoolean("notif_asked", false)) return;
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED) {
                sp.edit().putBoolean("notif_asked", true).apply();
                return;
            }
            sp.edit().putBoolean("notif_asked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        } catch (Throwable t) {
            Log.e(TAG, "request notification permission failed", t);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_NOTIF) return;
        boolean ok = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!ok) {
            Log.d(TAG, "notification permission denied");
        }
    }

    /**
     * 申请「显示在其他应用上层」（悬浮窗）。这是特殊权限，必须跳系统设置页由用户手动开，
     * 所以设置页点按钮 → 调这里。
     */
    public void requestOverlay() {
        if (Build.VERSION.SDK_INT >= 23 && Settings.canDrawOverlays(this)) {
            Util.toast("悬浮窗权限已开启");
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivityForResult(i, REQ_OVERLAY);
        } catch (Throwable t) {
            Log.e(TAG, "open overlay settings failed, fallback", t);
            try {
                // 少数 ROM 不认带 package 的 intent，退到列表页
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION), REQ_OVERLAY);
            } catch (Throwable t2) {
                Log.e(TAG, "open overlay settings failed", t2);
                Util.toast("打不开悬浮窗设置页，请到系统设置里手动开启");
            }
        }
    }

    /** 悬浮窗权限是否已开（设置页用来显示状态）。 */
    public boolean canDrawOverlay() {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_OVERLAY) {
            Util.toast(canDrawOverlay() ? "悬浮窗权限已开启" : "悬浮窗权限未开启");
            EventBus.post(EventBus.STATUS, "overlay:" + (canDrawOverlay() ? "on" : "off"));
        }
    }

    // ------------------------------------------------------------------ 事件总线

    /** 只接 Toast；其余事件由各页面自己处理。 */
    private final EventBus.Listener busListener = new EventBus.Listener() {
        @Override
        public void onEvent(String type, Object payload) {
            if (EventBus.TOAST.equals(type)) {
                Util.toast(payload == null ? "" : String.valueOf(payload));
            }
        }
    };
}
