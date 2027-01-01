#!/usr/bin/env bash
set -euo pipefail

# Build + sign 5G Band Pilot from source.
# Requires: javac (JDK 8+), d8 (Android build-tools), aapt, zipalign, apksigner, node, zip.
# Optional env:
#   BANDPILOT_KEYSTORE, BANDPILOT_STOREPASS, BANDPILOT_KEYPASS
#   BANDPILOT_OUT_DIR (default: repo root), BANDPILOT_DOWNLOAD_DIR (optional copy target)

PROJECT="$(cd "$(dirname "$0")/.." && pwd)"
DIR="$PROJECT/apk"
ANDROID_JAR="${ANDROID_JAR:-/data/user/0/ai.antigem/files/home/android-sdk/platforms/android-35/android.jar}"
KEYSTORE="${BANDPILOT_KEYSTORE:-$DIR/bandpilot.jks}"
STOREPASS="${BANDPILOT_STOREPASS:-bandpilot123}"
KEYPASS="${BANDPILOT_KEYPASS:-$STOREPASS}"
OUT_DIR="${BANDPILOT_OUT_DIR:-$PROJECT}"
DOWNLOAD_DIR="${BANDPILOT_DOWNLOAD_DIR:-}"

VER=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$DIR/AndroidManifest.xml" | head -n 1)
VER="${VER:-1.0.0}"
NAME="5G-Band-Pilot-v${VER}.apk"
OUT_PROJECT="$OUT_DIR/$NAME"
OUT_DOWNLOAD="${DOWNLOAD_DIR:+$DOWNLOAD_DIR/$NAME}"

cd "$DIR"

if [ ! -f "$ANDROID_JAR" ]; then
  echo "ERROR: android-35 android.jar not found at $ANDROID_JAR (set ANDROID_JAR)" >&2
  exit 1
fi

if [ ! -f "$KEYSTORE" ]; then
  echo "[*] Generating release keystore at $KEYSTORE..."
  keytool -genkeypair -keystore "$KEYSTORE" \
    -alias bandpilot -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$STOREPASS" -keypass "$KEYPASS" \
    -dname "CN=5G Band Pilot, O=Local Build, C=IN" >/dev/null 2>&1
fi

rm -rf classes libclasses dex build assets
mkdir -p classes libclasses dex build assets "$OUT_DIR"

echo "[1/7] Building WebView asset from preview.html..."
node "$PROJECT/make_app_html.js"

echo "[2/7] Compiling Java sources against android-35..."
CP="$ANDROID_JAR:$DIR/libs/shizuku-api.jar:$DIR/libs/shizuku-provider.jar:$DIR/libs/shizuku-shared.jar"
javac --release 8 -cp "$CP" -d classes $(find src -name "*.java")

echo "[3/7] Converting bytecode to classes.dex (app + Shizuku SDK)..."
for j in libs/*.jar; do unzip -q -o "$j" -d libclasses; done
find libclasses -name "*.java" -delete 2>/dev/null || true
d8 --min-api 24 --lib "$ANDROID_JAR" --output dex $(find classes libclasses -name "*.class")

echo "[4/7] Packaging resources & assets with aapt..."
aapt package -f -I "$ANDROID_JAR" -M AndroidManifest.xml -S res -A assets -F build/unsigned.apk

echo "[5/7] Adding classes.dex to APK..."
(cd dex && zip -q -u ../build/unsigned.apk classes.dex)

echo "[6/7] Aligning APK with zipalign..."
zipalign -f -p 4 build/unsigned.apk build/aligned.apk

echo "[7/7] Signing & verifying APK..."
apksigner sign --ks "$KEYSTORE" \
  --ks-pass "pass:$STOREPASS" \
  --key-pass "pass:$KEYPASS" \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT_PROJECT" build/aligned.apk

apksigner verify --verbose "$OUT_PROJECT" | head -8

# Remove older builds of this app in the output directory (never touch other APKs).
for f in "$OUT_DIR"/5G-Band-Pilot-v*.apk; do
  [ -e "$f" ] || continue
  [ "$f" = "$OUT_PROJECT" ] && continue
  rm -f "$f" "$f.idsig"
done

if [ -n "$DOWNLOAD_DIR" ] && [ -d "$DOWNLOAD_DIR" ]; then
  cp -f "$OUT_PROJECT" "$DOWNLOAD_DIR/" 2>/dev/null || echo "WARN: copy to $DOWNLOAD_DIR failed"
  for f in "$DOWNLOAD_DIR"/5G-Band-Pilot-v*.apk; do
    [ -e "$f" ] || continue
    [ "$f" = "$OUT_DOWNLOAD" ] && continue
    rm -f "$f" "$f.idsig"
  done
  ls -lh "$OUT_DOWNLOAD"
fi

ls -lh "$OUT_PROJECT"
echo "BUILD SUCCESS!"
