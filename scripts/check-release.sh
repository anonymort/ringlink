#!/usr/bin/env bash
set -euo pipefail
: "${RINGLINK_KEYSTORE:?Set a private keystore path}" "${RINGLINK_PASSWORD:?Set the private password}" "${ANDROID_HOME:?Set the SDK root}"
tools="$ANDROID_HOME/build-tools/35.0.0"
./gradlew :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease
apk=app/build/outputs/apk/release/app-release.apk
"$tools/apksigner" verify --verbose --print-certs "$apk"
"$tools/zipalign" -c -P 16 4 "$apk"
permissions=$("$tools/aapt" dump permissions "$apk")
if grep -q 'android.permission.INTERNET' <<<"$permissions"; then echo 'Unexpected network permission' >&2; exit 1; fi
"$tools/aapt" dump badging "$apk" | grep "^package: name='uk.co.mattkneale.ringlink'"
sha256sum "$apk"
