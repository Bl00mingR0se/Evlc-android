#!/usr/bin/env bash
# Publishes a short status file and the interesting part of the build log to the
# orphan branch "ci-logs", so a build can be inspected without opening the Actions
# web page (for example from a phone, or by Claude through plain git).
#
# Usage:  push-ci-log.sh <stage>
# Needs:  GH_TOKEN = the workflow's github.token, and "contents: write" permission.
# Reads:  $RUNNER_TEMP/prepare.log, $RUNNER_TEMP/build.log, $RUNNER_TEMP/apk-list.txt
#         (each one only if it exists).
# Optional environment:
#   CI_LOG_BRANCH     branch to publish to (default: ci-logs)
#   CI_LOG_EXTRA_DIR  a directory whose files are added to the bundle as they are
#
# This script never fails the build: every problem is printed and it exits 0.
set -u

stage="${1:-info}"
tmp="${RUNNER_TEMP:-/tmp}"
branch="${CI_LOG_BRANCH:-ci-logs}"

# A "running" push may still be in flight when the build step ends; let it land first so
# the final log is always the last one pushed.
if [ "$stage" = "finished" ]; then sleep 8; fi

work="$(mktemp -d)"
cd "$work" || exit 0

git init -q -b "$branch" || { echo "WARNING: git init failed"; exit 0; }
git config user.name  "github-actions[bot]"
git config user.email "41898282+github-actions[bot]@users.noreply.github.com"

{
  echo "stage:   $stage"
  echo "job:     ${JOB_STATUS:-n/a}"
  echo "run:     #${GITHUB_RUN_NUMBER:-?} (id ${GITHUB_RUN_ID:-?}, attempt ${GITHUB_RUN_ATTEMPT:-?})"
  echo "commit:  ${GITHUB_SHA:-?}"
  echo "time:    $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "url:     ${GITHUB_SERVER_URL:-https://github.com}/${GITHUB_REPOSITORY:-?}/actions/runs/${GITHUB_RUN_ID:-?}"
} > STATUS.txt

{
  date -u +%T
  free -m 2>/dev/null || true
  df -h / 2>/dev/null | tail -n 2 || true
  echo "--- biggest processes (RSS)"
  ps -eo pid,rss,etime,args --sort=-rss 2>/dev/null | head -n 6 | cut -c 1-200 || true
} > resources.txt

if [ -f "$tmp/prepare.log" ]; then
  tail -c 60000 "$tmp/prepare.log" > prepare.log
fi

if [ -f "$tmp/build.log" ]; then
  echo "build.log lines: $(wc -l < "$tmp/build.log")" >> STATUS.txt
  # The end of the log is where a failure is reported; keep it to a size git handles easily.
  tail -n 1500 "$tmp/build.log" | tail -c 250000 > build-tail.log
  # One-line index of the whole log's errors, with line numbers.
  grep -n -E 'FAILURE:|What went wrong|BUILD (FAILED|SUCCESSFUL)|error:|fatal:|Exception|^e: |^### ' \
    "$tmp/build.log" | head -150 > build-index.txt
fi

if [ -f "$tmp/apk-list.txt" ]; then
  cp "$tmp/apk-list.txt" apk-list.txt
fi

if [ -n "${CI_LOG_EXTRA_DIR:-}" ] && [ -d "$CI_LOG_EXTRA_DIR" ]; then
  cp -r "$CI_LOG_EXTRA_DIR"/. .
  # Nested repositories do not belong in the bundle, and GitHub refuses files over 100 MB.
  find . -mindepth 2 -name .git -type d -prune -exec rm -rf {} + 2>/dev/null || true
  find . -path ./.git -prune -o -type f -size +50M -print 2>/dev/null | while read -r big; do
    echo "WARNING: left out (too big): $big"
    rm -f "$big"
  done
fi

# The values of the cloud sign-in must never reach this branch, whatever the build printed: the Actions page masks
# secrets in its log, but this copy of the log is made here and is not masked.
mask_value() {
  local value="$1" file text
  [ "${#value}" -ge 6 ] || return 0
  while IFS= read -r -d '' file; do
    text="$(cat "$file"; printf x)"
    text="${text%x}"
    printf '%s' "${text//"$value"/***}" > "$file"
  done < <(grep -rIlZ --exclude-dir=.git -F -e "$value" . 2>/dev/null)
}
for secret_name in ORG_GRADLE_PROJECT_evlcGoogleClientSecret ORG_GRADLE_PROJECT_evlcGoogleClientId ORG_GRADLE_PROJECT_evlcMicrosoftClientId; do
  mask_value "${!secret_name:-}"
done

git add -A
git commit -q -m "CI log (${branch}): ${stage}, run #${GITHUB_RUN_NUMBER:-?}" || { echo "WARNING: nothing to commit"; exit 0; }

# CI_LOG_REMOTE is only for testing this script against a local repository.
remote="${CI_LOG_REMOTE:-https://x-access-token:${GH_TOKEN:-}@github.com/${GITHUB_REPOSITORY:-}.git}"
# The branch only ever holds the latest log, so replacing it is intended.
if push_out="$(git push -f -q "$remote" "$branch" 2>&1)"; then
  echo "${branch} updated (${stage})"
else
  echo "WARNING: could not push the ${branch} branch (is 'contents: write' allowed for this repo?)"
  printf '%s\n' "$push_out" | sed 's#x-access-token:[^@]*@#x-access-token:***@#g' | tail -n 8
fi
exit 0
