#!/usr/bin/env bash
# Build & validate signed Google Play Store Android App Bundle (.aab) for OffGrid Messages v1.0.0.
set -euo pipefail
cd "$(dirname "$0")"

SDK_DIR=${ANDROID_SDK_DIR:-$HOME/android-sdk}
ANDROID_JAR=${ANDROID_JAR:-$SDK_DIR/android-35/android.jar}
AAPT_ANDROID_JAR=${AAPT_ANDROID_JAR:-$SDK_DIR/android-34/android.jar}
D8_JAR=${D8_JAR:-$SDK_DIR/android-15/lib/d8.jar}
BUNDLETOOL_JAR=${BUNDLETOOL_JAR:-/root/.cache/iwear-link/bundletool-all.jar}
KEYSTORE=${KEYSTORE:-/root/.android/offgrid-messages-upload.keystore}
KEY_ALIAS=${KEY_ALIAS:-offgrid-msg-upload}
KEY_PASS=${KEY_PASS:-offgridmsg}
STAGE_DIR=${STAGE_DIR:-/sdcard/Download/OffGridMessages}

if [ ! -f "$BUNDLETOOL_JAR" ]; then
    mkdir -p "$(dirname "$BUNDLETOOL_JAR")"
    echo "Downloading official Google bundletool-all-1.17.2.jar..."
    curl -fSL "https://github.com/google/bundletool/releases/download/1.17.2/bundletool-all-1.17.2.jar" \
        -o "$BUNDLETOOL_JAR"
fi

if [ ! -d libs ] || [ "$(ls -1 libs/*.jar 2>/dev/null | wc -l)" -lt 13 ]; then
    ./scripts/fetch-wear-libs.sh
fi
if [ ! -f res/drawable-nodpi/tile_preview.png ] || [ ! -f store/icon-512.png ]; then
    python3 scripts/render-assets.py
fi

LIBS_JARS=(libs/*.jar)
LIBS_CP=$(IFS=:; echo "${LIBS_JARS[*]}")

B=build/aab
rm -rf "$B"
mkdir -p "$B/gen" "$B/classes" "$B/dex" "$B/res_flat"

# 1. Compile resources & link into proto-format APK required by Android App Bundles
aapt2 compile --dir res -o "$B/res_flat/resources.zip"
aapt2 link \
    --proto-format \
    -o "$B/proto.apk" \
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

# 3. Assemble base.zip module layout (manifest/AndroidManifest.xml, resources.pb, res/, dex/classes*.dex)
python3 - "$B/proto.apk" "$B/dex" "$B/base.zip" <<'PYEOF'
import glob, os, sys, zipfile
proto_apk, dex_dir, out_zip = sys.argv[1:4]
with zipfile.ZipFile(proto_apk, "r") as zin, zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED) as zout:
    for info in zin.infolist():
        data = zin.read(info.filename)
        if info.filename == "AndroidManifest.xml":
            zout.writestr("manifest/AndroidManifest.xml", data)
        else:
            zout.writestr(info.filename, data)
    for dex in sorted(glob.glob(os.path.join(dex_dir, "classes*.dex"))):
        zout.write(dex, "dex/" + os.path.basename(dex))
PYEOF

# 4. Build valid Android App Bundle (.aab) via official Google bundletool
mkdir -p build
OUT="build/offgrid-messages-1.0.0-release.aab"
rm -f "$OUT"
java -jar "$BUNDLETOOL_JAR" build-bundle \
    --modules="$B/base.zip" \
    --output="$OUT"

# 5. Sign .aab with Play upload keystore
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KEY_PASS" -keypass "$KEY_PASS" \
        -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=OffGrid Messages, O=iWear Studio" >/dev/null 2>&1
    echo "Created release upload keystore at $KEYSTORE (BACK THIS FILE UP FOR GOOGLE PLAY!)"
fi

jarsigner -sigalg SHA256withRSA -digestalg SHA-256 \
    -keystore "$KEYSTORE" -storepass "$KEY_PASS" -keypass "$KEY_PASS" \
    "$OUT" "$KEY_ALIAS" >/dev/null

# 6. Validate bundle integrity + universal APK buildability with bundletool
java -jar "$BUNDLETOOL_JAR" validate --bundle="$OUT"
rm -f "$B/universal.apks"
java -jar "$BUNDLETOOL_JAR" build-apks \
    --bundle="$OUT" \
    --output="$B/universal.apks" \
    --mode=universal \
    --aapt2=/usr/bin/aapt2 \
    --ks="$KEYSTORE" \
    --ks-pass="pass:$KEY_PASS" \
    --ks-key-alias="$KEY_ALIAS" \
    --key-pass="pass:$KEY_PASS"

if [ -d "$(dirname "$STAGE_DIR")" ]; then
    mkdir -p "$STAGE_DIR"
    cp -f "$OUT" "$STAGE_DIR/$(basename "$OUT")"
    echo "STAGED_AAB: $STAGE_DIR/$(basename "$OUT")"
fi
echo "BUILT_PLAY_AAB: $OUT ($(stat -c %s "$OUT") bytes)"
