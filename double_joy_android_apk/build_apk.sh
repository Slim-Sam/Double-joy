#!/usr/bin/env bash
set -euo pipefail

export LANG=C.UTF-8
export LC_ALL=C.UTF-8

PROJ="${PROJ:-/home/user/double_joy_android_apk}"
if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/build-tools/34.0.0" ]; then
  AAPT2="$ANDROID_HOME/build-tools/34.0.0/aapt2"
  D8="$ANDROID_HOME/build-tools/34.0.0/d8"
  ZIPALIGN="$ANDROID_HOME/build-tools/34.0.0/zipalign"
  APKSIGNER="$ANDROID_HOME/build-tools/34.0.0/apksigner"
  ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
else
  SDK="/tmp/android_sdk"
  AAPT2="$SDK/android-14/aapt2"
  D8="$SDK/android-14/d8"
  ZIPALIGN="$SDK/android-14/zipalign"
  APKSIGNER="$SDK/android-14/apksigner"
  ANDROID_JAR="$SDK/android-34/android.jar"
fi

WORK="/tmp/apk_build_work"
OUT_APK="${OUT_APK:-/home/user/Двойная_радость_Автозахват.apk}"

rm -rf "$WORK"
mkdir -p "$WORK/compiled_res" "$WORK/gen" "$WORK/classes" "$WORK/dex"

echo "[1/6] Building APK-exclusive solver.html and syncing stages_config.json into assets..."
python3 "$PROJ/make_apk_html.py"

echo "[2/6] Compiling resources with aapt2..."
"$AAPT2" compile --dir "$PROJ/res" -o "$WORK/compiled_res/res.zip"

echo "[3/6] Linking resources & generating R.java..."
"$AAPT2" link \
  -I "$ANDROID_JAR" \
  --manifest "$PROJ/AndroidManifest.xml" \
  -A "$PROJ/assets" \
  -o "$WORK/unsigned_unaligned.apk" \
  --java "$WORK/gen" \
  "$WORK/compiled_res/res.zip"

echo "[3.5/6] Preparing hev-socks5-tunnel v2.21.0 AAR..."
HEV_VER="2.21.0"
HEV_URL="https://github.com/heiher/hev-socks5-tunnel/releases/download/${HEV_VER}/hev-socks5-tunnel.aar"
HEV_AAR="/tmp/hev-socks5-tunnel-${HEV_VER}.aar"
HEV_DIR="$WORK/hev"
mkdir -p "$HEV_DIR"
if [ ! -f "$HEV_AAR" ]; then
  curl -fsSL "$HEV_URL" -o "$HEV_AAR"
fi
unzip -q -o "$HEV_AAR" classes.jar "jni/*" -d "$HEV_DIR"
if [ -d "$HEV_DIR/jni" ]; then
  mv "$HEV_DIR/jni" "$HEV_DIR/lib"
fi
HEV_JAR="$HEV_DIR/classes.jar"

echo "[4/6] Compiling Java sources with javac (Java 11 -> bytecode 8)..."
# Секрет .builtin_pat подставляется в СБОРОЧНУЮ копию src (в git плейсхолдер).
rm -rf "$WORK/src"
cp -a "$PROJ/src" "$WORK/src"
if [ -f "$PROJ/.builtin_pat" ]; then
  _PAT=$(tr -d '\n\r' < "$PROJ/.builtin_pat")
  sed -i "s|__BUILTIN_PAT__|${_PAT}|" "$WORK/src/ru/doublejoy/solver/AnalysisChannel.java"
fi
find "$WORK/src" "$WORK/gen" -name "*.java" > "$WORK/sources.txt"
javac -encoding UTF-8 -source 1.8 -target 1.8 \
  -classpath "$ANDROID_JAR:$HEV_JAR" \
  -d "$WORK/classes" \
  @"$WORK/sources.txt"

echo "[5/6] Converting .class files to classes.dex with d8..."
find "$WORK/classes" -name "*.class" > "$WORK/classes.txt"
"$D8" --lib "$ANDROID_JAR" --min-api 24 --output "$WORK/dex" @"$WORK/classes.txt" "$HEV_JAR"

(cd "$WORK/dex" && zip -q "$WORK/unsigned_unaligned.apk" classes.dex)
if [ -d "$HEV_DIR/lib" ]; then
  (cd "$HEV_DIR" && zip -0 -q -r "$WORK/unsigned_unaligned.apk" lib)
fi

echo "[6/6] Zipaligning and signing APK (v1 + v2 + v3 schemes)..."
"$ZIPALIGN" -f -p 4 "$WORK/unsigned_unaligned.apk" "$WORK/unsigned_aligned.apk"

KEYSTORE="${DJ_KEYSTORE:-$PROJ/release-key.jks}"
KEY_ALIAS="${DJ_KEY_ALIAS:-doublejoy}"
STORE_PASS="${DJ_STORE_PASSWORD:-doublejoy2026}"
KEY_PASS="${DJ_KEY_PASSWORD:-doublejoy2026}"
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/keytool" ]; then
  KEYTOOL="$JAVA_HOME/bin/keytool"
else
  KEYTOOL="/usr/lib/jvm/jdk-11/bin/keytool"
fi
if [ ! -f "$KEYSTORE" ]; then
  "$KEYTOOL" -genkeypair \
    -keystore "$KEYSTORE" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
    -dname "CN=DoubleJoy Solver, OU=Tools, O=DoubleJoy, L=Barnaul, ST=Altai, C=RU"
fi

"$APKSIGNER" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$STORE_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$WORK/signed.apk" \
  "$WORK/unsigned_aligned.apk"

"$APKSIGNER" verify --verbose "$WORK/signed.apk"
cp "$WORK/signed.apk" "$OUT_APK"
ls -lh "$OUT_APK"
