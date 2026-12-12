#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK_DIR="${ANDROID_HOME:-${HOME}/.cache/hermit/android-sdk}"

mkdir -p "${SDK_DIR}"

echo "Installing Android SDK components into ${SDK_DIR} using Hermit sdkmanager..."
yes | "${ROOT_DIR}/bin/sdkmanager" --sdk_root="${SDK_DIR}" \
  "platform-tools" \
  "platforms;android-36" \
  "build-tools;36.0.0"

echo "Android SDK ready at ${SDK_DIR}"
