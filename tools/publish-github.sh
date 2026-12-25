#!/usr/bin/env bash
# Uploads the current code to the private GitHub repository, as one new commit there.
#
# Your own commits stay on this computer: their old versions of files hold the farm's address and, further back, a
# leaked certificate key. GitHub gets only the files as they are in the last commit, after tools/private-check.sh has
# compared them with the farm's real settings.
#
#   tools/publish-github.sh ["what changed"]
set -euo pipefail
cd "$(dirname "$0")/.."
remote=github; url=https://github.com/TheBasedDoge/bambufarm.git
git config core.hooksPath .githooks
git remote get-url $remote >/dev/null 2>&1 || git remote add $remote "$url"
git remote set-url $remote "$url"
git fetch -q $remote main
last="$(git rev-parse FETCH_HEAD)"; git update-ref refs/remotes/$remote/main "$last"
tree="$(git rev-parse 'HEAD^{tree}')"
if [[ "$(git rev-parse "$last^{tree}")" == "$tree" ]]; then echo "GitHub already has this version."; exit 0; fi
git diff --quiet HEAD -- 2>/dev/null || echo "Note: changes you haven't committed are not included."
message="${1:-$(git log -1 --format=%s)}"
export GIT_AUTHOR_NAME=TheBasedDoge GIT_AUTHOR_EMAIL=78987244+TheBasedDoge@users.noreply.github.com
export GIT_COMMITTER_NAME=$GIT_AUTHOR_NAME GIT_COMMITTER_EMAIL=$GIT_AUTHOR_EMAIL
new="$(git commit-tree "$tree" -p "$last" -m "$message")"
git push $remote "$new:refs/heads/main"
git update-ref refs/remotes/$remote/main "$new"
echo "Uploaded."
