#!/usr/bin/env bash
# Makes the emulator, its system image and the AVD exist on this machine.
#
# The SDK payload (the emulator package and the system image) travels through
# the Actions cache; the AVD is created here, on the runner that uses it. A
# cache entry can be evicted, so a runner that lost it must be able to
# provision itself — that is why this script creates only what is missing and
# is safe to run twice.
#
# Ported from the working setup of gazon1/sing (scripts/ci/provision-avd.py),+# which boots its own emulator instead of relying on a third-party action.
#
# Inputs (environment):
#   AVD_NAME     — name of the AVD to create           (required)
#   SYSTEM_IMAGE — sdkmanager package id               (required)
#   DEVICE       — avdmanager hardware profile         (default: pixel_6)
#   SDK_ROOT     — Android SDK root                    (default: $ANDROID_SDK_ROOT/$ANDROID_HOME)
set -euo pipefail

: "${AVD_NAME:?AVD_NAME is not set}"
: "${SYSTEM_IMAGE:?SYSTEM_IMAGE is not set}"

DEVICE="${DEVICE:-pixel_6}"
SDK_ROOT="${SDK_ROOT:-${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}}"

if [ -z "$SDK_ROOT" ]; then
  echo "::error::no Android SDK root: ANDROID_SDK_ROOT and ANDROID_HOME are unset" >&2
  exit 1
fi
if [ ! -d "$SDK_ROOT" ]; then
  echo "::error::no Android SDK at $SDK_ROOT" >&2
  exit 1
fi

# The AVD is created where it is used, so the location is pinned before
# anything creates one: the runner image puts AVDs under ~/.config/.android/avd
# while avdmanager honours ANDROID_AVD_HOME.
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
mkdir -p "$ANDROID_AVD_HOME"

sdkmanager="$(find "$SDK_ROOT/cmdline-tools" -name sdkmanager -type f 2>/dev/null | sort | tail -1)"
if [ -z "$sdkmanager" ]; then
  echo "::error::no sdkmanager under $SDK_ROOT/cmdline-tools" >&2
  exit 1
fi
cmdline="$(dirname "$sdkmanager")"

# `system-images;android-36;google_apis;x86_64` is the sdkmanager package id;
# it unpacks into the same path with slashes, directly under the SDK root.
image_dir="$SDK_ROOT/$(echo "$SYSTEM_IMAGE" | tr ';' '/')"
avd_dir="$ANDROID_AVD_HOME/$AVD_NAME.avd"

if [ ! -x "$SDK_ROOT/emulator/emulator" ] || [ ! -d "$image_dir" ]; then
  # "emulator" and "platform-tools" are named explicitly: relying on the system
  # image to pull the emulator in as a transitive dependency is a requirement
  # that depends on somebody else's side effect.
  echo "installing emulator, platform-tools and $SYSTEM_IMAGE"
  yes | "$sdkmanager" --licenses >/dev/null 2>&1 || true
  "$sdkmanager" "emulator" "platform-tools" "$SYSTEM_IMAGE"
fi

if [ ! -f "$avd_dir/userdata.img" ]; then
  echo "creating AVD $AVD_NAME (device $DEVICE)"
  # avdmanager asks whether a custom hardware profile is wanted; the answer is
  # no, and the profile above is the one that is asked for.
  echo "no" | "$cmdline/avdmanager" create avd --force \
    --name "$AVD_NAME" \
    --package "$SYSTEM_IMAGE" \
    --device "$DEVICE"
fi

if ! "$SDK_ROOT/emulator/emulator" -list-avds | grep -qx "$AVD_NAME"; then
  echo "::error::the emulator does not list the AVD $AVD_NAME" >&2
  exit 1
fi

echo "$SDK_ROOT/emulator" >> "$GITHUB_PATH"
echo "$SDK_ROOT/platform-tools" >> "$GITHUB_PATH"

echo "provision-avd: emulator $SDK_ROOT/emulator/emulator, AVD $AVD_NAME in $ANDROID_AVD_HOME"
