#!/usr/bin/env bash
set -euo pipefail

output="$PWD/artifacts/stl-opening.csv"
mkdir -p "$(dirname "$output")"
adb logcat -c
(
    cd "${STL_BENCHMARK_PROJECT:?}"
    gradle :app:connectedMinifiedTestAndroidTest \
        -Pandroid.testInstrumentationRunnerArguments.class=com.mistermikhail.fgallery.StlPreviewBenchmarkTest \
        -Pandroid.testInstrumentationRunnerArguments.timeout_msec=90000
)
adb logcat -d -s FGallery3DQA:I | sed -n 's/^.*stl_open,/stl_open,/p' > "$output"
test "$(wc -l < "$output")" -eq 2
cat "$output"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    {
        echo '### Cold STL opening'
        echo
        echo 'Process PSS sampled every 100 ms through the first displayed frame.'
        echo
        echo '    fixture,triangles,open_ms,baseline_pss_kib,peak_pss_kib,peak_delta_kib'
        sed 's/^stl_open,/    /;s/[a-z_]*=//g' "$output"
    } >> "$GITHUB_STEP_SUMMARY"
fi
