#!/usr/bin/env bash
# Shared by Android tests and the release matrix.
set -euo pipefail
: "${ANDROID_HOME:?Missing Android SDK root}"
: "${GITHUB_ENV:?Missing GitHub environment file}"

install_sdk() {
  local attempt
  for attempt in 1 2 3; do
    if sdkmanager "$@"; then return 0; fi
    if (( attempt < 3 )); then sleep "$((attempt * 5))"; fi
  done
  return 1
}

platforms="$ANDROID_HOME/platforms"
if [[ ! -s "$platforms/android-37/android.jar" && ! -s "$platforms/android-37.0/android.jar" ]]; then
  install_sdk "platforms;android-37.0" || install_sdk "platforms;android-37"
fi
if [[ -s "$platforms/android-37.0/android.jar" && ! -e "$platforms/android-37" ]]; then
  ln -sfn android-37.0 "$platforms/android-37"
fi
for file in android.jar data/api-versions.xml; do
  if [[ ! -s "$platforms/android-37/$file" ]]; then
    echo "::error::Android API 37 SDK is missing $file"
    exit 1
  fi
done

ndk=25.2.9519653
install_sdk "build-tools;37.0.0" "ndk;$ndk"
echo "ANDROID_NDK_HOME=$ANDROID_HOME/ndk/$ndk" >> "$GITHUB_ENV"
