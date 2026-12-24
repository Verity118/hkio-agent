package com.dsh.agent.update;

import android.content.Context;
import android.content.pm.PackageInfo;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Json;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 检查 GitHub Releases 是否有比当前版本更新的版本。
 *
 * <p>优先走 {@link UpdateConfig#mirror()} 配置的镜像站（形如 {@code https://cdn.gh-proxy.org/}，
 * 直接把完整 URL 拼在前面），失败时回退到 GitHub 直连。</p>
 *
 * <p>比较依据：release 的 {@code tag_name}（如 {@code v1.0.2}）与应用的
 * {@code versionName}，按数字段逐段比较。预发布版（{@code prerelease:true}）只有在
 * {@link UpdateConfig#acceptPrerelease()} 为 true 时才参与比较。</p>
 */
public final class UpdateChecker {

    private static final String TAG = "UpdateChecker";

    /** GitHub 仓库（owner/name）。 */
    public static final String REPO = "Verity118/hkio-agent";
    /** Releases 列表接口。 */
    public static final String RELEASES_API =
            "https://api.github.com/repos/" + REPO + "/releases?per_page=15";

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 20000;
    private static final int MAX_JSON_BYTES = 1024 * 1024;

    /** 一个可下载的版本。 */
    public static final class ReleaseInfo {
        public String tag = "";
        public String name = "";
        public String notes = "";
        public String apkName = "";
        public String apkUrl = "";
        public String apkSha256 = "";
        public long apkSize = 0;
        public boolean prerelease = false;
        public String publishedAt = "";
    }

    /** 一次检查的结果。{@link #error} 为 null 表示检查本身成功。 */
    public static final class Result {
        public boolean updateAvailable = false;
        public ReleaseInfo release;
        public String currentVersion = "";
        public String error;
    }

    public interface Cb {
        void onResult(Result r);
    }

    private UpdateChecker() {}

    // ------------------------------------------------------------------ 对外

    /** 当前应用的 versionName（如 "1.0.2"），取不到返回空串。 */
    public static String currentVersionName() {
        try {
            Context c = App.ctx();
            if (c == null) return "";
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    /** 异步检查；回调在主线程。 */
    public static void check(final Cb cb) {
        App.io().execute(new Runnable() {
            public void run() {
                final Result r = checkBlocking();
                if (cb != null) {
                    Util.ui(new Runnable() {
                        public void run() { cb.onResult(r); }
                    });
                }
            }
        });
    }

    /** 同步检查（后台线程调用）。 */
    public static Result checkBlocking() {
        Result r = new Result();
        r.currentVersion = currentVersionName();
        try {
            String body = fetchText(RELEASES_API);
            List<Object> arr = Json.arr(Json.parse(body));
            boolean acceptPre = UpdateConfig.acceptPrerelease();
            ReleaseInfo best = null;
            for (int i = 0; i < arr.size(); i++) {
                try {
                    Map<String, Object> m = Json.obj(arr.get(i));
                    if (Json.b(m, "draft", false)) continue;
                    boolean pre = Json.b(m, "prerelease", false);
                    if (pre && !acceptPre) continue;
                    ReleaseInfo ri = parseRelease(m);
                    if (ri.apkUrl == null || ri.apkUrl.isEmpty()) continue;
                    if (compareVersions(ri.tag, r.currentVersion) <= 0) continue;
                    if (best == null || compareVersions(ri.tag, best.tag) > 0) best = ri;
                } catch (Throwable ignored) {}
            }
            if (best != null) {
                r.updateAvailable = true;
                r.release = best;
            }
            r.error = null;
        } catch (Throwable t) {
            r.error = t.getMessage() == null ? t.toString() : t.getMessage();
            Log.e(TAG, "检查更新失败", t);
        }
        return r;
    }

    // ------------------------------------------------------------------ 解析

    private static ReleaseInfo parseRelease(Map<String, Object> m) {
        ReleaseInfo ri = new ReleaseInfo();
        ri.tag = Json.str(m, "tag_name", "");
        ri.name = Json.str(m, "name", "");
        ri.notes = Json.str(m, "body", "");
        ri.prerelease = Json.b(m, "prerelease", false);
        ri.publishedAt = Json.str(m, "published_at", "");
        Object assetsObj = m.get("assets");
        if (assetsObj instanceof List) {
            List<Object> assets = Json.arr(assetsObj);
            for (int i = 0; i < assets.size(); i++) {
                try {
                    Map<String, Object> a = Json.obj(assets.get(i));
                    String name = Json.str(a, "name", "");
                    if (!name.toLowerCase(Locale.US).endsWith(".apk")) continue;
                    ri.apkName = name;
                    ri.apkUrl = Json.str(a, "browser_download_url", "");
                    if (ri.apkUrl.isEmpty()) ri.apkUrl = Json.str(a, "url", "");
                    ri.apkSize = Json.l(a, "size", 0);
                    String digest = Json.str(a, "digest", "");
                    if (digest != null && digest.startsWith("sha256:")) {
                        ri.apkSha256 = digest.substring("sha256:".length());
                    }
                    break;
                } catch (Throwable ignored) {}
            }
        }
        return ri;
    }

    // ------------------------------------------------------------------ 网络

    /**
     * 请求 GitHub API：镜像站偶尔会拒绝 API 请求（403），所以镜像只作为「先试一次」的捷径，
     * 失败后一律直连。直连时若有多个令牌，遇到限流会轮换到下一个令牌重试。
     */
    private static String fetchText(String url) throws Exception {
        String mirror = UpdateConfig.mirror();
        if (mirror != null && mirror.trim().length() > 0) {
            try {
                return httpGetText(mirrorUrl(url, mirror), null);
            } catch (Exception e) {
                Log.d(TAG, "镜像检查失败，改用直连: " + e.getMessage());
            }
        }

        List<String> tokens = UpdateConfig.tokens();
        int n = tokens.size();
        int start = n > 0 ? UpdateConfig.tokenIndex() % n : 0;
        // 先试令牌轮换（每个令牌一次），全部限流后再试匿名一次
        for (int i = 0; i < n; i++) {
            int idx = (start + i) % n;
            String token = tokens.get(idx);
            try {
                String body = httpGetText(url, token);
                UpdateConfig.setTokenIndex(idx + 1); // 下次从下一个开始，分摊限额
                Log.d(TAG, "检查更新使用令牌 " + (idx + 1) + "/" + n);
                return body;
            } catch (RateLimited e) {
                Log.d(TAG, "令牌 " + (idx + 1) + " 已达上限，尝试下一个");
            } catch (IOException e) {
                // 非限流错误（网络等）：继续试下一个 / 最后匿名
                Log.d(TAG, "令牌 " + (idx + 1) + " 请求失败: " + e.getMessage());
            }
        }
        // 用户没配令牌时，用安装包内置的令牌再试一次（内置令牌只有 codespace 权限，
        // 只要不返回限流/认证错误，说明能用作检查更新的限额身份）。绝不打印令牌。
        if (n == 0) {
            try {
                Context c = App.ctx();
                String builtin = c == null ? null : BuiltinToken.get(c);
                if (builtin != null && builtin.length() > 0) {
                    try {
                        String body = httpGetText(url, builtin);
                        Log.d(TAG, "检查更新使用安装包内置令牌");
                        return body;
                    } catch (RateLimited e) {
                        Log.d(TAG, "内置令牌已达上限，回退匿名");
                    } catch (IOException e) {
                        Log.d(TAG, "内置令牌请求失败: " + e.getMessage());
                    }
                }
            } catch (Throwable ignored) {}
        }
        // 没有令牌或全部限流/失败：匿名再试一次
        try {
            return httpGetText(url, null);
        } catch (RateLimited e) {
            throw new IOException("GitHub API 调用次数已达上限（匿名 60 次/小时，令牌 5000 次/小时）。"
                    + "可在「设置 → 更新 → GitHub 令牌」添加一个或多个令牌后重试");
        }
    }

    /** 内部：表�示该请求被限流（403/429 且 x-ratelimit-remaining: 0）。 */
    private static final class RateLimited extends IOException {
        RateLimited(String msg) { super(msg); }
    }

    private static String httpGetText(String url, String token) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setRequestMethod("GET");
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("User-Agent", "HkioAgent/" + currentVersionName());
            if (token != null && token.length() > 0) {
                c.setRequestProperty("Authorization", "Bearer " + token);
            }
            int code = c.getResponseCode();
            if (code != 200) {
                if (code == 403 || code == 429) {
                    String remaining = c.getHeaderField("x-ratelimit-remaining");
                    if ("0".equals(remaining) || code == 429) {
                        throw new RateLimited("GitHub API 调用次数已达上限");
                    }
                }
                throw new IOException("HTTP " + code);
            }
            InputStream in = c.getInputStream();
            try {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    b.write(buf, 0, n);
                    if (b.size() > MAX_JSON_BYTES) throw new IOException("响应过大");
                }
                return new String(b.toByteArray(), "UTF-8");
            } finally {
                try { in.close(); } catch (Throwable ignored) {}
            }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ------------------------------------------------------------------ 工具

    /** 在原始 URL 前拼镜像前缀；配置为空时原样返回。 */
    public static String mirrorUrl(String original) {
        return mirrorUrl(original, UpdateConfig.mirror());
    }

    public static String mirrorUrl(String original, String mirror) {
        if (original == null) original = "";
        if (mirror == null) return original;
        String m = mirror.trim();
        if (m.length() == 0) return original;
        if (!m.endsWith("/")) m = m + "/";
        return m + original;
    }

    /** 比较两个版本号（可带 v 前缀），a&gt;b 返回正数，a&lt;b 返回负数。 */
    public static int compareVersions(String a, String b) {
        int[] va = parseVersion(a);
        int[] vb = parseVersion(b);
        int len = Math.max(va.length, vb.length);
        for (int i = 0; i < len; i++) {
            int x = i < va.length ? va[i] : 0;
            int y = i < vb.length ? vb[i] : 0;
            if (x != y) return x < y ? -1 : 1;
        }
        return 0;
    }

    private static int[] parseVersion(String s) {
        if (s == null) return new int[0];
        List<Integer> out = new ArrayList<Integer>();
        StringBuilder num = new StringBuilder();
        int i = 0;
        while (i < s.length() && !Character.isDigit(s.charAt(i))) i++;
        for (; i < s.length() && out.size() < 3; i++) {
            char ch = s.charAt(i);
            if (Character.isDigit(ch)) {
                num.append(ch);
            } else if (num.length() > 0) {
                try { out.add(Integer.valueOf(Integer.parseInt(num.toString()))); } catch (Throwable ignored) {}
                num.setLength(0);
            }
        }
        if (num.length() > 0 && out.size() < 3) {
            try { out.add(Integer.valueOf(Integer.parseInt(num.toString()))); } catch (Throwable ignored) {}
        }
        int[] r = new int[out.size()];
        for (int k = 0; k < r.length; k++) r[k] = out.get(k).intValue();
        return r;
    }
}
