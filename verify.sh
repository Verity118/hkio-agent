#!/usr/bin/env bash
# 静态自检：不需要磁运转，只检查 APK 结构是否可安装
set -uo pipefail
export JAVA_HOME="${JAVA_HOME:-/root/jdk}"
export PATH="$JAVA_HOME/bin:$PATH"
APK="${1:-/root/agentapk/HkioAgent-debug-1.0.0.apk}"
BT=/root/android-sdk/android-14
AAPT2=/usr/bin/aapt2

fail=0
ok()   { echo "  ✅ $1"; }
bad()  { echo "  ❌ $1"; fail=$((fail+1)); }
warn() { echo "  ⚠️  $1"; }

echo "== 检查 $APK =="
[ -f "$APK" ] || { echo "APK 不存在"; exit 1; }

# 1. 结构
python3 - "$APK" <<'PY'
import sys, zipfile
apk = sys.argv[1]
z = zipfile.ZipFile(apk)
n = z.namelist()
need = ["AndroidManifest.xml", "resources.arsc", "classes.dex"]
miss = [x for x in need if x not in n]
print(("  ❌ 缺少: " + ", ".join(miss)) if miss else "  ✅ 核心文件齐全 (manifest/arsc/dex)")
bad_ = z.testzip()
print("  ❌ 压缩包损坏: " + str(bad_)) if bad_ else print("  ✅ 压缩包完整")
dex = [x for x in n if x.endswith(".dex")]
print("  ✅ dex 数量: %d" % len(dex))
PY

# 2. 清单
echo "== 清单 =="
BADGING="$($AAPT2 dump badging "$APK" 2>/dev/null)"
echo "$BADGING" | grep -q "package: name='com.dsh.agent'" && ok "包名 com.dsh.agent" || bad "包名不对"
echo "$BADGING" | grep -q "sdkVersion:'26'" && ok "minSdk 26" || warn "minSdk 与预期不同"
echo "$BADGING" | grep -q "launchable-activity: name='com.dsh.agent.ui.MainActivity'" && ok "启动 Activity 存在" || bad "没有可启动的 Activity"
echo "$BADGING" | grep -q "android.permission.INTERNET" && ok "INTERNET 权限" || bad "缺少 INTERNET"
echo "$BADGING" | grep -q "moe.shizuku.manager.permission.API_V23" && ok "Shizuku 权限声明" || bad "缺少 Shizuku 权限"

# 3. 签名
echo "== 签名 =="
VER="$(java -jar "$BT/lib/apksigner.jar" verify -v --min-sdk-version 21 --print-certs "$APK" 2>&1)"
echo "$VER" | grep -q "v1 scheme (JAR signing): true" && ok "v1 签名" || bad "v1 签名缺失"
echo "$VER" | grep -q "v2 scheme (APK Signature Scheme v2): true" && ok "v2 签名" || bad "v2 签名缺失"
echo "$VER" | grep -q "v3 scheme (APK Signature Scheme v3): true" && ok "v3 签名" || bad "v3 签名缺失"
echo "$VER" | grep -q "Signer #1 certificate DN: CN=Hkio" && ok "签名名 Hkio" || warn "签名 DN 不是 Hkio"

# 4. 组件完整性：manifest 里引用的类是否真的在 dex 里
echo "== 组件类 =="
for cls in com.dsh.agent.core.App com.dsh.agent.ui.MainActivity com.dsh.agent.ui.ModelEditActivity; do
  path="$(echo "$cls" | tr '.' '/').class"
  if python3 - "$APK" "$cls" <<'PY'
import sys, zipfile, re
apk, cls = sys.argv[1], sys.argv[2]
z = zipfile.ZipFile(apk)
data = b"".join(z.read(n) for n in z.namelist() if n.endswith(".dex"))
sys.exit(0 if cls.replace(".", "/").encode() in data else 1)
PY
  then ok "$cls"; else bad "$cls 不在 dex 中"; fi
done

