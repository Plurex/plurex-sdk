#!/usr/bin/env bash
# Fails unless this commit's code passed a workflow, in the last run of it on the pull request that brought
# the commit to main. The run is not repeated on main: the ruleset there takes a pull request only when it
# passed on the latest main, so the code it tested is the code its merge made.
#
#   .github/scripts/passed.sh <workflow file>
#
# Needs gh, with a token that reads the repository's contents, actions and pull requests.
set -euo pipefail

workflow=$1

refuse() {
  echo "::error::$1"
  exit 1
}

head=$(gh api "repos/$GITHUB_REPOSITORY/commits/$GITHUB_SHA/pulls" \
  --jq "map(select(.merge_commit_sha == \"$GITHUB_SHA\"))[0].head.sha // empty")
[ -n "$head" ] || refuse "$GITHUB_SHA is not the merge of a pull request"

code() {
  gh api "repos/$GITHUB_REPOSITORY/git/commits/$1" --jq .tree.sha
}
merged=$(code "$GITHUB_SHA")
tested=$(code "$head")
[ "$merged" = "$tested" ] || refuse "The code of $GITHUB_SHA is not that of $head, which its pull request tested"

result=$(gh run list --repo "$GITHUB_REPOSITORY" --workflow "$workflow" --commit "$head" \
  --event pull_request --limit 1 --json status,conclusion --jq '.[0] // empty | "\(.status) \(.conclusion)"')
[ "$result" = "completed success" ] ||
  refuse "$workflow on $head is '${result:-not found}', not a completed success"

echo "$GITHUB_SHA is the code of $head, which passed $workflow"
