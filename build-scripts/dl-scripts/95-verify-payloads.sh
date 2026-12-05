#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"
python3 scripts/verify-resolver.py
page_size="$(adb shell getconf PAGE_SIZE | tr -d '\r')"
test "$page_size" = "${EXPECTED_PAGE_SIZE:-16384}"
./gradlew :example-app:connectedDebugAndroidTest \
  "-Pandroid.testInstrumentationRunnerArguments.pageSize=$page_size" \
  -Pandroid.testInstrumentationRunnerArguments.class=org.foss.youtube.next.example.ResolverRuntimeTest
