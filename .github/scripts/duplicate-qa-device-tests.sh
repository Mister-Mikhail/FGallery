#!/usr/bin/env bash
set -euo pipefail

result=0
api="${1:-36}"
destination=artifacts/duplicate-qa
source_dir=/data/local/tmp/fgallery-duplicate-qa
mkdir -p "$destination"
extended_qa=false
cleanup_qa=false
case "${GITHUB_REF_NAME:-}" in
    feature/models-location) extended_qa=true ;;
    fix/viewer-cleanup-latency|fix/cleanup-queue-and-navigation|fix/viewer-rotation-fit|fix/models-location-update-regressions|fix/model-file-associations|fix/large-model-viewer|fix/model-open-performance|fix/large-scene-viewer|fix/model-file-resolution|fix/glb-materials-local-opening|fix/glb-webp-file-opening) extended_qa=true; cleanup_qa=true ;;
esac
if "$extended_qa"; then
    # Keep a live copy even if the virtual device disconnects.
    adb logcat -v brief -s FGallery3D:V FGallery3DQA:I Filament:V FGalleryCleanupQA:I AndroidRuntime:E libc:F > "$destination/model-device.log" &
    log_pid=$!
    trap 'kill "$log_pid" 2>/dev/null || true' EXIT
    test_args=(-Pandroid.testInstrumentationRunnerArguments.timeout_msec=90000)
    if [ "$api" = 33 ]; then
        selected_tests=com.mistermikhail.fgallery.VideoContentUriPlaybackTest,com.mistermikhail.fgallery.ModelViewerTest,com.mistermikhail.fgallery.ModelSafLaunchTest,com.mistermikhail.fgallery.CaptureLocationTest
        if "$cleanup_qa"; then
            selected_tests+=,com.mistermikhail.fgallery.CleanupBurstTest
        fi
        if [ "${GITHUB_REF_NAME:-}" = "fix/viewer-rotation-fit" ]; then
            selected_tests+=,com.mistermikhail.fgallery.ImageZoomTest
        fi
        if [ "${GITHUB_REF_NAME:-}" = "fix/models-location-update-regressions" ]; then
            selected_tests+=,com.mistermikhail.fgallery.AppUpdateTest
        fi
        test_args+=("-Pandroid.testInstrumentationRunnerArguments.class=$selected_tests")
    fi
    if "$cleanup_qa"; then
        # Android may restart the app process when its storage grant changes.
        # Set it on the disposable emulator before launching instrumentation.
        timeout --signal=INT --kill-after=30s 10m gradle :app:assembleMinifiedTest
        adb install -r -t app/build/outputs/apk/minifiedTest/app-x86_64-minifiedTest.apk
        adb shell cmd appops set --uid com.mistermikhail.fgallery MANAGE_EXTERNAL_STORAGE allow
    fi
    timeout --signal=INT --kill-after=30s 14m gradle :app:connectedMinifiedTestAndroidTest "${test_args[@]}" || result=$?
else
    gradle :app:connectedMinifiedTestAndroidTest || result=$?
fi

if [ "$result" -ne 0 ] && "$extended_qa"; then
    if [ "${GITHUB_REF_NAME:-}" = "fix/glb-webp-file-opening" ]; then
        for file in webp-prepared-diagnostic.glb webp-render-diagnostic.png; do
            adb exec-out run-as com.mistermikhail.fgallery cat "cache/$file" > "$destination/$file" || true
        done
    fi
    adb devices -l > "$destination/runner-devices.log" || true
    sudo dmesg --ctime | tail -120 > "$destination/runner-kernel.log" || true
    free -m > "$destination/runner-memory.log" || true
fi
if [ "$api" = 33 ]; then
    exit "$result"
fi

for file in exact-selection-large-font.png shared-svg-viewer.png visual-candidates-read-only.png \
    visual-comparison-viewer.png performance-100.csv performance-1200.csv performance-trash-64.csv; do
    adb pull "$source_dir/$file" "$destination/$file" || true
done

adb logcat -d -s FGallery3DQA:I > "$destination/model-performance.log" || true
adb logcat -d -b events -s am_anr > "$destination/anr.log" || true
if grep -q 'am_anr:.*com\.mistermikhail\.fgallery' "$destination/anr.log"; then
    cat "$destination/anr.log"
    result=1
fi

if [ "$result" -eq 0 ]; then
    for name in exact-selection-large-font shared-svg-viewer visual-candidates-read-only visual-comparison-viewer; do
        test -s "$destination/$name.png"
    done
    for count in 100 1200 trash-64; do
        test -s "$destination/performance-$count.csv"
        cat "$destination/performance-$count.csv"
    done
fi
exit "$result"