# 5. 内置 gh/ssh 运行时
echo "== 内置运行时 =="
NAT_CHECK=$(python3 - "$APK" <<'PY'
import sys, zipfile
z = zipfile.ZipFile(sys.argv[1])
names = {n: z.getinfo(n) for n in z.namelist()}
rebuild = ["libgh.so", "libssh.so", "libsshkeygen.so", "libghio_crypto.so", "libghio_ssl.so",
           "libldns.so", "libghio_gssapi_krb5.so", "libghio_krb5.so", "libghio_k5crypto.so",
           "libghio_krb5support.so", "libghio_com_err.so", "libghio_z.so",
           "libandroid-support.so", "libandroid-glob.so", "libghio_resolv_wrapper.so"]
have = set()
for n, i in names.items():
    if n.startswith("lib/arm64-v8a/") and n.endswith(".so"):
        have.add(n.rsplit("/", 1)[1])
missing = [x for x in rebuild if x not in have]
print(("  ✅ 内置运行时库齐全 (%d 个)" % len(have)) if not missing
      else "  ❌ 内置运行时缺少: " + ", ".join(missing))
# 确认 libgh.so / libssh.so 是 aarch64 ELF 且带 $ORIGIN
import struct
for nm in ("libgh.so", "libssh.so", "libsshkeygen.so"):
    key = "lib/arm64-v8a/" + nm
    if key not in names:
        continue
    raw = z.read(key)[:64]
    okelf = raw[:4] == b"\x7fELF" and raw[4] == 2 and struct.unpack("<H", raw[18:20])[0] == 183
    print(("  ✅ %s 是 aarch64 ELF" % nm) if okelf else ("  ❌ %s 不是 aarch64 ELF" % nm))
PY
)
echo "$NAT_CHECK"
echo "$NAT_CHECK" | grep -q "❌" && fail=$((fail+1)) || true

# 6. 内置令牌（只检查“有加密密文、没有明文”，绝不读/打印令牌）
echo "== 内置令牌 =="
python3 - "$APK" "$(cd "$(dirname "$0")" && pwd)" <<'PY'
import sys, zipfile, re, os
z = zipfile.ZipFile(sys.argv[1])
root = sys.argv[2]
names = z.namelist()
asset = 'assets/builtin_token.bin'
if asset in names:
    data = z.read(asset)
    print("  ✅ 内置令牌密文存在（%d 字节，加密）" % len(data))
    if data[:5] == b'HKIO1' and len(data) >= 45:
        print("  ✅ 密文格式有效（HKIO1 + salt + iv + GCM）")
    else:
        print("  ❌ 内置令牌密文格式不对")
    found = []
    pat = re.compile(rb'gh[pousr]_[A-Za-z0-9_]{20,}')
    # 内置运行时库里有 Go 压缩字符串造成的 “ghp_” 误报，按下面的精确值判断；
    # 其余（dex/文本/资源）仍做通用模式扫描。
    for n in names:
        if n == asset or n.startswith('lib/'):
            continue
        if n.endswith(('.dex', '.bin', '.txt', '.xml', '.json', '.arsc')):
            try:
                if pat.search(z.read(n)):
                    found.append(n)
            except Exception:
                pass
    # 若本机有构建用的令牌文件，确认它的原文（含前缀）不在 APK 任何位置
    tokfile = os.path.join(root, 'secrets', 'builtin_gh_token.txt')
    if os.path.isfile(tokfile):
        tok = open(tokfile, 'rb').read().strip()
        if tok:
            for n in names:
                try:
                    if tok in z.read(n):
                        found.append(n)
                except Exception:
                    pass
    if found:
        print("  ❌ 明文令牌出现在: " + ", ".join(found[:5]))
    else:
        print("  ✅ APK 里没有明文 GitHub 令牌")
else:
    print("  ⚠️  这个构建没有内置令牌（assets/builtin_token.bin 不存在）")
PY

echo ""
if [ "$fail" -eq 0 ]; then echo "全部通过 ✅"; else echo "有 $fail 项未通过 ❌"; fi
exit "$fail"
