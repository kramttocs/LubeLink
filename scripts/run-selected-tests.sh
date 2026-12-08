#!/usr/bin/env bash
# Runs a filtered selection of the JVM unit tests and fails unless every selection executed: a selection whose tests
# were skipped or did not run fails, though Gradle itself may pass. Use it for every filtered run whose result you rely
# on: the JVM screen tour, before/after records.
#
# Usage: scripts/run-selected-tests.sh <selector>... [-- -Plubelink.<name>=<value>...]
#   e.g. scripts/run-selected-tests.sh '*ScreenTour' -- -Plubelink.screenTour=true
#
# The selectors are the only filters Gradle gets, and every one is checked: after "--" only project properties named
# lubelink.* are accepted (no further --tests, no Gradle options). The test task always executes: it runs with
# --rerun and --no-build-cache, and the run fails unless Gradle reports the task as executed (not FROM-CACHE,
# UP-TO-DATE, SKIPPED or NO-SOURCE). Then tools/ci/selected_tests.py, on results written by this run: each selector
# must match a case that ran and was not skipped, and none may fail. Gradle, the task check and the selection check
# are each judged by their own exit status.
#
# A screen tour (-Plubelink.screenTour=true) starts from an empty app/build/screen-tour, and only when every check
# passed does tools/ci/tour_manifest.py write app/build/screen-tour/tour-manifest.json: the commit and uncommitted
# changes the pictures were drawn from, the selectors and properties, and every file's SHA-256, so a later check can
# credit the pictures only when that manifest matches the source in front of it (tools/ci/tour_manifest.py verify).
# Outside a Git checkout the tour still runs and is checked, but no manifest is written (it needs the commit).
set -u
cd "$(dirname "$0")/.."
task=:app:testDebugUnitTest
selectors=()
props=()
while [ $# -gt 0 ]; do
  if [ "$1" = "--" ]; then
    shift
    for a in "$@"; do
      if [[ "$a" =~ ^-Plubelink\.[A-Za-z0-9_.]+=[^[:space:]]*$ ]]; then props+=("$a"); else
        echo "Refused: only -Plubelink.<name>=<value> may follow --; filters and Gradle options are this script's own: $a" >&2
        exit 2
      fi
    done
    break
  fi
  case "$1" in
    -*|'') echo "Refused: a selector is a class, class.method or pattern, not an option: $1" >&2; exit 2 ;;
  esac
  selectors+=("$1"); shift
done
[ "${#selectors[@]}" -gt 0 ] || { echo "Usage: $0 <selector>... [-- -Plubelink.<name>=<value>...]" >&2; exit 2; }
# One run at a time in this tree: a second run would clear and refill the results this one checks.
lock=app/build/run-selected-tests.lock
mkdir -p app/build && mkdir "$lock" 2>/dev/null || {
  echo "Refused: another scripts/run-selected-tests.sh is running here (remove $lock if none is)" >&2; exit 2; }
results=app/build/test-results/testDebugUnitTest
log=$(mktemp) || { rmdir "$lock"; exit 1; }
trap 'rm -f "$log"; rmdir "$lock"' EXIT
rm -rf "$results" || { echo "FAIL: could not clear $results" >&2; exit 1; }
tour=no
for p in ${props[@]+"${props[@]}"}; do [ "$p" = -Plubelink.screenTour=true ] && tour=yes; done
pictures=app/build/screen-tour
manifest=no
if [ "$tour" = yes ]; then
  rm -rf "$pictures" || { echo "FAIL: could not clear $pictures" >&2; exit 1; }
  if git rev-parse --is-inside-work-tree > /dev/null 2>&1; then
    manifest=yes
    before=$(mktemp) || exit 1
    trap 'rm -f "$log" "$before"; rmdir "$lock"' EXIT
    python3 -I tools/ci/tour_manifest.py fingerprint > "$before" || { echo "FAIL: no source fingerprint" >&2; exit 1; }
  else
    echo "Not a Git checkout: the tour runs and is checked, but no tour-manifest.json is written"
  fi
fi
since=$(date +%s)
filters=()
for s in "${selectors[@]}"; do filters+=(--tests "$s"); done
./gradlew --console=plain --no-build-cache "$task" --rerun "${filters[@]}" ${props[@]+"${props[@]}"} 2>&1 | tee "$log"
gradle_status=${PIPESTATUS[0]}
# Executed means Gradle's plain line for the task has no outcome label after it (tools/ci/gradle_ran.py).
python3 tools/ci/gradle_ran.py "$log" "$task"
task_status=$?
python3 tools/ci/selected_tests.py "$results" --since "$since" "${selectors[@]}"
check_status=$?
[ "$gradle_status" = 0 ] || echo "FAIL: Gradle exited $gradle_status"
[ "$gradle_status" = 0 ] && [ "$task_status" = 0 ] && [ "$check_status" = 0 ] || exit 1
if [ "$manifest" = yes ]; then
  python3 -I tools/ci/tour_manifest.py write "$pictures" "$before" "${selectors[@]}" "${props[@]}" || exit 1
fi
