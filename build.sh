#!/data/data/com.termux/files/usr/bin/bash
# Build the companion AccessibilityService APK with the plain Android SDK tools
# (aapt2 + javac + d8 + zipalign + apksigner). No Gradle needed.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK:-$HOME/android-sdk}"
BT="$SDK/build-tools/36.0.0-2"
D8_JAR="$BT/lib/d8.jar"
AAPT2="${AAPT2:-aapt2}"
ZIPALIGN="${ZIPALIGN:-zipalign}"
APKSIGNER="${APKSIGNER:-apksigner}"
PLATFORM="$SDK/platforms/android-36/android.jar"
KS="${KEYSTORE:-$ROOT/keystore/aibridge-new.jks}"
# Signing password: export KS_PASS, or keep it in keystore/keystore-password (never commit).
if [ -z "${KS_PASS:-}" ] && [ -f "$ROOT/keystore/keystore-password" ]; then
  KS_PASS="$(cat "$ROOT/keystore/keystore-password")"
fi
KS_PASS="${KS_PASS:-}"
KEY_ALIAS="${KEY_ALIAS:-aibridge}"
VERSION="${VERSION:-2}"

BUILD="$ROOT/build"
OUT="$ROOT/out"
rm -rf "$BUILD"
mkdir -p "$BUILD/res" "$BUILD/classes" "$BUILD/dex" "$OUT"

echo "[1/6] aapt2 compile resources"
"$AAPT2" compile --dir "$ROOT/res" -o "$BUILD/res.zip"

echo "[2/6] aapt2 link base APK"
"$AAPT2" link -I "$PLATFORM" --manifest "$ROOT/AndroidManifest.xml" \
  --min-sdk-version 26 --target-sdk-version 36 \
  -o "$BUILD/base.apk" "$BUILD/res.zip"

echo "[3/6] javac"
find "$ROOT/src" -name '*.java' > "$BUILD/sources.txt"
if ! javac -source 1.8 -target 1.8 -Xlint:-options -encoding UTF-8 \
  -bootclasspath "$PLATFORM" -d "$BUILD/classes" @"$BUILD/sources.txt" > "$BUILD/javac.log" 2>&1; then
  cat "$BUILD/javac.log"
  exit 1
fi

echo "[4/6] d8 -> classes.dex"
find "$BUILD/classes" -name '*.class' > "$BUILD/classes.txt"
java -Xmx1G -cp "$D8_JAR" com.android.tools.r8.D8 --min-api 26 --lib "$PLATFORM" \
  --output "$BUILD/dex" @"$BUILD/classes.txt"

echo "[5/6] package + zipalign"
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
( cd "$BUILD/dex" && zip -q -j "$BUILD/unsigned.apk" classes.dex )
"$ZIPALIGN" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

echo "[6/6] sign"
APK="$OUT/a11y-bridge-v$VERSION.apk"
"$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --ks-key-alias "$KEY_ALIAS" --out "$APK" "$BUILD/aligned.apk" 2>/dev/null
"$APKSIGNER" verify "$APK" 2>/dev/null
ls -lh "$APK"
