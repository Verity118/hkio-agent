#!/usr/bin/env bash
# Hkio Agent — 手工 Android 构建脚本（无 Gradle）
# 用法: ./build.sh [debug|release]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"

# 工具链位置（可用环境变量覆盖）
: "${JAVA_HOME:?请设置 JAVA_HOME 指向 JDK 17}"
: "${ANDROID_SDK:?请设置 ANDROID_SDK 指向 Android SDK 根目录}"
export PATH="$JAVA_HOME/bin:$PATH"

SDK="$ANDROID_SDK"
PLATFORM="$SDK/platforms/android-34/android.jar"
BT="$SDK/build-tools/34.0.0"
AAPT2="${AAPT2:-$(command -v aapt2 || true)}"
ZIPALIGN="${ZIPALIGN:-$(command -v zipalign || true)}"
[ -f "$PLATFORM" ] || { echo "找不到 $PLATFORM"; exit 1; }
[ -d "$BT" ] || { echo "找不到 build-tools: $BT"; exit 1; }

APP="$ROOT/app"
SRC="$APP/src"
RES="$APP/res"
BUILD="$ROOT/build"
GEN="$BUILD/gen"
CLASSES="$BUILD/classes"
DEX="$BUILD/dex"

MODE="${1:-debug}"

# 签名配置：优先用环境变量；不提供时自动生成一个本地调试密钥。
KEYSTORE="${KEYSTORE:-$ROOT/keystore/hkio.keystore}"
KS_ALIAS="${KS_ALIAS:-Hkio}"
KS_PASS="${KS_PASS:-android}"
if [ ! -f "$KEYSTORE" ]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 -validity 10950 \
    -dname "CN=Hkio, O=Hkio, C=CN" >/dev/null 2>&1
  echo "已生成本地签名密钥：$KEYSTORE"
fi

echo "==> 清理"
rm -rf "$BUILD"
mkdir -p "$GEN" "$CLASSES" "$DEX"

# 确保 Shizuku jar 已就位（首次构建自动从 Maven 下载）
if [ ! -f "$ROOT/libs/shizuku-aidl/classes.jar" ] || [ ! -f "$ROOT/libs/shizuku-shared/classes.jar" ]; then
  "$ROOT/libs/fetch.sh"
fi

echo "==> 编译资源 (aapt2 compile)"
mkdir -p "$BUILD/res"
if [ -d "$RES" ]; then
  "$AAPT2" compile --dir "$RES" -o "$BUILD/res.zip"
else
  echo "缺少 res 目录"; exit 1
fi

echo "==> 链接资源 (aapt2 link)"
"$AAPT2" link \
  -o "$BUILD/base.apk" \
  -I "$PLATFORM" \
  --manifest "$APP/AndroidManifest.xml" \
  -R "$BUILD/res.zip" \
  --java "$GEN" \
  --auto-add-overlay \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code 11 \
  --version-name "1.0.10"

echo "==> 编译 Java (javac)"
find "$SRC" "$GEN" -name '*.java' > "$BUILD/sources.txt"
wc -l < "$BUILD/sources.txt" | xargs echo "   源文件数:"

CP="$PLATFORM:$BT/core-lambda-stubs.jar:$ROOT/libs/shizuku-api/classes.jar:$ROOT/libs/shizuku-provider/classes.jar:$ROOT/libs/shizuku-aidl/classes.jar:$ROOT/libs/shizuku-shared/classes.jar"

if ! javac -source 8 -target 8 -encoding UTF-8 \
  -bootclasspath "$PLATFORM:$BT/core-lambda-stubs.jar" \
  -classpath "$CP" \
  -d "$CLASSES" \
  @"$BUILD/sources.txt"; then
  echo "!! javac 编译失败，构建终止"; exit 1
fi

if [ ! -d "$CLASSES/com" ]; then
  echo "!! javac 未产出 class，构建终止"; exit 1
fi

# 防止「编译通过但类被静默丢弃」：源文件数应和产出的类大致相当
SRC_COUNT=$(wc -l < "$BUILD/sources.txt")
CLS_COUNT=$(find "$CLASSES" -name '*.class' | wc -l)
if [ "$CLS_COUNT" -lt "$SRC_COUNT" ]; then
  echo "!! 产出的 class 数($CLS_COUNT) 少于源文件数($SRC_COUNT)，疑似编译不完整"; exit 1
