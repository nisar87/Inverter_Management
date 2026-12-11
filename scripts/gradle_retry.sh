#!/usr/bin/env bash
# Runs gradle with the given arguments. A dependency download refused by a repository (HTTP 429 or a transient
# "Could not resolve / Could not GET") is retried up to three times with a growing pause; any other failure, such as a
# compile error or a failing test, fails at once so a real defect is never retried into a green run.
set -o pipefail
log="${GRADLE_LOG:-gradle-$$.log}"
for attempt in 1 2 3; do
  gradle "$@" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  [ "$status" -eq 0 ] && exit 0
  if grep -qE "status code 429|Received status code 429|Too Many Requests|Could not GET 'https?://|Could not HEAD 'https?://|Read timed out|Connection reset" "$log" \
     && ! grep -qE "^e: |Compilation error|There were failing tests|tests completed, [0-9]+ failed" "$log"; then
    echo "::warning::Dependency download refused or interrupted (attempt $attempt); retrying after a pause"
    sleep $((attempt * 45))
    continue
  fi
  exit "$status"
done
echo "::error::Dependency downloads still refused after three attempts"
exit 1
