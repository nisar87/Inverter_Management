#!/usr/bin/env bash
# Single-command entry point for the emulator runner (which executes each input line separately).
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
: "${RUNNER_TEMP:?RUNNER_TEMP is required}" "${GITHUB_WORKSPACE:?GITHUB_WORKSPACE is required}"
output="$GITHUB_WORKSPACE/quality-profile"
args=("$RUNNER_TEMP/profile-base" "$RUNNER_TEMP/profile-head" "$output")
case "${FINAL_PROFILE:?FINAL_PROFILE is required}" in
  true) args+=("" reverse) ;;
  false) args+=("$RUNNER_TEMP/profile-control") ;;
  *) echo 'FINAL_PROFILE must be true or false' >&2; exit 2 ;;
esac
bash "$here/run_profile.sh" "${args[@]}"
python3 "$here/summarize_profile.py" "$output"
