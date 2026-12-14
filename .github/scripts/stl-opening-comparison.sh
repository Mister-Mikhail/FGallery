#!/usr/bin/env bash
set -euo pipefail

output="$PWD/artifacts/stl-opening.csv"
mkdir -p "$(dirname "$output")"
echo 'version,order,fixture,triangles,open_ms,baseline_pss_kib,peak_pss_kib,peak_delta_kib' > "$output"

capture() {
    local version="$1" ordinal="$2" checkout="$3" results
    # The disposable emulator must accept both versions, including QA88 after QA89.
    adb uninstall com.mistermikhail.fgallery.test >/dev/null 2>&1 || true
    adb uninstall com.mistermikhail.fgallery >/dev/null 2>&1 || true
    adb logcat -c
    (
        cd "$checkout"
        gradle :app:connectedMinifiedTestAndroidTest \
            -Pandroid.testInstrumentationRunnerArguments.class=com.mistermikhail.fgallery.StlPreviewBenchmarkTest \
            -Pandroid.testInstrumentationRunnerArguments.timeout_msec=90000
    )
    results=$(adb logcat -d -s FGallery3DQA:I | sed -n 's/^.*stl_open,//p' | sed 's/[a-z_]*=//g')
    test "$(printf '%s\n' "$results" | wc -l)" -eq 2
    printf '%s\n' "$results" | sed "s/^/$version,$ordinal,/" | tee -a "$output"
}

# Pair both runs on the same VM and reverse order for the second pair.
capture qa88 1 comparison-qa88
capture candidate 2 .
capture candidate 3 .
capture qa88 4 comparison-qa88

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    {
        echo '### Cold STL opening on one Android 16 emulator'
        echo
        echo 'Process PSS sampled every 100 ms through the first displayed frame.'
        echo
        sed 's/^/    /' "$output"
    } >> "$GITHUB_STEP_SUMMARY"
fi
