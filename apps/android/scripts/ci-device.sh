#!/usr/bin/env bash
set -euo pipefail

cd "$RUNNER_TEMP/device"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
export ANDROID_SERIAL=emulator-5554
adb start-server
"$ANDROID_HOME/emulator/emulator" -avd WaveFlowCI -port 5554 -no-window -no-boot-anim \
  -no-audio -no-snapshot -gpu swiftshader -accel on -cores 2 -memory 3072 > emulator.log 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true' EXIT

ffmpeg -loglevel error -f lavfi -i testsrc2=size=640x360:rate=24 -f lavfi -i sine=frequency=440 \
  -t 60 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:a aac -movflags +faststart WaveFlow-fixture.mp4

for attempt in {1..120}; do
  if ! kill -0 "$emulator_pid" || [[ "$attempt" == 120 ]]; then
    tail -80 emulator.log
    exit 1
  fi
  if [[ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)" == 1 ]]; then
    break
  fi
  sleep 2
done

[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 37 ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell mkdir -p /sdcard/Download
adb push WaveFlow-fixture.mp4 /sdcard/Download/
adb install -g app-debug.apk
adb install -t app-debug-androidTest.apk

package=dev.waveflow.android
suite="$package.LibraryPlaybackTest,$package.HomeCacheTest,$package.CollectionTest,$package.SubtitleSearchTest"
suite+=",$package.MobileInteractionTest#movieOverviewAndToolbar"
suite+=",$package.MobileInteractionTest#trackSelectionKeepsColumnsAligned"
suite+=",$package.MobileInteractionTest#downloadsOpenFromProfileAndStorage"
timeout 360 adb shell am instrument -w -e isolated true -e fixture true -e class "$suite" \
  "$package.debug.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee result.txt
grep -Fxq 'OK (20 tests)' result.txt
