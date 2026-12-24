package com.dsh.agent.ui;

import android.content.Context;

import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.shizuku.Shell;
import com.dsh.agent.update.BuiltinToken;
import com.dsh.agent.update.UpdateConfig;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 「连接公共 DSH」的引擎启动器：
 * <p>点击连接后，用本机 shell 执行
 * {@code gh codespace ssh -c <码空间> -- bash -lc "echo <base64> | base64 -d | bash"}，
 * 让脚本在 <b>码空间里</b>运行：先判断 DSH 是否已在运行（在运行就直接返回 WebUI 地址），
 * 没运行就启动 DSH 并等待地址。过程中逐行回调输出，成功后由调用方打开返回的
 * {@link Out#url}。</p>
 *
 * <p>App 内置了 Android 可执行的 gh / ssh 运行时（{@link BundledTools}）：放在 APK 的
 * {@code lib/arm64-v8a/} 里，安装后由系统解压到 nativeLibraryDir，首次连接时在应用私有目录
 * 建命令链接。{@code gh} 内部调用 {@code ssh}/{@code ssh-keygen} 也从内置运行时查找。
 * 运行时以 App 自身权限执行（{@link Shell#execAsyncDirect}），不依赖 Termux、Shizuku、Root
 * 或 /data/local。内置运行时缺失时会把明确原因显示在输出里，不会假装成功。</p>
 */
public final class EngineLauncher {

    private static final String TAG = "EngineLauncher";

    /** 启动脚本的结果。 */
    public static final class Out {
        /** 是否检测到引擎已经在运行（脚本输出 DSH_ALREADY_RUNNING）。 */
        public final boolean alreadyRunning;
        /** 脚本返回的 WebUI 地址（含登录 token）；没有则为 null。 */
        public final String url;
        /** 全部输出（给失败时展示/排查）。 */
        public final String text;
        /** 命令退出码；超时、取消等为 Shell 的负数常量。 */
        public final int code;

        Out(boolean alreadyRunning, String url, String text, int code) {
            this.alreadyRunning = alreadyRunning;
            this.url = url;
            this.text = text;
            this.code = code;
        }
    }

    /** 实时回调：onLine 每条输出一行，onDone 只会调用一次（主线程）。 */
    public interface Cb {
        void onLine(String line);
        void onDone(Out out);
    }

    /** 一次启动的句柄：可以取消它（离开页面/关闭对话框时用）。 */
    public interface Handle {
        void cancel();
    }

    private static final Handle NOOP = new Handle() {
        public void cancel() {}
    };

    private EngineLauncher() {}

    /** 码空间里执行的脚本（会被 base64 后传给远端 bash）。 */
    private static String remoteScript(String cs) {
        return "#!/bin/bash\n"
                + "set -u\n"
                + "PORT=3080\n"
                + "CS=" + singleQuote(cs == null ? "" : cs.trim()) + "\n"
                + "LOG=/tmp/dsh-web.log\n"
                + "URLFILE=$HOME/.dsh-web-url\n"
                + "alive(){ c=$(curl -s -o /dev/null --max-time 4 -w '%{http_code}' http://127.0.0.1:$PORT/ 2>/dev/null || true); [ \"$c\" = 200 ] || [ \"$c\" = 303 ] || [ \"$c\" = 302 ] || [ \"$c\" = 401 ]; }\n"
                + "token_of(){ printf '%s' \"$1\" | sed -n 's/.*[?&]token=\\([A-Za-z0-9_-]*\\).*/\\1/p'; }\n"
                + "valid_url(){ [ -n \"$1\" ] || return 1; t=$(token_of \"$1\"); [ -n \"$t\" ] || return 1; c=$(curl -s -o /dev/null --max-time 4 -w '%{http_code}' \"http://127.0.0.1:$PORT/?token=$t\" 2>/dev/null || true); [ \"$c\" = 303 ] || [ \"$c\" = 302 ] || [ \"$c\" = 200 ]; }\n"
                + "mask_url(){ printf '%s' \"$1\" | sed -E 's/(token=)[A-Za-z0-9_-]+/\\1***/g'; }\n"
                + "echo '[engine] 检查 DSH 引擎状态...'\n"
                + "if alive; then\n"
                + "  echo DSH_ALREADY_RUNNING\n"
                + "  URL=$(grep -oE 'https://[^[:space:]]+token=[A-Za-z0-9_-]+' $LOG 2>/dev/null | tail -1)\n"
                + "  if [ -z \"$URL\" ] && [ -s \"$URLFILE\" ]; then URL=$(cat \"$URLFILE\"); fi\n"
                + "  if valid_url \"$URL\"; then echo \"DSH_URL=$URL\"; echo \"[engine] 引擎正在运行，直接进入：$(mask_url \"$URL\")\"\n  exit 0; fi\n"
                + "  echo '[engine] 已在运行但拿不到有效的登录地址，重启以获取新地址...'\n"
                + "fi\n"
                + "if ! command -v dsh >/dev/null 2>&1; then echo 'DSH_NOT_INSTALLED: 码空间里找不到 dsh'; exit 2; fi\n"
                + "pkill -f 'dsh --profile web' 2>/dev/null || true\n"
                + "sleep 1\n"
                + "cd /workspaces/- 2>/dev/null || cd \"$HOME\"\n"
                + "setsid nohup dsh --profile web --host 127.0.0.1 --port \"$PORT\" --no-open --public-url \"https://$CS-$PORT.app.github.dev\" --trusted-host \"$CS-$PORT.app.github.dev\" > \"$LOG\" 2>&1 < /dev/null &\n"
                + "echo '[engine] 已启动 DSH，等待 WebUI 地址...'\n"
                + "URL=''\n"
                + "for i in $(seq 1 60); do\n"
                + "  sleep 2\n"
                + "  URL=$(grep -oE 'https://[^[:space:]]+token=[A-Za-z0-9_-]+' \"$LOG\" 2>/dev/null | tail -1)\n"
                + "  [ -n \"$URL\" ] && break\n"
                + "  if grep -qE 'startup failed|EADDRINUSE|Error:' \"$LOG\" 2>/dev/null; then break; fi\n"
                + "done\n"
                + "if [ -n \"$URL\" ] && alive && valid_url \"$URL\"; then\n"
                + "  echo \"$URL\" > \"$URLFILE\"\n"
                + "  echo DSH_STARTED\n"
                + "  echo \"DSH_URL=$URL\"\n"
                + "  echo \"[engine] 引擎已就绪：$(mask_url \"$URL\")\"\n"
                + "  echo '----- DSH 输出 -----'\n"
                + "  tail -n 20 \"$LOG\" | sed -E 's/token=[A-Za-z0-9_-]+/token=***/g'\n"
                + "  exit 0\n"
                + "fi\n"
                + "echo DSH_START_FAILED\n"
                + "echo '----- DSH 输出 -----'\n"
                + "tail -n 40 \"$LOG\" 2>/dev/null | sed -E 's/token=[A-Za-z0-9_-]+/token=***/g' || true\n"
                + "exit 1\n";
    }

    /** shell 单引号安全包装（' → '\''）。 */
    private static String singleQuote(String s) {
        return "'" + (s == null ? "" : s).replace("'", "'\\''") + "'";
    }

    /**
     * 生成远端命令：脚本 base64 后交给远端 {@code bash -lc "echo ... | base64 -d | bash"}，
     * 避免 $、引号在多层 shell 里被展开。
     */
    public static String buildRemoteCommand(String codespace) {
        String b64;
        try {
            b64 = android.util.Base64.encodeToString(
                    remoteScript(codespace).getBytes("UTF-8"), android.util.Base64.NO_WRAP);
        } catch (Throwable t) {
            Log.e(TAG, "编码远端脚本失败", t);
            return "";
        }
        String inner = "bash -lc \"echo " + b64 + " | base64 -d | bash\"";
        return "gh codespace ssh -c " + singleQuote(codespace) + " -- " + singleQuote(inner);
    }

    /** 一次启动任务：内部可能重试一次，取消时终止当前尝试。 */
    private static final class Job implements Handle {
        volatile Shell.Cb current;
        volatile boolean cancelled;

        public void cancel() {
            cancelled = true;
            Shell.Cb c = current;
            if (c != null) {
                try { Shell.cancel(c); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * 启动（先在码空间里检测、必要时启动 DSH）。所有回调都在主线程。
     * 同一个启动器重复调用前应由调用方先拦下（例如用一个 boolean）。
     */
    public static Handle start(final Context ctx, final String codespace, final Cb cb) {
        final String cs = codespace == null ? "" : codespace.trim();
        if (cs.length() == 0) {
            done(cb, new Out(false, null, "码空间名称为空", Shell.CODE_BAD_ARGS));
            return NOOP;
        }
        if (ctx == null) {
            done(cb, new Out(false, null, "上下文为空", Shell.CODE_BAD_ARGS));
            return NOOP;
        }

        // gh 的凭据：用户自己配置的令牌优先（UI 线程只读这个）；没有就在后台线程里取
        // 安装包内置的令牌（解密要用 PBKDF2，不能放 UI 线程），最后才看内置 gh 的登录配置。
        String token0 = "";
        try {
            List<String> tokens = UpdateConfig.tokens();
            if (tokens != null && !tokens.isEmpty()) {
                String t = tokens.get(0);
                if (t != null) token0 = t.trim();
            }
        } catch (Throwable t) {
            Log.e(TAG, "读取 GitHub 令牌失败", t);
        }
        final String token = token0;

        if (cb != null) cb.onLine("[engine] 通过内置 gh codespace ssh 连接码空间 " + cs + " …");

        final Job job = new Job();
        final int attempt = 0;
        // 首次准备内置运行时可能要建目录/链接，放到后台线程，避免卡 UI。
        Thread t = new Thread(new Runnable() {
            public void run() {
                BundledTools.Runtime rt;
                try {
                    rt = BundledTools.prepare(ctx);
                } catch (Throwable e) {
                    Log.e(TAG, "准备内置运行时失败", e);
                    if (cb != null) cb.onLine("[engine] 内置 gh/ssh 运行时不可用：" + e.getMessage());
                    if (!job.cancelled) {
                        done(cb, new Out(false, null,
                                "BUNDLED_RUNTIME_MISSING\n内置 gh/ssh 运行时不可用：" + e.getMessage()
                                        + "\n\n这个 APK 只带 arm64-v8a 的内置运行时；如果手机是其他架构，"
                                        + "或者安装时系统剥离了 native 库，就会失败。",
                                Shell.CODE_NO_BACKEND));
                    }
                    return;
                }
                if (job.cancelled) return;

                // 用户没配令牌：用安装包内置的令牌（最小权限，只在内存里解密、从不显示）。
                String tokenNow = token; // token 是 start() 里的 final 拷贝，可在匿名内部类里用
                boolean builtinToken = false;
                if (tokenNow.length() == 0) {
                    try {
                        String bt = BuiltinToken.get(ctx);
                        if (bt != null && bt.length() > 0) {
                            tokenNow = bt;
                            builtinToken = true;
                        }
                    } catch (Throwable e) {
                        Log.d(TAG, "内置令牌不可用: " + e.getClass().getSimpleName());
                    }
                }
                if (builtinToken && cb != null) {
                    cb.onLine("[engine] 使用安装包内置的 GitHub 令牌（仅 codespace 权限）");
                }

                // 没有令牌、$HOME 里也没有 gh 登录配置时，gh codespace ssh 必然会失败，提前给明确原因。
                if (tokenNow.length() == 0 && !hasGhLogin(rt.homeDir)) {
                    if (cb != null) cb.onLine("[engine] 没有可用的 GitHub 凭据（未配置令牌，内置 gh 也没有登录配置）");
                    if (!job.cancelled) {
                        done(cb, new Out(false, null,
                                "GH_AUTH_MISSING\n没有可用的 GitHub 凭据。\n\n"
                                        + "这个安装包没有内置可用的令牌（可能安装包被改过签名，或内置令牌已失效），"
                                        + "你也没有在设置里配置令牌。请在「设置 → 更新 → GitHub 令牌」里添加一个有 codespace 权限的令牌后再点连接。",
                                Shell.CODE_BAD_ARGS));
                    }
                    return;
                }

                // 只覆盖 gh 需要的变量，其余继承当前进程环境（保留 ANDROID_* 等）。
                java.util.Map<String, String> envMap = new java.util.LinkedHashMap<String, String>();
                try {
                    java.util.Map<String, String> current = System.getenv();
                    if (current != null) envMap.putAll(current);
                } catch (Throwable e) {
                    Log.e(TAG, "读取当前环境失败", e);
                }
                // 内置 bin 目录放最前面：gh 内部调用 ssh / ssh-keygen 时会先找到它们。
                envMap.put("PATH", rt.binDir + ":/system/bin:/system/xbin:/vendor/bin");
                envMap.put("HOME", rt.homeDir);
                // 固定配置目录：内置 gh 的登录配置只认这个位置，不与系统/其他环境的 XDG 配置混用。
                envMap.put("XDG_CONFIG_HOME", rt.homeDir + "/.config");
                envMap.put("GH_CONFIG_DIR", rt.homeDir + "/.config/gh");
                envMap.put("TMPDIR", rt.tmpDir);
                envMap.put("LANG", "C.UTF-8");
                envMap.put("TERM", "dumb");
                envMap.put("GH_PAGER", "cat");
                envMap.put("GH_NO_UPDATE_NOTIFIER", "1");
                envMap.put("GH_PROMPT_DISABLED", "1");
                if (tokenNow.length() > 0) envMap.put("GH_TOKEN", tokenNow);
                java.util.List<String> envList = new java.util.ArrayList<String>();
                for (java.util.Map.Entry<String, String> e : envMap.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        envList.add(e.getKey() + "=" + e.getValue());
                    }
                }
                final String[] env = envList.toArray(new String[envList.size()]);

                // 用 App 自身权限（普通应用 uid）执行内置二进制，不走 Shizuku / Root。
                final String cmd = "if ! command -v gh >/dev/null 2>&1; then echo GH_NOT_FOUND; exit 127; fi; "
                        + "if ! command -v ssh >/dev/null 2>&1; then echo SSH_NOT_FOUND; exit 127; fi; "
                        + "if ! gh --version >/dev/null 2>&1; then echo BUNDLED_RUNTIME_BROKEN; "
                        + "echo '- gh --version 输出：'; gh --version 2>&1 | tail -5; exit 126; fi; "
                        + "if ! ssh -V >/dev/null 2>&1; then echo BUNDLED_RUNTIME_BROKEN; "
                        + "echo '- ssh -V 输出：'; ssh -V 2>&1 | tail -5; exit 126; fi; "
                        + "echo '[engine] 内置运行时自检通过：'; "
                        + "gh --version 2>&1 | head -1; ssh -V 2>&1 | head -1; "
                        + buildRemoteCommand(cs);
                runAttempt(cmd, env, tokenNow, cb, job, attempt, true);
            }
        }, "engine-prepare");
        t.setDaemon(true);
        t.start();
        return job;
    }

    /** 内置 gh 的 HOME 里是否已有登录配置（hosts.yml）。 */
    private static boolean hasGhLogin(String home) {
        if (home == null || home.length() == 0) return false;
        try {
            File hosts = new File(new File(new File(home, ".config"), "gh"), "hosts.yml");
            return hosts.isFile() && hosts.length() > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 判断 gh/SSH 连接阶段的临时错误（可重试一次）。 */
    private static boolean isTransient(String text) {
        if (text == null) return false;
        return text.contains("context deadline exceeded")
                || text.contains("error connecting to internal server")
                || text.contains("failed to create port forwarder")
                || text.contains("i/o timeout")
                || text.contains("connection reset by peer")
                || text.contains("TLS handshake timeout");
    }

    private static void runAttempt(final String cmd, final String[] env, final String token,
                                   final Cb cb, final Job job, final int attempt,
                                   final boolean direct) {
        final Shell.Cb shellCb = new Shell.Cb() {
            public void onLine(String line, boolean isErr) {
                if (job.cancelled || cb == null) return;
                String text = line == null ? "" : line.trim();
                if (text.length() == 0) return;
                cb.onLine(maskSecrets(text, token));
            }

            public void onDone(Shell.Result r) {
                if (job.cancelled) return;
                String raw = r == null ? "" : r.all();
                if (raw == null) raw = "";
                String text = maskSecrets(raw, token);

                // gh codespace ssh 偶发超时/中断：自动重试一次（远端脚本是幂等的）。
                if (attempt == 0 && r != null && r.code != 0 && isTransient(text)) {
                    if (cb != null) cb.onLine("[engine] gh codespace ssh 连接中断，正在重试一次…");
                    runAttempt(cmd, env, token, cb, job, 1, direct);
                    return;
                }

                String url = null;
                int at = text.indexOf("DSH_URL=");
                if (at >= 0) {
                    int s = at + "DSH_URL=".length();
                    int e = text.indexOf('\n', s);
                    if (e < 0) e = text.length();
                    String u = text.substring(s, e).trim();
                    if (u.startsWith("https://") || u.startsWith("http://")) url = u;
                }
                boolean running = text.contains("DSH_ALREADY_RUNNING");
                int code = r == null ? Shell.CODE_NO_BACKEND : r.code;
                String extra = "";
                if (text.contains("GH_AUTH_MISSING")) {
                    extra = "\n\n没有可用的 GitHub 凭据：请到「设置 → 更新 → GitHub 令牌」添加令牌"
                            + "（需要 codespace 权限）。App 自带的 gh 不读 Termux 里 gh 的登录状态。";
                } else if (text.contains("GH_NOT_FOUND")) {
                    extra = "\n\nApp 自带的 gh 运行时没有出现在 PATH 里（这不该发生，除非内置运行时准备失败）。"
                            + "请重启 App 再试；仍失败就把这段输出发给开发者。";
                } else if (text.contains("SSH_NOT_FOUND")) {
                    extra = "\n\nApp 自带的 ssh 运行时没有出现在 PATH 里；gh codespace ssh 需要 ssh 客户端。"
                            + "这不该发生，除非内置运行时准备失败。";
                } else if (text.contains("BUNDLED_RUNTIME_BROKEN")) {
                    extra = "\n\nApp 自带的 gh/ssh 运行时在这台手机上跑不起来（上面的版本输出是原始报错）。"
                            + "这是内置运行时与系统不兼容，不是你的令牌或码空间的问题。";
                } else if (text.contains("DSH_NOT_INSTALLED")) {
                    extra = "\n\n码空间里没有安装 dsh：在码空间终端执行 npm install -g @deepseek-ai/dsh。";
                } else if (isTransient(text)) {
                    extra = "\n\n连接码空间超时或中断（gh codespace ssh），已自动重试一次仍失败；请再点一次「连接公共 DSH」重试。";
                }
                if (code != 0 && !text.contains("DSH_START_FAILED") && !text.contains("DSH_NOT_INSTALLED")
                        && !text.contains("GH_NOT_FOUND") && !text.contains("SSH_NOT_FOUND")
                        && !isTransient(text)) {
                    extra = extra + "\n\n可检查：设置 → 更新 → GitHub 令牌是否有 codespace 权限；"
                            + "码空间名称是否正确。";
                }
                if (extra.length() > 0) text = text + extra;
                done(cb, new Out(running, url, text, code));
            }
        };
        job.current = shellCb;
        if (job.cancelled) {
            try { Shell.cancel(shellCb); } catch (Throwable ignored) {}
            return;
        }
        try {
            if (direct) {
                Shell.execAsyncDirect(cmd, env, 420, shellCb);
            } else {
                Shell.execAsync(cmd, env, 420, shellCb);
            }
        } catch (Throwable t) {
            Log.e(TAG, "启动引擎失败", t);
            done(cb, new Out(false, null, "启动失败：" + t.getMessage(), Shell.CODE_NO_BACKEND));
        }
    }

    private static String maskSecrets(String s, String token) {
        if (s == null) return "";
        String out = s;
        if (token != null && token.length() >= 8) {
            out = out.replace(token, "[已隐藏令牌]");
        }
        // 其余明显像 GitHub 凭据的片段也隐藏
        out = out.replaceAll("gh[pousr]_[A-Za-z0-9_]{10,}", "[已隐藏令牌]");
        out = out.replaceAll("github_pat_[A-Za-z0-9_]{10,}", "[已隐藏令牌]");
        return out;
    }

    private static void done(Cb cb, final Out out) {
        if (cb == null) return;
        Util.ui(new Runnable() {
            public void run() {
                cb.onDone(out);
            }
        });
    }
}
