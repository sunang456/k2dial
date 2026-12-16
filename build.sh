#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${SDK:-$HOME/Android/Sdk}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
APP="$ROOT/app"
BUILD="$ROOT/build"
VERSION="${VERSION:-0.21.23}"
VERSION_CODE="${VERSION_CODE:-52}"

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/res"

echo "[1/6] 编译资源"
"$BT/aapt2" compile --dir "$APP/res" -o "$BUILD/res.zip"

echo "[2/6] 链接清单"
"$BT/aapt2" link -o "$BUILD/base.apk" \
  -I "$PLATFORM" \
  --manifest "$APP/AndroidManifest.xml" \
  -R "$BUILD/res.zip" \
  --java "$BUILD/gen" \
  --min-sdk-version 21 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION" \
  -A "$APP/assets" \
  --auto-add-overlay

echo "[3/6] 编译 Java"
find "$APP/src" "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
if ! javac -encoding UTF-8 -source 8 -target 8 -nowarn \
  -classpath "$PLATFORM" -d "$BUILD/classes" @"$BUILD/sources.txt"; then
  echo "JAVAC_FAILED"; exit 1
fi

echo "[4/6] d8 转 dex"
"$BT/d8" --lib "$PLATFORM" --min-api 21 --output "$BUILD/dex" $(find "$BUILD/classes" -name '*.class')

echo "[5/6] 打包对齐"
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
(cd "$BUILD" && zip -q -j unsigned.apk dex/classes.dex)
"$BT/zipalign" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

echo "[6/6] 签名"
# 签名材料一律不写死在脚本里，也不进仓库：
#   KS_PATH   密钥库路径（默认 $ROOT/k2dial.keystore，建议放在仓库外）
#   KS_PASS   密钥库口令（必填）
#   KS_KEY_PASS  私钥口令（可省略，默认同 KS_PASS）
#   KS_ALIAS  别名（默认 k2dial）
KS="${KS_PATH:-$ROOT/k2dial.keystore}"
KS_ALIAS="${KS_ALIAS:-k2dial}"
KS_KEY_PASS="${KS_KEY_PASS:-$KS_PASS}"
export KS_PASS KS_KEY_PASS

if [ -z "${KS_PASS:-}" ]; then
  echo "缺少 KS_PASS：请先设置签名口令环境变量，例如"
  echo "  export KS_PASS='你的口令'"
  echo "如需新建密钥库（仅首次，且不要提交到任何仓库）："
  echo "  keytool -genkeypair -keystore \"\$KS_PATH\" -alias k2dial -keyalg RSA -keysize 2048 \\"
  echo "    -validity 10000 -dname \"CN=Marvis K2Dial, OU=App, O=Marvis, C=CN\""
  exit 1
fi
if [ ! -f "$KS" ]; then
  echo "找不到密钥库：$KS（用 KS_PATH 指定路径）"; exit 1
fi

OUT="$ROOT/k2dial-$VERSION.apk"
"$BT/apksigner" sign --ks "$KS" --ks-key-alias "$KS_ALIAS" \
  --ks-pass env:KS_PASS --key-pass env:KS_KEY_PASS \
  --min-sdk-version 21 --out "$OUT" "$BUILD/aligned.apk"

"$BT/apksigner" verify --print-certs "$OUT" | head -6
ls -lh "$OUT"
echo "BUILD_OK $OUT"
