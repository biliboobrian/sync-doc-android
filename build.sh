#!/bin/sh
# Builds app/build/outputs/apk/release/app-release.apk inside Docker (no Android Studio needed).
set -e
cd "$(dirname "$0")"
docker build -q -t syncdoc-android-build docker >/dev/null
docker run --rm -v "$(pwd -W 2>/dev/null || pwd):/src" -v syncdoc-gradle:/root/.gradle -w /src \
  syncdoc-android-build ./gradlew --no-daemon assembleRelease "$@"
ls -l app/build/outputs/apk/release/*.apk
