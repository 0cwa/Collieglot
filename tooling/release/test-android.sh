#!/usr/bin/env bash
set -euo pipefail
shopt -s nullglob

app=(app/build/outputs/apk/hardened/releaseLike/*arm64-v8a*.apk)
tests=(app/build/outputs/apk/androidTest/hardened/releaseLike/*androidTest.apk)
[[ "${#app[@]}" == 1 && "${#tests[@]}" == 1 ]]
command_line="$ANDROID_HOME/cmdline-tools/latest/bin"
image="system-images;android-35;google_apis;x86_64"
avd=collieglot-api35
export PATH="$ANDROID_HOME/platform-tools:$PATH"
export ANDROID_USER_HOME="$RUNNER_TEMP/collieglot-android"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
mkdir -p "$ANDROID_AVD_HOME"
"$command_line/sdkmanager" --install platform-tools emulator "$image"
adb version
printf 'no\n' | "$command_line/avdmanager" create avd --name "$avd" --package "$image" \
  --path "$ANDROID_AVD_HOME/$avd.avd"
"$ANDROID_HOME/emulator/emulator" -list-avds | grep -Fx "$avd"

"$ANDROID_HOME/emulator/emulator" -avd "$avd" -no-snapshot -no-audio \
  -no-window -no-boot-anim -gpu swiftshader_indirect > "$RUNNER_TEMP/emulator.log" 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true' EXIT
if ! timeout 180 bash -c '
  while kill -0 "$1" 2>/dev/null; do
    if adb shell getprop sys.boot_completed 2>/dev/null | grep -q "^1"; then exit 0; fi
    sleep 2
  done
  exit 1
' _ "$emulator_pid"; then
  cat "$RUNNER_TEMP/emulator.log" >&2
  exit 1
fi
adb shell getprop ro.product.cpu.abilist | grep -q arm64-v8a
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb install "${app[0]}"
adb install "${tests[0]}"

prefix='dev.davidv.translator.privacy'
classes="$prefix.HardenedProfileTest,$prefix.HardenedTranslationTest"
classes+=",$prefix.ModelSetupDeviceTest#pickerIsExplicitAndCancellationSurvivesRecreation"
classes+=",$prefix.ModelSetupDeviceTest#systemPickerCanBeDismissedAfterRecreation"
classes+=",$prefix.ModelSetupDeviceTest#downloadSetupIsPrivateAndCleartextIsDisabled"
classes+=",$prefix.ModelSetupDeviceTest#setupScrollsAtLargeFontScale"
classes+=",$prefix.ModelSetupDeviceTest#approvedWireFilesActivateAndRemovalIsExplicit"
runner='org.collieglot.translator.test/androidx.test.runner.AndroidJUnitRunner'
for night in no yes; do
  adb shell cmd uimode night "$night"
  result="$RUNNER_TEMP/collieglot-android-night-$night.log"
  if ! adb shell am instrument -w -r -e class "$classes" "$runner" | tr -d '\r' | tee "$result" ||
    ! grep -Eq '^OK \(19 tests\)$' "$result"; then
    adb logcat -b crash -d >&2
    exit 1
  fi
done
