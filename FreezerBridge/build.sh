#!/bin/bash
# FreezerBridge LSPosed 模块构建脚本（无 Gradle：ecj + d8 + aapt2 + apksigner）
# 依赖：JDK(>=17, 提供 java/keytool) + Android SDK(build-tools + platforms) + zip
set -e
cd "$(dirname "$0")"

# ---------- 1. 定位 Android SDK ----------
if [ -n "$ANDROID_HOME" ] && [ -d "$ANDROID_HOME" ]; then
    SDK="$ANDROID_HOME"
elif [ -n "$ANDROID_SDK_ROOT" ] && [ -d "$ANDROID_SDK_ROOT" ]; then
    SDK="$ANDROID_SDK_ROOT"
elif [ -d "$HOME/Android/Sdk" ]; then
    SDK="$HOME/Android/Sdk"
else
    echo "[x] 找不到 Android SDK。设置 ANDROID_HOME 或在 ~/Android/Sdk 安装。"
    exit 1
fi

BT=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)
AJ=$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)/android.jar
if [ -z "$BT" ] || [ ! -f "$AJ" ]; then
    echo "[x] SDK 缺少 build-tools 或 platforms。"
    echo "    sdkmanager \"build-tools;36.0.0\" \"platforms;android-36\""
    exit 1
fi
echo "[✓] SDK: $SDK"
echo "[✓] build-tools: $(basename "$BT") | platform: $(basename "$(dirname "$AJ")")"

# ---------- 2. ecj（Eclipse Java 编译器）----------
ECJ_URL="https://repo1.maven.org/maven2/org/eclipse/jdt/ecj/3.39.0/ecj-3.39.0.jar"
mkdir -p libs
if [ ! -f libs/ecj.jar ]; then
    echo "[*] 下载 ecj.jar ..."
    curl -sL --max-time 120 -o libs/ecj.jar "$ECJ_URL" || { rm -f libs/ecj.jar; echo "[x] ecj 下载失败"; exit 1; }
fi

rm -rf out && mkdir -p out/classes

echo "== 1/6 ecj 编译 =="
java -jar libs/ecj.jar -1.8 -proc:none -nowarn \
  -cp "$AJ" \
  -d out/classes \
  $(find src -name '*.java')

echo "== 2/6 d8 转 dex（排除 Xposed 桩类，运行时由 LSPosed 提供） =="
"$BT/d8" --lib "$AJ" --release --min-api 30 --output out/ \
  $(find out/classes -name '*.class' ! -path '*/de/robv/android/xposed/*')

echo "== 2.5/6 aapt2 compile res =="
"$BT/aapt2" compile --dir res -o out/res.zip

echo "== 3/6 aapt2 link =="
"$BT/aapt2" link -o out/unsigned.apk -I "$AJ" \
  -R out/res.zip --auto-add-overlay \
  --manifest AndroidManifest.xml \
  --min-sdk-version 30 --target-sdk-version 36 \
  --version-code 1 --version-name 1.0

echo "== 4/6 加入 classes.dex + assets =="
cd out && zip -q unsigned.apk classes.dex && mkdir -p assets && cp ../assets/xposed_init assets/ && zip -q unsigned.apk assets/xposed_init && cd ..

echo "== 5/6 zipalign =="
"$BT/zipalign" -f 4 out/unsigned.apk out/aligned.apk

echo "== 6/6 签名（自签密钥，首次自动生成） =="
if [ ! -f keystore.jks ]; then
  keytool -genkeypair -keystore keystore.jks -alias bridge -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass bridge123 -keypass bridge123 -dname "CN=FreezerBridge"
fi
"$BT/apksigner" sign --ks keystore.jks --ks-pass pass:bridge123 --ks-key-alias bridge \
  --key-pass pass:bridge123 --out out/FreezerBridge.apk out/aligned.apk

echo "DONE: out/FreezerBridge.apk"
ls -la out/FreezerBridge.apk
