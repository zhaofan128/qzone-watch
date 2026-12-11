#!/bin/bash
# 构建 APK：aapt2 打包资源 → javac 编译 → d8 转 dex → zipalign → apksigner 签名
#
# 依赖：JDK 8+、Android SDK（build-tools + platform 必需）
# 指定 SDK 路径：export ANDROID_SDK_ROOT=/path/to/sdk
set -e

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"

# 自动挑选版本最高的 build-tools 与 platform
BT="$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"
BT="${BT%/}"
PLATFORM="$(ls -d "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1)"

if [ -z "$BT" ] || [ ! -x "$BT/aapt2" ]; then
  echo "找不到 build-tools，请先安装：sdkmanager \"build-tools;34.0.0\" \"platforms;android-34\""
  echo "当前 SDK 路径：$SDK"
  exit 1
fi
if [ -z "$PLATFORM" ]; then
  echo "找不到 android.jar，请先安装：sdkmanager \"platforms;android-34\""
  exit 1
fi

APP=app
OUT=build
NAME=QzoneWatch

cd "$(dirname "$0")"

rm -rf $OUT
mkdir -p $OUT/compiled $OUT/classes $OUT/dex $OUT/gen

echo "[1/6] 编译资源"
"$BT/aapt2" compile --dir $APP/res -o $OUT/compiled/res.zip

echo "[2/6] 链接资源与清单"
"$BT/aapt2" link \
  -o $OUT/base.apk \
  -I "$PLATFORM" \
  --manifest $APP/AndroidManifest.xml \
  -R $OUT/compiled/res.zip \
  -A $APP/assets \
  --java $OUT/gen \
  --min-sdk-version 24 \
  --target-sdk-version 34 \
  --auto-add-overlay

echo "[3/6] 编译 Java"
javac -source 8 -target 8 -encoding UTF-8 -nowarn -Xlint:-options \
  -classpath "$PLATFORM" \
  -d $OUT/classes \
  $(find $OUT/gen -name "*.java") \
  $(find $APP/src -name "*.java")

echo "[4/6] 转 dex"
"$BT/d8" --lib "$PLATFORM" --min-api 24 --output $OUT/dex \
  $(find $OUT/classes -name "*.class")

echo "[5/6] 组装 APK"
cp $OUT/base.apk $OUT/unsigned.apk
(cd $OUT && zip -q -j unsigned.apk dex/classes.dex)
"$BT/zipalign" -f 4 $OUT/unsigned.apk $OUT/aligned.apk

echo "[6/6] 签名"
if [ ! -f keystore.jks ]; then
  echo "      未找到 keystore.jks，生成一个自用调试密钥（勿用于正式发布）"
  keytool -genkeypair -keystore keystore.jks -alias qzonewatch \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass qzonewatch -keypass qzonewatch \
    -dname "CN=QzoneWatch, OU=Personal, O=Personal, L=Beijing, ST=Beijing, C=CN" > /dev/null 2>&1
fi

"$BT/apksigner" sign \
  --ks keystore.jks --ks-pass pass:qzonewatch --key-pass pass:qzonewatch \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out $NAME.apk $OUT/aligned.apk

"$BT/apksigner" verify --print-certs $NAME.apk | head -5
echo ""
ls -lh $NAME.apk
