#!/usr/bin/env bash
# Build signed standalone Wear OS APK for OffGrid Messages v1.0.0.
set -euo pipefail
cd "$(dirname "$0")"

SDK_DIR=${ANDROID_SDK_DIR:-$HOME/android-sdk}
ANDROID_JAR=${ANDROID_JAR:-$SDK_DIR/android-35/android.jar}
AAPT_ANDROID_JAR=${AAPT_ANDROID_JAR:-$SDK_DIR/android-34/android.jar}
D8_JAR=${D8_JAR:-$SDK_DIR/android-15/lib/d8.jar}
KEYSTORE=${KEYSTORE:-/root/.android/offgrid-messages-upload.keystore}
KEY_ALIAS=${KEY_ALIAS:-offgrid-msg-upload}
KEY_PASS=${KEY_PASS:-offgridmsg}
STAGE_DIR=${STAGE_DIR:-/sdcard/Download/OffGridMessages}

if [ ! -d libs ] || [ "$(ls -1 libs/*.jar 2>/dev/null | wc -l)" -lt 13 ]; then
    ./scripts/fetch-wear-libs.sh
fi
if [ ! -f res/drawable-nodpi/tile_preview.png ] || [ ! -f store/icon-512.png ]; then
    python3 scripts/render-assets.py
fi

LIBS_JARS=(libs/*.jar)
LIBS_CP=$(IFS=:; echo "${LIBS_JARS[*]}")

B=build/apk
rm -rf "$B"
mkdir -p "$B/gen" "$B/classes" "$B/dex" "$B/res_flat"

# 1. Compile resources with aapt2
aapt2 compile --dir res -o "$B/res_flat/resources.zip"
aapt2 link \
    -o "$B/app.unsigned.apk" \
    -I "$AAPT_ANDROID_JAR" \
    --manifest AndroidManifest.xml \
    --java "$B/gen" \
    --auto-add-overlay \
    "$B/res_flat/resources.zip"

# 2. Compile Java 17 -> DEX (including Jetpack Wear OS Tiles JARs)
javac -nowarn -Xlint:-options -source 17 -target 17 \
    -cp "$ANDROID_JAR:$LIBS_CP" -d "$B/classes" \
    $(find src "$B/gen" -name '*.java')

java -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 30 \
    --lib "$ANDROID_JAR" --output "$B/dex" \
    $(find "$B/classes" -name '*.class') \
    "${LIBS_JARS[@]}"

# 3. Package DEX, align, sign, verify
(cd "$B/dex" && aapt add -f ../app.unsigned.apk classes*.dex >/dev/null)
zipalign -f -p 4 "$B/app.unsigned.apk" "$B/app.aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KEY_PASS" -keypass "$KEY_PASS" \
        -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=OffGrid Messages, O=iWear Studio" >/dev/null 2>&1
    echo "Created release upload keystore at $KEYSTORE (BACK THIS FILE UP FOR GOOGLE PLAY!)"
fi

mkdir -p build
OUT="build/offgrid-messages-1.0.0.apk"
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" --ks-pass "pass:$KEY_PASS" \
    --out "$OUT" "$B/app.aligned.apk"
apksigner verify "$OUT"

if [ -d "$(dirname "$STAGE_DIR")" ]; then
    mkdir -p "$STAGE_DIR"
    cp -f "$OUT" "$STAGE_DIR/$(basename "$OUT")"
    echo "STAGED_APK: $STAGE_DIR/$(basename "$OUT")"
fi
echo "BUILT_WEAR_APK: $OUT ($(stat -c %s "$OUT") bytes)"
