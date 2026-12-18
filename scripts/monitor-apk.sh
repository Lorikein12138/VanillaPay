#!/usr/bin/env bash
# Run from android/. The project release tag is independent of monitorVersion.
set -euo pipefail

read_version() {
    local value major minor patch
    value=$(sed -n 's/^val monitorVersion = "\([^"]*\)"$/\1/p')
    if [[ ! $value =~ ^(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)$ ]]; then
        echo 'Expected one numeric monitorVersion with minor and patch below 100' >&2
        exit 1
    fi
    major=${BASH_REMATCH[1]}
    minor=${BASH_REMATCH[2]}
    patch=${BASH_REMATCH[3]}
    version=$value
    code=$((major * 10000 + minor * 100 + patch))
    if (( code < 1 || code > 2100000000 )); then
        echo 'monitorVersionCode is outside the Android release range' >&2
        exit 1
    fi
}

if [[ $1 == check-version ]]; then
    base=$2
    previous=$(git show "$base:android/app/build.gradle.kts")
    read_version <<< "$previous"
    previous_code=$code
    read_version < app/build.gradle.kts
    # Include release sources and build inputs, excluding test/debug-only source sets.
    changes=$(git diff --name-only --no-renames "$base" HEAD -- . \
        ':(exclude)app/src/test*/**' ':(exclude)app/src/androidTest*/**' \
        ':(exclude)app/src/debug/**' ':(exclude)app/build.gradle.kts')
    # A test dependency update in the shared Gradle file alone does not change the APK.
    build_diff=$(git diff --no-color -U0 "$base" HEAD -- app/build.gradle.kts)
    inputs=$(sed -n -E '/^(\+\+\+|---)/d; /^[+-][[:space:]]*(testImplementation|androidTestImplementation|debugImplementation)\([^{};]*\)$/d; /^[+-]/p' <<< "$build_diff")
    if (( code < previous_code )) || { (( code == previous_code )) && [[ -n $changes || -n $inputs ]]; }; then
        echo "Monitor versionCode must never decrease and must increase for release changes ($previous_code -> $code)" >&2
        exit 1
    fi
    echo "Monitor version $version ($code), base versionCode $previous_code"
    exit 0
fi

if [[ $1 != package || $# != 3 ]]; then
    echo 'Usage: monitor-apk.sh check-version BASE | package CERT_SHA256 CONTEXT' >&2
    exit 2
fi

expected=$2
context=$3
tools="${ANDROID_HOME:?}/build-tools/36.0.0"
read_version < app/build.gradle.kts
shopt -s nullglob
apks=(app/build/outputs/apk/release/*.apk)
file="vanillapay-monitor-$version.apk"
if (( ${#apks[@]} != 1 )) || [[ ${apks[0]##*/} != "$file" ]]; then
    echo "Expected exactly one release APK named $file" >&2
    exit 1
fi
apk=${apks[0]}
actual=$("$tools/apksigner" verify --print-certs "$apk" |
    awk -F ': ' '/^Signer #[0-9]+ certificate SHA-256 digest:/ { print tolower($2) }')
if [[ ! $expected =~ ^[a-f0-9]{64}$ || $actual != "$expected" ]]; then
    echo 'Release APK is not signed with the configured key' >&2
    exit 1
fi
package=$("$tools/aapt2" dump badging "$apk" | sed -n '/^package: /p')
if [[ $package != "package: name='com.vanillapay.monitor' versionCode='$code' versionName='$version' "* ]]; then
    echo 'Release APK has an unexpected package or version' >&2
    exit 1
fi
bash ../scripts/release-context.sh "$apk" "$context"
cmp "$apk" "$context/downloads/$file"
sha=$(sha256sum < "$apk")
jq -e --arg version "$version" --arg file "$file" --arg sha "${sha%% *}" \
    --argjson size "$(wc -c < "$apk")" \
    '.version == $version and .file == $file and .sha256 == $sha and .size == $size' \
    "$context/downloads/latest.json" >/dev/null
{
    echo "context=$context"
    echo "path=$context/downloads/$file"
} >> "$GITHUB_OUTPUT"
