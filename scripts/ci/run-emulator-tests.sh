#!/usr/bin/env bash
# Boots the provisioned AVD and runs the instrumented tests on it.
#
# The emulator is started here instead of by a third-party action: the flags,
# the boot timeout and the diagnostics are then facts of this repository rather
# than of an action, and a run that loses the device says so instead of failing
# as a Gradle error about a device.
#
# Inputs (environment):
#   AVD_NAME          — the AVD to boot                  (required)
#   EMULATOR_TIMEOUT — seconds to wait for the boot       (default: 600)
#   SDK_ROOT         — Android SDK root                  (default: $ANDROID_SDK_ROOT/$ANDROID_HOME)
#
# Arguments: the Gradle tasks to run on the device.
set -euo pipefail

: "${AVD_NAME:?AVD_NAME is not set}"

EMULATOR_TIMEOUT="${EMULATOR_TIMEOUT:-600}"
SDK_ROOT="${SDK_ROOT:-${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}}"
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"

if [ ! -x "$SDK_ROOT/emulator/emulator" ]; then
  echo "::error::no emulator binary at $SDK_ROOT/emulator/emulator" >&2
  exit 1
fi

emulator_log="$(mktemp)"

"$SDK_ROOT/emulator/emulator" \
  -avd "$AVD_NAME" \
  -no-window \
  -gpu swiftshader_indirect \
  -no-audio \
  -no-boot-anim \
  -no-snapshot-save \
  >"$emulator_log" 2>&1 &
emulator_pid=$!

cleanup() {
  kill "$emulator_pid" 2>/dev/null || true
}
trap cleanup EXIT

echo "waiting for the device of the AVD $AVD_NAME"
if ! timeout 120 adb wait-for-device; then
  echo "::error::no device appeared within 120s" >&2
  tail -50 "$emulator_log" >&2
  exit 1
fi

deadline=$(( $(date +%s) + EMULATOR_TIMEOUT ))
while [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" != "1" ]; do
  if [ "$(date +%s)" -ge "$deadline" ]; then
    echo "::error::the emulator did not boot within ${EMULATOR_TIMEOUT}s" >&2
    tail -50 "$emulator_log" >&2
    exit 1
  fi
  sleep 2
done

echo "the device booted:"
adb devices

# Animations off: the device is a test fixture here, and a moving screen makes a
# test flaky rather than slow.
adb shell settings put global window_animation_scale 0 || true
adb shell settings put global transition_animation_scale 0 || true
adb shell settings put global animator_duration_scale 0 || true

if [ "$#" -eq 0 ]; then
  echo "::error::no Gradle task to run was given" >&2
  exit 1
fi

"./gradlew" "$@"
