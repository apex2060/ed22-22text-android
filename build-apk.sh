#!/usr/bin/env bash
# Builds 22Web.apk locally. Needs: JDK 17, Android SDK (ANDROID_HOME set), Gradle 8.9+, Python 3.11.
set -euo pipefail
cd "$(dirname "$0")"
if [ ! -f app/src/main/assets/nsfw_mobilenet_v2_224.tflite ]; then
  echo "Converting the NSFW model..."
  python3 -m pip install --quiet "tensorflow-cpu==2.15.1" "tensorflow-hub==0.16.1" "tf-keras==2.15.1"
  python3 scripts/convert_model.py
fi
gradle :app:testDebugUnitTest :app:assembleRelease
echo
echo "APK: $(ls app/build/outputs/apk/release/*.apk)"
