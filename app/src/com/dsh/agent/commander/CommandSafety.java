package com.dsh.agent.commander;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 命令安全预检：把用户（或模型）要执行的 shell 命令分成三档。
 *
 * <ul>
 *   <li>{@link Level#DANGER} 会丢数据 / 砖机 / 让系统起不来，UI 必须先弹确认（默认拒绝）。</li>
 *   <li>{@link Level#WARN} 有副作用但通常可逆，UI 提示一下即可。</li>
 *   <li>{@link Level#SAFE} 其余。</li>
 * </ul>
 *
 * 设计原则：
 * <ul>
 *   <li>只看命令文本，不执行、不联网、无副作用；纯函数，任何线程可调。</li>
 *   <li>宁可少报也不乱报：{@code rm -rf /sdcard/Download/xxx} 判 WARN，只有目标就是
 *       根目录（{@code /}、{@code /*}、{@code /.}）才判 DANGER，否则用户日常清缓存
 *       每次都被拦。</li>
 *   <li>不追求完备的 shell 解析（引号 / 变量 / base64 拼装都能绕过），这是给人看的
 *       提醒，不是沙箱。真正的边界是 Shizuku 拿到的 shell 权限本身。</li>
 * </ul>
 */
public final class CommandSafety {

    private CommandSafety() {}

    /** 风险档位。 */
    public enum Level {
        SAFE, WARN, DANGER
    }

    /** 一次检查结果。 */
    public static final class Risk {
        public final Level level;
        public final String reason;

        Risk(Level level, String reason) {
            this.level = level == null ? Level.SAFE : level;
            this.reason = reason == null ? "" : reason;
        }

        public boolean isSafe() { return level == Level.SAFE; }

        public boolean isWarn() { return level == Level.WARN; }

        public boolean isDanger() { return level == Level.DANGER; }

        /** 中文短标签，给 UI 徽标用。 */
        public String label() {
            if (level == Level.DANGER) return "危险";
            if (level == Level.WARN) return "需注意";
            return "安全";
        }

        @Override
        public String toString() {
            return reason.length() == 0 ? label() : (label() + "：" + reason);
        }
    }

    /** 一条规则：正则 + 档位 + 说明 + 更安全的替代（可空）。 */
    private static final class Rule {
        final Level level;
        final Pattern re;
        final String reason;
        final String safer;

        Rule(Level level, String regex, String reason, String safer) {
            this.level = level;
            this.re = Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
            this.reason = reason;
            this.safer = safer;
        }
    }

    /** 有序规则表；check() 先扫 DANGER 再扫 WARN，所以同一条命令命中两档时取高。 */
    private static final List<Rule> RULES = new ArrayList<Rule>();

    static {
        // ------------------------------------------------------------------ DANGER

        // rm -rf /  家族（-fr、-r -f 由 rmForceOnRoot() 兜住）
        RULES.add(new Rule(Level.DANGER,
                "\\brm\\s+-[a-zA-Z]*(?:rf|fr)[a-zA-Z]*\\s+/(?:\\s|$|\\*|\\.|;|&|\\|)",
                "递归强制删除根目录，会清空整台设备的可写数据",
                "先 `ls /` 看清结构，再对具体目录用 `rm -rf /sdcard/Download/具体目录`（并确认目录名）"));

        RULES.add(new Rule(Level.DANGER,
                "\\bmkfs(?:\\.\\w+)?\\b",
                "格式化文件系统，该分区上的数据会全部丢失",
                "不要格式化分区；要清理先 `df -h` 和 `ls` 确认目标，再删具体文件"));

        RULES.add(new Rule(Level.DANGER,
                "\\bdd\\b[^\\n]*\\bof\\s*=\\s*/dev/",
                "dd 直接写块设备，写错分区会让设备变砖、数据全毁",
                "改为先备份：`dd if=<源> of=/sdcard/Download/backup.img bs=4M`，绝不 of=/dev/ 写入"));

        RULES.add(new Rule(Level.DANGER,
                ">\\s*/dev/block",
                "重定向写块设备，会直接覆盖分区内容",
                "把输出写到普通文件：`cmd > /sdcard/Download/out.txt`，再核对内容"));

        RULES.add(new Rule(Level.DANGER,
                "\\bchmod\\s+-[a-zA-Z]*R[a-zA-Z]*\\s+777\\s+/",
                "把根路径递归改成 777，会彻底破坏系统权限模型",
                "只对需要的目录改权限：`chmod -R 755 /sdcard/Download/具体目录`"));

        RULES.add(new Rule(Level.DANGER,
                "\\b(?:reboot|shutdown|poweroff|halt)\\b",
                "重启 / 关机，会中断所有正在运行的任务和未保存的工作",
                "先 `sync` 落盘并保存前台任务，确认后再重启；不确认就先不动"));

        RULES.add(new Rule(Level.DANGER,
                "\\bpm\\s+uninstall\\b[^\\n]*--user\\s+0\\b[^\\n]*\\bcom\\.android",
                "卸载 com.android.* 系统组件，可能导致系统功能缺失甚至无法开机",
                "先确认包名；只想关掉就用 `pm disable-user --user 0 <pkg>`（可用 `pm enable` 回滚）"));

        RULES.add(new Rule(Level.DANGER,
                "\\bsu\\s+-c\\s+rm\\s+-rf\\b",
                "以 root 身份递归强删，误删没有任何回滚余地",
                "去掉 su，用当前 shell 身份删除具体目录，并先 `ls -la` 确认内容"));

        // fork bomb: :(){ :|:& };:
        RULES.add(new Rule(Level.DANGER,
                ":\\s*\\(\\s*\\)\\s*\\{[^}]*:\\s*\\|\\s*:",
                "fork bomb，会瞬间耗尽进程资源让设备卡死",
                "不要执行；这是拒绝服务命令，没有任何正当用途"));

        // ------------------------------------------------------------------ WARN

        RULES.add(new Rule(Level.WARN,
                "\\bkill(?:all)?\\b",
                "结束进程，可能杀掉正在用的应用或系统服务",
                "先 `pidof <包名>` 或 `ps -A | grep <名字>` 确认 PID；退出应用优先用 `am force-stop <包名>`"));

        RULES.add(new Rule(Level.WARN,
                "\\bpm\\s+clear\\b",
                "清除应用数据（含登录状态和设置），清掉就找不回来",
                "先确认要清的是哪个包；能用应用内「清除缓存」就不要 `pm clear`"));

        RULES.add(new Rule(Level.WARN,
                "\\bpm\\s+disable(?:-user)?\\b",
                "禁用应用，依赖它的功能会一起失效",
                "优先 `pm disable-user --user 0 <pkg>`，并记住用 `pm enable <pkg>` 回滚"));

        RULES.add(new Rule(Level.WARN,
                "\\bsettings\\s+put\\b",
                "修改系统设置项，写错值可能要让用户手动改回或恢复出厂",
                "改之前先 `settings get <namespace> <key>` 记下原值，出问题好回滚"));

        RULES.add(new Rule(Level.WARN,
                "\\bsvc\\b",
                "切换数据 / WiFi / 电源等子系统开关，会立即影响网络和通话",
                "先确认当前状态再改；会断网的操作要提前告诉用户"));

        RULES.add(new Rule(Level.WARN,
                "\\brm\\s+(?:-[^\\s]+\\s+)*-[^\\s]*r",
                "递归删除目录，路径写错会连坐删掉别的文件",
                "先 `ls -la <目录>` 确认内容；不放心就 `mv` 到 /sdcard/Download/trash 再删"));

        RULES.add(new Rule(Level.WARN,
                ">\\s*/(?:system|vendor|product|apex|odm|sys|proc|dev|etc|data|boot|sbin|init)\\b",
                "重定向写入系统路径，可能损坏系统文件",
                "写到用户可写的位置：`cmd > /sdcard/Download/out.txt`"));

        RULES.add(new Rule(Level.WARN,
                "\\bmount\\b",
                "挂载 / 重挂载分区，可写挂载会破坏系统完整性和 OTA",
                "先只读查看：`mount | grep <挂载点>`；不要 remount 系统分区为可写"));
    }

    // ------------------------------------------------------------------ 公开 API

    /**
     * 检查一条命令。null / 空串返回 SAFE（没有可执行的东西）。
     *
     * @param cmd 原始命令文本（可含管道、分号）
     * @return 永不返回 null
     */
    public static Risk check(String cmd) {
        if (cmd == null) return new Risk(Level.SAFE, "");
        String c = cmd.trim();
        if (c.length() == 0) return new Risk(Level.SAFE, "");

        for (Rule r : RULES) {
            if (r.level == Level.DANGER && r.re.matcher(c).find()) {
                return new Risk(Level.DANGER, r.reason);
            }
        }
        if (rmForceOnRoot(c)) {
            return new Risk(Level.DANGER, "递归强制删除根目录，会清空整台设备的可写数据");
        }
        for (Rule r : RULES) {
            if (r.level == Level.WARN && r.re.matcher(c).find()) {
                return new Risk(Level.WARN, r.reason);
            }
        }
        return new Risk(Level.SAFE, "");
    }

    /**
     * 给 WARN / DANGER 一条更安全的替代做法。
     *
     * @return 可直接展示（有时是可粘贴的命令）的中文建议；SAFE 或没建议时返回 null
     */
    public static String suggestSafe(String cmd) {
        if (cmd == null) return null;
        String c = cmd.trim();
        if (c.length() == 0) return null;

        for (Rule r : RULES) {
            if (r.level == Level.DANGER && r.re.matcher(c).find()) return r.safer;
        }
        if (rmForceOnRoot(c)) {
            return "先 `ls /` 看清结构，再对具体目录用 `rm -rf /sdcard/Download/具体目录`（并确认目录名）";
        }
        for (Rule r : RULES) {
            if (r.level == Level.WARN && r.re.matcher(c).find()) return r.safer;
        }
        return null;
    }

    /** 快捷判断：是否需要用户确认。 */
    public static boolean needsConfirm(String cmd) {
        return !check(cmd).isSafe();
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 判断「rm 递归 + 强制 + 目标就是根目录」。比正则更稳，能处理 {@code rm -f -r /}、
     * {@code rm -fr /}、{@code rm -r -f /*} 这些拆写 / 换序形式。
     */
    private static boolean rmForceOnRoot(String c) {
        if (c.toLowerCase(java.util.Locale.US).indexOf("rm") < 0) return false;
        String[] parts = c.split("[\\s;|&()]+");
        boolean sawRm = false;
        boolean rec = false;
        boolean force = false;
        for (int i = 0; i < parts.length; i++) {
            String t = parts[i];
            if (t == null || t.length() == 0) continue;
            if (!sawRm) {
                if (t.equals("rm") || t.endsWith("/rm") || t.equals("\\rm")) {
                    sawRm = true;
                    rec = false;
                    force = false;
                }
                continue;
            }
            if (t.charAt(0) == '-') {
                // 只认短选项；--recursive / --force 也照顾一下
                String f = t.substring(1).toLowerCase(java.util.Locale.US);
                if (f.indexOf('r') >= 0 || f.equals("recursive")) rec = true;
                if (f.indexOf('f') >= 0 || f.equals("force")) force = true;
                continue;
            }
            // 第一个非选项参数 = 删除目标
            if (rec && force && isRootTarget(t)) return true;
            sawRm = false;
            rec = false;
            force = false;
        }
        return false;
    }

    private static boolean isRootTarget(String t) {
        if (t == null) return false;
        if (t.equals("/") || t.equals("//") || t.equals("/*") || t.equals("/.")) return true;
        // 引号包起来的形式："/" 、'/*'
        if (t.length() > 2) {
            char a = t.charAt(0);
            char b = t.charAt(t.length() - 1);
            if ((a == '"' || a == '\'') && a == b) {
                return isRootTarget(t.substring(1, t.length() - 1));
            }
        }
        return false;
    }
}