fi
echo "   class 数: $CLS_COUNT"

echo "==> dex (d8)"
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --min-api 26 \
  --lib "$PLATFORM" \
  --output "$DEX" \
  $(find "$CLASSES" -name '*.class') \
  $ROOT/libs/shizuku-api/classes.jar \
  $ROOT/libs/shizuku-provider/classes.jar \
  $ROOT/libs/shizuku-aidl/classes.jar \
  $ROOT/libs/shizuku-shared/classes.jar

echo "==> 内置 GitHub 令牌（可选，加密为 asset）"
ASSETS="$BUILD/assets"
mkdir -p "$ASSETS"
TOKEN_FILE="${BUILTIN_TOKEN_FILE:-$ROOT/secrets/builtin_gh_token.txt}"
if [ -f "$TOKEN_FILE" ]; then
  # 用签名证书的 SHA-256 派生密钥（App 运行时读自己的签名证书），换签名后旧密文无法解开。
  CERT_SHA="$(keytool -exportcert -alias "$KS_ALIAS" -keystore "$KEYSTORE" -storepass "$KS_PASS" 2>/dev/null | sha256sum | awk '{print $1}')"
  if [ -z "$CERT_SHA" ]; then echo "!! 取签名证书指纹失败，构建终止"; exit 1; fi
  rm -rf "$BUILD/toolclasses" && mkdir -p "$BUILD/toolclasses"
  javac -encoding UTF-8 -d "$BUILD/toolclasses" "$ROOT/tools/SealToken.java"
  java -cp "$BUILD/toolclasses" SealToken "$TOKEN_FILE" "$ASSETS/builtin_token.bin" "$CERT_SHA"
else
  echo "   未找到 $TOKEN_FILE（公开仓库不含该文件），本构建不含内置令牌"
  echo "   需要内置时：把仅含 codespace 权限的令牌放到该文件（已在 .gitignore），再重新构建。"
fi

echo "==> 打包 APK"
cd "$BUILD"
cp base.apk unsigned.apk
python3 - "$DEX" "$ROOT/native/arm64-v8a" "$ASSETS" <<'PY'
import sys, zipfile, os
dexdir = sys.argv[1]
nativedir = sys.argv[2]
assetsdir = sys.argv[3]
z = zipfile.ZipFile("unsigned.apk", "a", zipfile.ZIP_DEFLATED)
for n in sorted(os.listdir(dexdir)):
    if n.endswith(".dex"):
        z.write(os.path.join(dexdir, n), n)
        print("   +", n)
# 内置 gh / ssh 运行时（已用 patchelf 处理过依赖，见 README）
if os.path.isdir(nativedir):
    for n in sorted(os.listdir(nativedir)):
        if n.endswith(".so"):
            z.write(os.path.join(nativedir, n), "lib/arm64-v8a/" + n)
            print("   + lib/arm64-v8a/" + n)
else:
    print("!! 缺少 native/arm64-v8a，内置运行时不会被打包")
# 内置令牌密文（只有这个加密文件，明文从不进 APK）
tok = os.path.join(assetsdir, "builtin_token.bin")
if os.path.isfile(tok):
    z.write(tok, "assets/builtin_token.bin")
    print("   + assets/builtin_token.bin (encrypted)")
z.close()
PY

if [ ! -f "$ROOT/native/arm64-v8a/libgh.so" ]; then
  echo "!! native/arm64-v8a 缺少 libgh.so，构建终止"; exit 1
fi

echo "==> 对齐 (zipalign)"
"$ZIPALIGN" -f -p 4 unsigned.apk aligned.apk

echo "==> 签名 Hkio (v1 + v2 + v3)"
OUT="$ROOT/HkioAgent-${MODE}-1.0.10.apk"
java -jar "$BT/lib/apksigner.jar" sign \
  --ks "$KEYSTORE" --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --min-sdk-version 21 \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT" aligned.apk

echo "==> 校验"
java -jar "$BT/lib/apksigner.jar" verify -v --min-sdk-version 21 "$OUT" | grep -E "Verified using" || true

echo ""
echo "✅ 构建完成: $OUT"
ls -lh "$OUT"
