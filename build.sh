#!/usr/bin/env bash
# 双开空间 手工构建脚本：aapt2 + javac + d8 + zipalign + apksigner，不依赖 Gradle。
# 前置：JDK 17（JAVA_HOME，默认 ~/tools/jdk17）、Android SDK（ANDROID_HOME，默认 ~/tools/android-sdk，
#       需含 platforms/android-34 与 build-tools/34.0.0）。
set -euo pipefail
export LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}"

cd "$(dirname "$0")"
PROJECT_DIR="$(pwd)"
JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk17}"
ANDROID_HOME="${ANDROID_HOME:-$HOME/tools/android-sdk}"
BUILD_TOOLS="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
export JAVA_HOME ANDROID_HOME
export PATH="$JAVA_HOME/bin:$PATH"
# 构建机内存有限时限制 JVM 堆，避免 OOM。
export _JAVA_OPTIONS="${_JAVA_OPTIONS:--Xmx512m}"

KEYSTORE="$PROJECT_DIR/dualspace.keystore"
KEY_ALIAS="dualspace"
# 自签名密钥（类似 debug 签名）。后续更新必须用同一把密钥，否则无法覆盖安装。
KEY_PASS="${KEY_PASS:-dualspace}"

BUILD="$PROJECT_DIR/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

echo "==> 编译资源"
"$BUILD_TOOLS/aapt2" compile --dir res -o "$BUILD/res.zip"

echo "==> 链接资源、生成未签名 APK"
"$BUILD_TOOLS/aapt2" link \
    -o "$BUILD/unsigned.apk" \
    -I "$ANDROID_JAR" \
    --manifest AndroidManifest.xml \
    --java "$BUILD/gen" \
    "$BUILD/res.zip"

echo "==> 编译 Java 源码"
find src "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
javac -Xlint:all -encoding UTF-8 -source 8 -target 8 \
    -bootclasspath "$ANDROID_JAR" \
    -d "$BUILD/classes" \
    @"$BUILD/sources.txt"

echo "==> 生成 classes.dex"
# shellcheck disable=SC2046
"$BUILD_TOOLS/d8" --lib "$ANDROID_JAR" --min-api 28 \
    --output "$BUILD/dex" \
    $(find "$BUILD/classes" -name '*.class')

echo "==> 把 dex 装入 APK"
python3 - "$BUILD/unsigned.apk" "$BUILD/dex/classes.dex" <<'PY'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, "a", zipfile.ZIP_DEFLATED) as z:
    z.write(dex, "classes.dex")
PY

echo "==> zipalign"
"$BUILD_TOOLS/zipalign" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
    echo "==> 生成自签名密钥 $KEYSTORE"
    keytool -genkeypair -v \
        -keystore "$KEYSTORE" \
        -alias "$KEY_ALIAS" \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass "$KEY_PASS" -keypass "$KEY_PASS" \
        -dname "CN=DualSpace, O=yibo, C=CN"
fi

echo "==> 签名"
"$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KEY_PASS" \
    --key-pass "pass:$KEY_PASS" \
    --v1-signing-enabled false \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --v4-signing-enabled false \
    --out "$PROJECT_DIR/双开空间.apk" \
    "$BUILD/aligned.apk"

echo "==> 校验签名"
"$BUILD_TOOLS/apksigner" verify --verbose "$PROJECT_DIR/双开空间.apk"

"$BUILD_TOOLS/aapt2" dump badging "$PROJECT_DIR/双开空间.apk" > "$BUILD/badging.txt"
head -5 "$BUILD/badging.txt"
ls -lh "$PROJECT_DIR/双开空间.apk"
echo "构建完成：$PROJECT_DIR/双开空间.apk"
