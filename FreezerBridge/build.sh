#!/bin/bash
set -e
BT=$HOME/Android/Sdk/build-tools/36.0.0
AJ=$HOME/Android/Sdk/platforms/android-36/android.jar
cd "$(dirname "$0")"

rm -rf out && mkdir -p out/classes

echo "== 1/6 ecj 编译 =="
java -jar libs/ecj.jar -1.8 -proc:none -nowarn \
  -cp "$AJ" \
  -d out/classes \
  $(find src -name '*.java')

echo "== 2/6 d8 转 dex（排除 Xposed 桩类） =="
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

echo "== 6/6 签名 =="
if [ ! -f keystore.jks ]; then
  keytool -genkeypair -keystore keystore.jks -alias bridge -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass bridge123 -keypass bridge123 -dname "CN=FreezerBridge"
fi
"$BT/apksigner" sign --ks keystore.jks --ks-pass pass:bridge123 --ks-key-alias bridge \
  --key-pass pass:bridge123 --out out/FreezerBridge.apk out/aligned.apk

echo "DONE: out/FreezerBridge.apk"
ls -la out/FreezerBridge.apk
