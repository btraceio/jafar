#!/usr/bin/env bash
# test_fork_comment_workflow.sh — .github/workflows/pr-results-comment.yml, which posts the
# combined JUnit report on PRs from forks with a write token, so it must never run the PR's code.
#
# Since 2026-12-02 GitHub reportedly blocks pull_request_target by default on public repositories
# without their own Actions event policy; the workflow's runs ended in startup_failure from
# 2026-12-10. It runs on workflow_run after PR Tests instead. These checks keep it there: the
# trigger, the name it waits for, a checkout of the default branch only, and the poster that takes
# the PR from the run's metadata.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
wf="$repo/.github/workflows/pr-results-comment.yml"
tests_wf="$repo/.github/workflows/pr-tests.yml"

pass=0
fail=0
ok() { printf 'ok   %s\n' "$1"; pass=$((pass + 1)); }
bad() { printf 'FAIL %s\n' "$1"; [ -n "${2:-}" ] && printf '%s\n' "$2"; fail=$((fail + 1)); }
code() { grep -v '^\s*#' "$wf"; } # the workflow without its comments

code | grep -q 'pull_request_target' && bad "pull_request_target is back in the trigger" || ok "no pull_request_target"
code | grep -qE '^\s*workflow_run:\s*$' && ok "triggered by workflow_run" || bad "not triggered by workflow_run"

waits=$(code | sed -n "s/^\s*workflows:\s*\[\s*'\([^']*\)'\s*\]\s*$/\1/p")
name=$(sed -n 's/^name:\s*//p' "$tests_wf" | head -1)
[ -n "$waits" ] && [ "$waits" = "$name" ] && ok "waits for the workflow actually named '$name'" \
    || bad "waits for '$waits', but pr-tests.yml is named '$name'"

code | grep -qE '^\s*ref:' && bad "a checkout names a ref (the PR's code?)" || ok "checkout is the default branch (no ref)"
code | grep -qE 'persist-credentials:\s*false' && ok "the checkout keeps no credentials" || bad "checkout persists credentials"

code | grep -qF 'perf_ab_post.py --comment comment.md --marker test-summary-marker' \
    && ok "posts through perf_ab_post.py under the test-summary marker" || bad "not posted through perf_ab_post.py"
code | grep -qF "head_repository.full_name != github.repository" \
    && ok "runs for fork PRs only" || bad "no fork-only condition"

echo "fork_comment_workflow: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
