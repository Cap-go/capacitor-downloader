#!/usr/bin/env bash
set -euo pipefail

platform="${1:?Expected android or ios}"
case "$platform" in
  android|ios) ;;
  *) exit 2 ;;
esac

# Sync the packed plugin in isolation. Capacitor rewrites Package.swift during iOS sync.
bun install --frozen-lockfile
bun run build
output="${RUNNER_TEMP:-$PWD/build}"
mkdir -p "$output"
derived="$PWD/build/maestro-derived"
work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/downloader.XXXXXX")
trap 'rm -rf "$work"' EXIT
bun pm pack --destination "$work" --quiet
git ls-files -z example-app | tar -cf - --null -T - | tar -xf - -C "$work"
cd "$work/example-app"
bun remove @capgo/capacitor-downloader
bun add "$work"/*.tgz
bun run build --mode maestro
bunx cap sync "$platform"

if [[ "$platform" == android ]]; then
  (cd android && ./gradlew :app:assembleDebug)
  cp android/app/build/outputs/apk/debug/app-debug.apk "$output/downloader.apk"
else
  xcodebuild -project ios/App/App.xcodeproj -scheme App -configuration Debug \
    -destination 'generic/platform=iOS Simulator' -derivedDataPath "$derived" \
    ARCHS="$(uname -m)" CODE_SIGNING_ALLOWED=NO -quiet build
  products="$derived/Build/Products/Debug-iphonesimulator"
  if [[ -n "${IOS_UDID:-}" ]]; then
    xcrun simctl bootstatus "$IOS_UDID" -b
    xcrun simctl install "$IOS_UDID" "$products/App.app"
  else
    # Preserve the executable bit and framework symlinks across artifact uploads.
    tar -C "$products" -cf "$output/maestro-ios.tar" App.app
  fi
fi
