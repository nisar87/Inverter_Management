#!/usr/bin/env bash
# Audit items 1-2: the update from the base (the latest published release, or main for maintenance branches) to this build over a
# used installation — for the first v2.0 release that is v1.0.37 with history.db version 1, migrated forward to the current
# version. The rollback direction is checked when both use the same database versions; otherwise it would be a database
# downgrade, which is not supported and which maint.rollback_check refuses, so it is reported as not applicable.
# These are DEBUG builds (re-signed with a throwaway test key so one can replace the other); the signed release build itself is
# checked separately by the release-verify job.
set -u
U="$RUNNER_TEMP/upgrade"
FAIL=0
echo "UPGRADE_BASE ${UPGRADE_BASE:-?}"
bash scripts/upgrade-check.sh "$U/base.apk" "$U/head.apk" "$RUNNER_TEMP/base" app/schemas update || FAIL=1
if python3 scripts/upgrade_fixture.py same-schemas "$RUNNER_TEMP/base" .; then
  bash scripts/upgrade-check.sh "$U/head.apk" "$U/base.apk" . app/schemas rollback || FAIL=1
else
  echo "UPGRADE_CHECK rollback result=NOT-APPLICABLE (database versions differ: a rollback would be a downgrade, refused by maint.rollback_check)"
fi
exit $FAIL
