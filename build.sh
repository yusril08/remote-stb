#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/jdk-17.0.21.1+2}"
SDK="${ANDROID_HOME:-$HOME/workspace/tools/android-sdk}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
export PATH="$JAVA_HOME/bin:$PATH"

rm -rf build && mkdir -p build/classes build/dex build/res
# resources
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/unsigned.apk -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml --min-sdk-version 26 --target-sdk-version 34 --version-code 47 --version-name 4.17 \
  -A assets \
  build/res.zip
# compile
find src -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -classpath "$ANDROID_JAR" \
  -d build/classes @build/sources.txt
# dex
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output build/dex \
  $(find build/classes -name '*.class')
# package
cp build/unsigned.apk build/app.apk
(cd build/dex && zip -q ../app.apk classes.dex)
"$BT/zipalign" -f 4 build/app.apk build/aligned.apk
# sign (keystore kept in project for future updates; password: remotestb)
if [ ! -f remotestb.keystore ]; then
  keytool -genkeypair -keystore remotestb.keystore -alias remotestb \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass remotestb -keypass remotestb \
    -dname "CN=Remote STB, O=Senja, C=ID"
fi
"$BT/apksigner" sign --ks remotestb.keystore --ks-pass pass:remotestb \
  --key-pass pass:remotestb --out Remote-STB.apk build/aligned.apk
"$BT/apksigner" verify --verbose Remote-STB.apk
ls -l Remote-STB.apk
