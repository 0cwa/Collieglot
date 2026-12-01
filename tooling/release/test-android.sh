#!/usr/bin/env bash
set -euo pipefail
shopt -s nullglob

app=(app/build/outputs/apk/hardened/releaseLike/*arm64-v8a*.apk)
tests=(app/build/outputs/apk/androidTest/hardened/releaseLike/*androidTest.apk)
[[ "${#app[@]}" == 1 && "${#tests[@]}" == 1 ]]
command_line="$ANDROID_HOME/cmdline-tools/latest/bin"
image="system-images;android-30;google_apis;x86_64"
"$command_line/sdkmanager" --install emulator "$image"
printf 'no\n' | "$command_line/avdmanager" create avd --name collieglot-api30 --package "$image"

"$ANDROID_HOME/emulator/emulator" -avd collieglot-api30 -no-snapshot -no-audio \
  -no-window -no-boot-anim -gpu swiftshader_indirect > "$RUNNER_TEMP/emulator.log" 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true' EXIT
if ! timeout 180 bash -c 'adb wait-for-device; until adb shell getprop sys.boot_completed | grep -q "^1"; do sleep 2; done'; then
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
classes+=",$prefix.ModelSetupDeviceTest#setupScrollsAtLargeFontScale"
classes+=",$prefix.ModelSetupDeviceTest#approvedWireFilesActivateAndRemovalIsExplicit"
runner='org.collieglot.translator.test/androidx.test.runner.AndroidJUnitRunner'
for night in no yes; do
  adb shell cmd uimode night "$night"
  result="$RUNNER_TEMP/collieglot-android-night-$night.log"
  adb shell am instrument -w -r -e class "$classes" "$runner" | tr -d '\r' | tee "$result"
  grep -Eq '^OK \(18 tests\)$' "$result"
done
