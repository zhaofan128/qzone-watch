#!/bin/bash
# 构建 APK：aapt 打包资源 → javac 编译 → d8 转 dex → apksigner 签名
#
# 依赖：JDK 8+、Android SDK（build-tools 里的 d8.jar / apksigner.jar + platform 的 android.jar）
# 指定 SDK 路径：export ANDROID_SDK_ROOT=/path/to/sdk
#
# 说明：这里用 `aapt`（v1）而不是 `aapt2` 打资源。
# aapt2 在 Android SDK 里是预编译的 x86-64 二进制，在 ARM 机器（不少云主机、
# Termux、树莓派、以及 CI 的 arm runner）上直接跑不起来，报
# "cannot execute: required file not found"。
# aapt v1 的功能对这个小项目完全够用（清单 + 几个资源 + assets），
# 而 Debian/Ubuntu 的 `aapt` 包是按本机架构编译的，装上就能用。
# 构建脚本会先找 aapt2，跑不动再退回 aapt，两边都支持。
set -e

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"

BT="$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"
BT="${BT%/}"
PLATFORM="$(ls -d "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1)"

if [ -z "$BT" ] || [ ! -d "$BT" ]; then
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
mkdir -p $OUT/classes $OUT/dex $OUT/gen

# ---- 选打包器：aapt2 能跑就用它，否则用 aapt v1 ----
PACKAGER=""
if [ -x "$BT/aapt2" ] && "$BT/aapt2" version > /dev/null 2>&1; then
  PACKAGER="aapt2"
elif command -v aapt > /dev/null 2>&1; then
  PACKAGER="aapt"
elif [ -x "$BT/aapt" ] && "$BT/aapt" version > /dev/null 2>&1; then
  PACKAGER="$BT/aapt"
fi

if [ -z "$PACKAGER" ]; then
  echo "找不到可用的资源打包工具。"
  echo "  aapt2 在非 x86-64 机器上无法执行，请装 aapt："
  echo "    Debian/Ubuntu:  sudo apt-get install -y aapt"
  echo "    Termux:         pkg install aapt"
  exit 1
fi
echo "      资源打包器：$PACKAGER"

echo "[1/5] 打包资源与清单"
if [ "$PACKAGER" = "aapt2" ]; then
  "$BT/aapt2" compile --dir $APP/res -o $OUT/compiled.zip
  "$BT/aapt2" link \
    -o $OUT/base.apk \
    -I "$PLATFORM" \
    --manifest $APP/AndroidManifest.xml \
    -R $OUT/compiled.zip \
    -A $APP/assets \
    --java $OUT/gen \
    --min-sdk-version 24 \
    --target-sdk-version 34 \
    --auto-add-overlay
else
  AAPT_BIN="$PACKAGER"
  if [ "$PACKAGER" = "aapt" ]; then
    AAPT_BIN="$(command -v aapt)"
  fi
  "$AAPT_BIN" package -f -m \
    -J $OUT/gen \
    -M $APP/AndroidManifest.xml \
    -S $APP/res \
    -A $APP/assets \
    -I "$PLATFORM" \
    --min-sdk-version 24 \
    --target-sdk-version 34 \
    -F $OUT/base.apk
fi

echo "[2/5] 编译 Java"
# 找 javac：优先系统 javac；只有 JRE 时退回 javac.sh（走 jdk.compiler 模块）
if command -v javac > /dev/null 2>&1; then
  JAVAC="javac"
elif java -m jdk.compiler/com.sun.tools.javac.Main -version > /dev/null 2>&1; then
  JAVAC="bash $(pwd)/javac.sh"
  echo "      没有 javac 可执行文件，改用 jdk.compiler 模块"
else
  echo "找不到 Java 编译器：请安装 JDK（apt install openjdk-17-jdk-headless）"
  exit 1
fi

# 先收集源文件列表：aapt 刚生成的 R.java 也要算进来
SRCS="$(find $OUT/gen -name '*.java' 2>/dev/null) $(find $APP/src -name '*.java' 2>/dev/null)"
if [ -z "$(echo $SRCS | tr -d ' ')" ]; then
  echo "没有找到 Java 源文件"
  exit 1
fi

$JAVAC -source 8 -target 8 -encoding UTF-8 -nowarn -Xlint:-options \
  -classpath "$PLATFORM" \
  -d $OUT/classes \
  $SRCS

echo "[3/5] 转 dex"
"$BT/d8" --lib "$PLATFORM" --min-api 24 --output $OUT/dex \
  $(find $OUT/classes -name "*.class")

echo "[4/5] 组装 APK"
cp $OUT/base.apk $OUT/unsigned.apk
# 把 classes.dex 塞进 APK 根目录。
# 优先用 zip 命令；很多精简环境没有它，就用 Python 的 zipfile 重写一遍，
# 效果一样（zip 格式允许直接追加条目）。
if command -v zip > /dev/null 2>&1; then
  (cd $OUT && zip -q -j unsigned.apk dex/classes.dex)
else
  python3 - "$OUT/unsigned.apk" "$OUT/dex/classes.dex" <<'PYAPPEND'
import sys, zipfile, shutil
apk, dex = sys.argv[1], sys.argv[2]
tmp = apk + ".tmp"
with zipfile.ZipFile(apk, "r") as zin, \
     zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, "classes.dex")
shutil.move(tmp, apk)
PYAPPEND
fi

echo "[5/5] 签名"
# 签名密钥的来源，按优先级：
#   1) CI 里从 Secrets 还原到 keystore.jks（KEYSTORE_BASE64）
#   2) 仓库根的 keystore.jks（本地开发，已 gitignore，不会外泄）
#   3) 都没有才现场生成一个——注意：这样签出来的包无法覆盖安装别人签的版本
KS_PASS="${KEYSTORE_PASSWORD:-qzonewatch}"
KEY_PASS="${KEY_PASSWORD:-$KS_PASS}"
KEY_ALIAS="${KEY_ALIAS:-qzonewatch}"

if [ ! -f keystore.jks ]; then
  if [ -n "$KEYSTORE_BASE64" ]; then
    echo "      从 KEYSTORE_BASE64 还原签名密钥"
    echo "$KEYSTORE_BASE64" | base64 -d > keystore.jks
  else
    echo "      未找到 keystore.jks，生成一个自用调试密钥"
    echo "      ⚠ 这样签出的包无法覆盖安装已有版本（签名不一致），"
    echo "        升级前需要先卸载旧版。要固定签名请提交 keystore.jks 或配置 KEYSTORE_BASE64。"
    keytool -genkeypair -keystore keystore.jks -alias "$KEY_ALIAS" \
      -keyalg RSA -keysize 2048 -validity 10000 \
      -storepass "$KS_PASS" -keypass "$KEY_PASS" \
      -dname "CN=QzoneWatch, OU=Personal, O=Personal, L=Beijing, ST=Beijing, C=CN" > /dev/null 2>&1
  fi
fi

# apksigner 自己会做对齐（zipalign 在 ARM 上同样是 x86 二进制，跳过它）
"$BT/apksigner" sign \
  --ks keystore.jks --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out $NAME.apk $OUT/unsigned.apk

"$BT/apksigner" verify --print-certs $NAME.apk | head -5
echo ""
ls -lh $NAME.apk
