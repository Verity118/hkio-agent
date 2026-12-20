package com.dsh.agent.ui;

import android.content.Context;

import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.shizuku.Shell;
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
 * <p>注意：这要求本机 shell（Shizuku / Root / 普通权限）里能找到 {@code gh} 和 {@code ssh}。
 * App 自身运行在 Android 侧；如果设备上只有 Termux 里的 gh，需要把它的 bin 目录放进 PATH
 * （见 {@link #start} 里的候选路径）。找不到时会把明确原因显示在输出里，不会假装成功。</p>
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

        // gh 的凭据：优先用更新设置里的第一个 GitHub 令牌；没有就留空，让本机 gh 用自己登录的账号。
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

        // gh 需要可写的 $HOME 来保存 .ssh/自动生成的密钥，以及一个包含 gh 的 PATH。
        String home = "";
        try {
            home = new File(ctx.getFilesDir(), "gh-home").getAbsolutePath();
            File ssh = new File(home, ".ssh");
            if (!ssh.exists()) ssh.mkdirs();
            try {
                ssh.setReadable(true, true);
                ssh.setWritable(true, true);
                ssh.setExecutable(true, true);
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Log.e(TAG, "准备 gh HOME 失败", t);
        }

        // 继承当前进程的环境（保留 ANDROID_* / TMPDIR 等），只覆盖 gh 需要的几项。
        java.util.Map<String, String> envMap = new java.util.LinkedHashMap<String, String>();
        try {
            java.util.Map<String, String> current = System.getenv();
            if (current != null) envMap.putAll(current);
        } catch (Throwable t) {
            Log.e(TAG, "读取当前环境失败", t);
        }
        envMap.put("PATH", buildPath());
        envMap.put("LANG", "C.UTF-8");
        envMap.put("TERM", "dumb");
        envMap.put("GH_PAGER", "cat");
        envMap.put("GH_NO_UPDATE_NOTIFIER", "1");
        envMap.put("GH_PROMPT_DISABLED", "1");
        if (home.length() > 0) envMap.put("HOME", home);
        if (token.length() > 0) envMap.put("GH_TOKEN", token);
        List<String> envList = new ArrayList<String>();
        for (java.util.Map.Entry<String, String> e : envMap.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                envList.add(e.getKey() + "=" + e.getValue());
            }
        }
        final String[] env = envList.toArray(new String[envList.size()]);

        // 动态选一个可写的 HOME：Shizuku（shell 用户）不能写应用私有目录，就退到 /data/local/tmp；
        // 普通权限（应用自己）可以写应用目录，/data/local/tmp 又通常不可写。
        String prelude = "if [ ! -w \"$HOME\" ]; then "
                + "for h in /data/local/tmp/hkio-gh-home /data/local/tmp /tmp; do "
                + "mkdir -p \"$h\" 2>/dev/null && [ -w \"$h\" ] && { export HOME=\"$h\"; break; }; "
                + "done; fi; "
                + "mkdir -p \"$HOME/.ssh\" 2>/dev/null; chmod 700 \"$HOME/.ssh\" 2>/dev/null; ";
        final String cmd = prelude
                + "if ! command -v gh >/dev/null 2>&1; then echo GH_NOT_FOUND; exit 127; fi; "
                + "if ! command -v ssh >/dev/null 2>&1; then echo SSH_NOT_FOUND; exit 127; fi; "
                + buildRemoteCommand(cs);

        if (cb != null) cb.onLine("[engine] 通过 gh codespace ssh 连接码空间 " + cs + " …");

        final Job job = new Job();
        runAttempt(cmd, env, token, cb, job, 0);
        return job;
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
                                   final Cb cb, final Job job, final int attempt) {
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
                    runAttempt(cmd, env, token, cb, job, 1);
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
                if (text.contains("GH_NOT_FOUND")) {
                    extra = "\n\n本机 shell 里找不到 gh 命令（App 的 Shell 运行在 Android 环境，不是 Ubuntu）。"
                            + "本机搜索了系统 PATH、/data/local/tmp 和 Termux 的 bin 目录。"
                            + "请把可用的 gh 放到这些位置之一，或确认 Shizuku/Root 已开启。";
                } else if (text.contains("SSH_NOT_FOUND")) {
                    extra = "\n\n本机 shell 里找不到 ssh 命令；gh codespace ssh 需要 ssh 客户端。";
                } else if (text.contains("DSH_NOT_INSTALLED")) {
                    extra = "\n\n码空间里没有安装 dsh：在码空间终端执行 npm install -g @deepseek-ai/dsh。";
                } else if (isTransient(text)) {
                    extra = "\n\n连接码空间超时或中断（gh codespace ssh），已自动重试一次仍失败；请再点一次「连接公共 DSH」重试。";
                }
                if (code != 0 && !text.contains("DSH_START_FAILED") && !text.contains("DSH_NOT_INSTALLED")
                        && !text.contains("GH_NOT_FOUND") && !text.contains("SSH_NOT_FOUND")
                        && !isTransient(text)) {
                    extra = extra + "\n\n可检查：GitHub 令牌是否有 codespace 权限；gh 是否已登录（gh auth login）；"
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
            Shell.execAsync(cmd, env, 420, shellCb);
        } catch (Throwable t) {
            Log.e(TAG, "启动引擎失败", t);
            done(cb, new Out(false, null, "启动失败：" + t.getMessage(), Shell.CODE_NO_BACKEND));
        }
    }

    /** 候选 PATH：系统目录 + Termux 常见目录（App 自身的 Shell 通常只有系统 PATH）。 */
    private static String buildPath() {
        return "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
                + ":/system/bin:/system/xbin:/vendor/bin"
                + ":/data/local/tmp"
                + ":/data/data/com.termux/files/usr/bin"
                + ":/data/user/0/com.termux/files/usr/bin";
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
