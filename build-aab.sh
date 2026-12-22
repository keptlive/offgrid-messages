#!/usr/bin/env bash
# Build & validate signed Google Play Store Android App Bundle (.aab) for OffGrid Messages v1.0.0.
set -euo pipefail
cd "$(dirname "$0")"

SDK_DIR=${ANDROID_SDK_DIR:-$HOME/android-sdk}
ANDROID_JAR=${ANDROID_JAR:-$SDK_DIR/android-35/android.jar}
AAPT_ANDROID_JAR=${AAPT_ANDROID_JAR:-$SDK_DIR/android-34/android.jar}
D8_JAR=${D8_JAR:-$SDK_DIR/android-15/lib/d8.jar}
BUNDLETOOL_JAR=${BUNDLETOOL_JAR:-$HOME/.cache/iwear-link/bundletool-all.jar}
KEY_ALIAS=${KEY_ALIAS:-offgrid-msg-upload}

# Signing. UNSIGNED=1 builds without a key (CI, F-Droid). Otherwise KEYSTORE and KEY_PASS must be set.
UNSIGNED=${UNSIGNED:-0}
if [ "$UNSIGNED" != 1 ]; then
    : "${KEYSTORE:?set KEYSTORE to the upload keystore file, or UNSIGNED=1}"
    : "${KEY_PASS:?set KEY_PASS to the keystore password, or UNSIGNED=1}"
    [ -f "$KEYSTORE" ] || { echo "ERROR: keystore not found: $KEYSTORE" >&2; exit 1; }
    export KEY_PASS
fi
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
if [ "$UNSIGNED" != 1 ]; then
    jarsigner -sigalg SHA256withRSA -digestalg SHA-256 \
        -keystore "$KEYSTORE" -storepass:env KEY_PASS -keypass:env KEY_PASS \
        "$OUT" "$KEY_ALIAS" >/dev/null
    jarsigner -verify "$OUT" >/dev/null
fi

# 6. Validate bundle integrity + universal APK buildability with bundletool
java -jar "$BUNDLETOOL_JAR" validate --bundle="$OUT"
rm -f "$B/universal.apks"
SIGN_ARGS=()
if [ "$UNSIGNED" != 1 ]; then
    KEY_PASS_FILE=$(mktemp)
    trap 'rm -f "$KEY_PASS_FILE"' EXIT
    printf '%s' "$KEY_PASS" > "$KEY_PASS_FILE"
    SIGN_ARGS=(--ks="$KEYSTORE" --ks-key-alias="$KEY_ALIAS" --ks-pass="file:$KEY_PASS_FILE" --key-pass="file:$KEY_PASS_FILE")
fi
java -jar "$BUNDLETOOL_JAR" build-apks \
    --bundle="$OUT" \
    --output="$B/universal.apks" \
    --mode=universal \
    --aapt2="$(command -v aapt2)" \
    "${SIGN_ARGS[@]}"

if [ -d "$(dirname "$STAGE_DIR")" ]; then
    mkdir -p "$STAGE_DIR"
    cp -f "$OUT" "$STAGE_DIR/$(basename "$OUT")"
    echo "STAGED_AAB: $STAGE_DIR/$(basename "$OUT")"
fi
echo "BUILT_PLAY_AAB: $OUT ($(stat -c %s "$OUT") bytes)"
