#!/bin/bash
# Builds the A2dpForce LSPosed module without Gradle.
# Requires: Android build-tools (aapt2/d8/zipalign/apksigner) + a JDK.
set -euo pipefail

P="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK:-/opt/homebrew/share/android-commandlinetools}"
BT="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
# d8/apksigner are wrapper scripts that call `java` from PATH; macOS ships a stub
# that fails unless a real JDK is ahead of it.
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
XPOSED="$P/libs/xposed-api-82.jar"
MIN_SDK=28
OUT="$P/build"

# The classic Xposed API jar. api.xposed.info now 404s; this mirror still serves it.
if [ ! -f "$XPOSED" ]; then
  echo "[0/6] fetching Xposed API 82 jar"
  mkdir -p "$(dirname "$XPOSED")"
  curl -fsSL -o "$XPOSED" \
    "https://maven.aliyun.com/repository/public/de/robv/android/xposed/api/82/api-82.jar"
fi

rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/rescomp"

echo "[1/6] aapt2 compile resources"
"$BT/aapt2" compile --dir "$P/res" -o "$OUT/rescomp/res.zip"

echo "[2/6] aapt2 link"
"$BT/aapt2" link \
  -I "$ANDROID_JAR" \
  --manifest "$P/AndroidManifest.xml" \
  -A "$P/assets" \
  --min-sdk-version "$MIN_SDK" \
  --target-sdk-version "$MIN_SDK" \
  -o "$OUT/base.apk" \
  "$OUT/rescomp/res.zip"

echo "[3/6] javac"
"$JAVA_HOME/bin/javac" \
  -source 8 -target 8 -nowarn \
  -bootclasspath "$ANDROID_JAR" \
  -cp "$ANDROID_JAR:$XPOSED" \
  -d "$OUT/classes" \
  $(find "$P/src" -name '*.java')

echo "[4/6] d8"
"$BT/d8" --min-api "$MIN_SDK" --lib "$ANDROID_JAR" --classpath "$XPOSED" \
  --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

echo "[5/6] package dex"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[6/6] sign"
if [ ! -f "$OUT/../debug.keystore" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -v \
    -keystore "$OUT/../debug.keystore" -alias a2dpforce \
    -storepass android -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=A2dpForce, OU=headunit, O=local, C=ID" >/dev/null 2>&1
fi
"$BT/apksigner" sign \
  --ks "$OUT/../debug.keystore" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias a2dpforce \
  --out "$P/a2dpforce.apk" "$OUT/aligned.apk"

echo
echo "built: $P/a2dpforce.apk"
"$BT/apksigner" verify --print-certs "$P/a2dpforce.apk" | head -3
