#!/usr/bin/env bash
# Audit item 2: both directions against a used installation — update (base -> this build) and rollback (this build -> base).
set -u
BASE_APK="$RUNNER_TEMP/base/app/build/outputs/apk/debug/app-debug.apk"
HEAD_APK=app/build/outputs/apk/debug/app-debug.apk
FAIL=0
echo "UPGRADE_BASE ${UPGRADE_BASE:-?}"
bash scripts/upgrade-check.sh "$BASE_APK" "$HEAD_APK" "$RUNNER_TEMP/base/app/schemas" update || FAIL=1
bash scripts/upgrade-check.sh "$HEAD_APK" "$BASE_APK" app/schemas rollback || FAIL=1
exit $FAIL
