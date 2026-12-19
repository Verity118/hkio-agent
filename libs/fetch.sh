#!/usr/bin/env bash
# 下载 Shizuku 官方 jar（api / provider / aidl / shared，版本 13.1.5）并解包成 libs/ 下的结构。
# 用法: ./libs/fetch.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VER="13.1.5"
BASE="https://repo1.maven.org/maven2/dev/rikka/shizuku"
for name in api provider aidl shared; do
  dir="$ROOT/libs/shizuku-$name"
  mkdir -p "$dir"
  if [ ! -f "$dir/classes.jar" ]; then
    echo "下载 $name $VER ..."
    python3 - "$BASE/$name/$VER/$name-$VER.aar" "$dir" <<'PY'
import sys, urllib.request, zipfile, os
url, out = sys.argv[1], sys.argv[2]
tmp = os.path.join(out, "artifact.aar")
urllib.request.urlretrieve(url, tmp)
zipfile.ZipFile(tmp).extract("classes.jar", out)
os.remove(tmp)
PY
  fi
done
# api / provider 的 classes.jar 会落在 libs/shizuku-api/classes.jar 这种位置
mkdir -p "$ROOT/libs/shizuku-aidl" "$ROOT/libs/shizuku-shared"
# 兼容旧的目录名：aidl.aar 解出的类放 shizuku-aidl，shared 放 shizuku-shared（同上已处理）
echo "完成：libs/shizuku-{api,provider,aidl,shared}/classes.jar"
