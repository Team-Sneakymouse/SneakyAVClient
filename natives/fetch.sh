#!/usr/bin/env bash
# Puts the Windows and Mac decoders into natives/<platform>/ before a release build: those of the last run of the
# "Natives" workflow on this branch (or the one given) that passed, tests on every system included. Needs gh, logged in.
#   natives/fetch.sh [branch]
set -euo pipefail
cd "$(dirname "$0")/.."
BRANCH=${1:-$(git branch --show-current)}
read -r RUN SHA < <(gh run list --workflow natives.yml --branch "$BRANCH" --event push --status success -L 1 \
  --json databaseId,headSha --jq '.[]|"\(.databaseId) \(.headSha)"') || { echo "no passed run on $BRANCH" >&2; exit 1; }
# only what our own repository built, from a commit this one comes from, the way it is built now
REPO=$(gh repo view --json nameWithOwner --jq .nameWithOwner)
[ "$(gh api "repos/$REPO/actions/runs/$RUN" --jq .head_repository.full_name)" = "$REPO" ] || { echo "run $RUN isn't of $REPO itself" >&2; exit 1; }
git merge-base --is-ancestor "$SHA" HEAD || { echo "run $RUN is of $SHA, which this commit doesn't come from" >&2; exit 1; }
git diff --quiet "$SHA" -- natives/build_dav1d.sh .github/workflows/natives.yml || { echo "how it is built has changed since that run ($SHA): push it and let the workflow pass" >&2; exit 1; }
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
for P in windows-x64 macos-arm64 macos-x64; do gh run download "$RUN" -n "$P" -D "$TMP/$P"; done
for P in windows-x64 macos-arm64 macos-x64; do
  mkdir -p "natives/$P"
  cp "$TMP/$P"/*dav1d* "natives/$P/"
done
echo "from run $RUN ($SHA):"
sha256sum natives/*/*dav1d*
