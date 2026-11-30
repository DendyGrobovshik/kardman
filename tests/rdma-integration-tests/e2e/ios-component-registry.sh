#!/usr/bin/env bash
set -euo pipefail
# Run with the UDID of a booted iOS simulator. Links the same Hermes and registry as the app.
device="${1:?provide an iOS Simulator UDID}"
root="$(cd "$(dirname "$0")/../../.." && pwd)"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
cpp="$root/rdma-runtime/src/main/cpp"
hermes="$root/.hermes-ios/hermes.xcframework/ios-arm64-simulator"
xcrun --sdk iphonesimulator clang++ -std=c++17 -target arm64-apple-ios15.0-simulator \
    -isysroot "$(xcrun --sdk iphonesimulator --show-sdk-path)" \
    -I"$cpp/include" -I"$cpp/common" -I"$hermes/hermesvm.framework/Headers" \
    -F"$hermes" -framework hermesvm -Wl,-rpath,"$hermes" \
    "$root/tests/rdma-integration-tests/fixtures/component-registry.cpp" \
    "$cpp/common/RdmaComponents.cpp" "$cpp/common/RdmaBlocks.cpp" -o "$out/registry"
xcrun simctl spawn "$device" "$out/registry"
