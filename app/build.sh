#!/bin/bash
# Build the ハウス＋ (House-Plus: house + link browser) APK without Gradle.
#
# Before building, the user's Muse must:
#   1. Replace YOUR_DOMAIN below with the user's own domain
#      (the public HTTPS name of their relay server).
#   2. Put the device token (generated on the server, see
#      ../BUILD_WITH_MUSE.md step 1) into device-token.txt next to
#      this script.
# Expects: JDK 17 (JAVA_HOME or ~/workspace/tools/jdk/*) and an Android SDK
# with platform android-34 + build-tools 34.0.0 (ANDROID_SDK_ROOT or
# ~/workspace/tools/android-sdk).
set -euo pipefail

# === Edit this line: your relay's public domain ===
DOMAIN="YOUR_DOMAIN"

JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ]; then
  for d in ~/workspace/tools/jdk/*/; do [ -x "${d}bin/javac" ] && JDK="${d%/}" && break; done
fi
SDK="${ANDROID_SDK_ROOT:-$HOME/workspace/tools/android-sdk}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
PROJ="$(cd "$(dirname "$0")" && pwd)"
OUT="$PROJ/out"
export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"

# NOTE: the placeholder is spelled in two pieces on purpose, so that a
# global find-and-replace of the placeholder in this file cannot rewrite
# this check itself.
_PLACEHOLDER="YOUR""_DOMAIN"
if [ "$DOMAIN" = "$_PLACEHOLDER" ]; then
  echo "ERROR: DOMAIN in build.sh is still the placeholder. Set your own domain first." >&2
  exit 1
fi
if [ ! -f "$PROJ/device-token.txt" ]; then
  echo "ERROR: device-token.txt not found. Put the device token generated on" >&2
  echo "       your server (see ../BUILD_WITH_MUSE.md step 1) into this folder." >&2
  exit 1
fi

mkdir -p "$OUT/classes" "$OUT/dex" "$PROJ/gen/jp/kinako/houseplus"
cd "$PROJ"

# Device config (relay URL + device token) baked into the app.
TOKEN="$(tr -d '[:space:]' < "$PROJ/device-token.txt")"
cat > "$PROJ/gen/jp/kinako/houseplus/DeviceConfig.java" <<EOF
package jp.kinako.houseplus;
public final class DeviceConfig {
    public static final String BASE = "https://$DOMAIN";
    public static final String TOKEN = "$TOKEN";
}
EOF

# Personal signing key: generated locally on first build, never shared.
# Whoever builds this app signs it with their own key. Keep the key file:
# updates must be signed with the same key, and its SHA-256 fingerprint
# goes into assetlinks.json on the server.
if [ ! -f "$PROJ/personal.keystore" ]; then
  keytool -genkeypair -keystore "$PROJ/personal.keystore" -storepass android \
    -keypass android -alias personalkey -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=House Plus,O=Personal,C=JP" >/dev/null 2>&1
fi

# 1) Resources + manifest -> unsigned APK
"$BT/aapt2" compile --dir "$PROJ/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest "$PROJ/AndroidManifest.xml" \
  --min-sdk-version 26 --target-sdk-version 34 \
  "$OUT/res.zip"

# 2) Compile Java (no lambdas / method references: bootclasspath limits)
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" -cp "$ANDROID_JAR" \
  -d "$OUT/classes" "$PROJ"/*.java "$PROJ/gen/jp/kinako/houseplus/DeviceConfig.java"

# 3) Dex
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

# 4) Add dex, align, sign
(cd "$OUT/dex" && "$JDK/bin/jar" uf "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -p -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$PROJ/personal.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$OUT/house-plus.apk" "$OUT/aligned.apk"

echo "=== Signing certificate (put the SHA-256 fingerprint into assetlinks.json) ==="
"$BT/apksigner" verify --print-certs "$OUT/house-plus.apk" | head -3
"$BT/aapt2" dump badging "$OUT/house-plus.apk" | head -6
ls -la "$OUT/house-plus.apk"
