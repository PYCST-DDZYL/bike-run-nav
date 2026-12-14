#!/usr/bin/env bash
# Verify both apps with a temporary key. No APK from this script is a release build.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
if [[ -z "$sdk" ]]; then
    echo 'Set ANDROID_SDK_ROOT or ANDROID_HOME' >&2
    exit 1
fi
jar="$sdk/platforms/android-34/android.jar"
bt="$sdk/build-tools/34.0.0"
for tool in "$jar" "$bt/aapt2" "$bt/d8" "$bt/zipalign" "$bt/apksigner"; do
    if [[ ! -e "$tool" ]]; then
        echo "Missing Android tool: $tool" >&2
        exit 1
    fi
done

stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
mkdir -p "$stage/tests"
mapfile -t sources < <(find "$root/common/src" "$root/phone/src" "$root/glasses/src" "$root/tests" -name '*.java')
javac -encoding UTF-8 --release 8 -classpath "$jar" -d "$stage/tests" "${sources[@]}"
for test in CoordinatesTest WavTest PolylineTest SearchBoundsTest RouteQualityTest SavedRouteStoreTest GeoDateLineTest FixTimingTest SideRoadsTest TurnChainTest RunModeTest RunLocationTest HeadTrackerTest; do
    java -cp "$stage/tests" "com.qixing.hud.phone.$test"
done

keytool -genkeypair -keystore "$stage/verify.jks" -alias verify -keyalg RSA \
    -keysize 2048 -validity 2 -storepass android -keypass android \
    -dname 'CN=Local verification' >/dev/null 2>&1

build_app() {
    local app=$1 target=$2 assets=${3:-}
    local dir="$stage/$app"
    mkdir -p "$dir/classes" "$dir/dex"
    local args=(link -o "$dir/base.apk" -I "$jar" --manifest "$root/$app/AndroidManifest.xml" \
        --min-sdk-version 28 --target-sdk-version "$target" --version-code 22 --version-name 2.1.0)
    if [[ -n "$assets" ]]; then args+=(-A "$assets"); fi
    "$bt/aapt2" "${args[@]}"
    mapfile -t app_sources < <(find "$root/common/src" "$root/$app/src" -name '*.java')
    javac -encoding UTF-8 --release 8 -classpath "$jar" -d "$dir/classes" "${app_sources[@]}"
    mapfile -t classes < <(find "$dir/classes" -name '*.class')
    "$bt/d8" --release --min-api 28 --lib "$jar" --output "$dir/dex" "${classes[@]}"
    jar uf "$dir/base.apk" -C "$dir/dex" classes.dex
    "$bt/zipalign" -f -p 4 "$dir/base.apk" "$dir/aligned.apk"
    "$bt/apksigner" sign --ks "$stage/verify.jks" --ks-pass pass:android \
        --key-pass pass:android --out "$stage/$app.apk" "$dir/aligned.apk"
    "$bt/apksigner" verify "$stage/$app.apk"
    echo "$app APK packaged and signature verified"
}

build_app phone 33
mkdir -p "$stage/assets"
cp "$stage/phone.apk" "$stage/assets/phone.apk"
build_app glasses 28 "$stage/assets"
