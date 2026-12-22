#!/usr/bin/env bash
# Fetch Jetpack Wear OS Tiles 1.3.0 + ProtoLayout 1.1.0 runtime JARs (Zero Gradle).
# Copies JARs from WEAR_LIBS_CACHE when it is set and has them; otherwise downloads from Google Maven / Maven Central.
set -euo pipefail
cd "$(dirname "$0")/.."

JARS_DIR="libs"
LOCAL_CACHE=${WEAR_LIBS_CACHE:-}
TMP_DIR=".tmp-fetch"
mkdir -p "$JARS_DIR" "$TMP_DIR"
trap 'rm -rf "$TMP_DIR"' EXIT

GOOGLE_MAVEN="https://dl.google.com/dl/android/maven2"
MAVEN_CENTRAL="https://repo1.maven.org/maven2"

fetch_artifact() {
    local repo="$1"
    local group="$2"
    local artifact="$3"
    local version="$4"
    local ext="$5"
    local jar_name="${artifact}-${version}.jar"
    local out_jar="$JARS_DIR/$jar_name"

    if [ -s "$out_jar" ]; then
        return 0
    fi

    if [ -n "$LOCAL_CACHE" ] && [ -s "$LOCAL_CACHE/$jar_name" ]; then
        cp "$LOCAL_CACHE/$jar_name" "$out_jar"
        echo "  [local]  $out_jar"
        return 0
    fi

    local group_path="${group//./\/}"
    local url="${repo}/${group_path}/${artifact}/${version}/${artifact}-${version}.${ext}"
    local tmp_file="$TMP_DIR/${artifact}-${version}.${ext}"

    echo "  [fetch]  ${group}:${artifact}:${version} (${ext})"
    curl -fsSL --retry 3 "$url" -o "$tmp_file"

    if [ "$ext" = "aar" ]; then
        unzip -p "$tmp_file" classes.jar > "$out_jar"
    else
        mv "$tmp_file" "$out_jar"
    fi

    if [ ! -s "$out_jar" ]; then
        echo "ERROR: empty jar for ${group}:${artifact}:${version}" >&2
        rm -f "$out_jar"
        exit 1
    fi
}

# Core Wear OS Tiles 1.3.0 + ProtoLayout 1.1.0 (Google Maven)
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.tiles"       "tiles"                   "1.3.0"  "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.tiles"       "tiles-proto"             "1.3.0"  "jar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.protolayout" "protolayout"             "1.1.0"  "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.protolayout" "protolayout-expression"  "1.1.0"  "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.protolayout" "protolayout-proto"       "1.1.0"  "jar"

# Direct & transitive AndroidX runtime dependencies
fetch_artifact "$GOOGLE_MAVEN" "androidx.concurrent"       "concurrent-futures"      "1.1.0"  "jar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.collection"       "collection"              "1.2.0"  "jar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.annotation"       "annotation-jvm"          "1.7.1"  "jar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.annotation"       "annotation-experimental" "1.4.0"  "aar"

# Maven Central transitive runtime dependencies
fetch_artifact "$MAVEN_CENTRAL" "com.google.guava"         "listenablefuture"        "1.0"    "jar"
fetch_artifact "$MAVEN_CENTRAL" "org.jetbrains.kotlin"     "kotlin-stdlib"           "1.7.10" "jar"
fetch_artifact "$MAVEN_CENTRAL" "org.jetbrains.kotlin"     "kotlin-stdlib-common"    "1.7.10" "jar"
fetch_artifact "$MAVEN_CENTRAL" "org.jetbrains"            "annotations"             "13.0"   "jar"

echo "WEAR_TILES_LIBS_READY: $(ls -1 "$JARS_DIR"/*.jar | wc -l) jars in $JARS_DIR"
