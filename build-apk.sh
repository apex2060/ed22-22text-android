#!/usr/bin/env bash
# Builds the release APK locally. Needs JDK 17 and the Android SDK (ANDROID_HOME or local.properties).
# Set ED22_KEYSTORE / ED22_KEYSTORE_PASSWORD / ED22_KEY_ALIAS / ED22_KEY_PASSWORD to sign with the release key.
set -euo pipefail
cd "$(dirname "$0")"
./scripts/fetch_model.sh
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease
echo
echo "APK: $(ls app/build/outputs/apk/release/*.apk)"
