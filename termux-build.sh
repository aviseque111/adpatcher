#!/usr/bin/env bash
# Builds the AdPatcher APK in the cloud (GitHub Actions) from Termux.
#
#   bash termux-build.sh
#
# Needs a GitHub token (classic: scopes "repo" + "workflow"; or fine-grained with
# Contents, Actions and Workflows read/write plus permission to create repositories).
# Optional env vars: GITHUB_TOKEN, REPO (default: adpatcher), VISIBILITY=public|private (default: public)
set -euo pipefail

cd "$(dirname "$0")"

have() { command -v "$1" >/dev/null 2>&1; }

PKG_REFRESHED=0
install_pkg() {
  if have pkg; then
    if [ "$PKG_REFRESHED" -eq 0 ]; then pkg update -y || true; PKG_REFRESHED=1; fi
    pkg install -y "$1"
  elif have apt-get; then
    if [ "$PKG_REFRESHED" -eq 0 ]; then ${SUDO:-} apt-get update -y || true; PKG_REFRESHED=1; fi
    ${SUDO:-} apt-get install -y "$1"
  else
    echo "Cannot install '$1' automatically: no pkg/apt-get found." >&2
    exit 1
  fi
}

# need <command> <package that provides it>
need() {
  if ! have "$1"; then
    echo "-> installing missing tool: $1 (package $2)"
    install_pkg "$2"
  fi
  have "$1" || { echo "Failed to get '$1'." >&2; exit 1; }
}

need git git
need curl curl
need jq jq
need unzip unzip
need base64 coreutils

TOKEN="${GITHUB_TOKEN:-}"
if [ -z "$TOKEN" ]; then
  read -rsp "GitHub token: " TOKEN
  echo
fi
[ -n "$TOKEN" ] || { echo "No token given." >&2; exit 1; }

REPO="${REPO:-adpatcher}"
VISIBILITY="${VISIBILITY:-public}"
API="https://api.github.com"
PRIVATE=false
[ "$VISIBILITY" = "private" ] && PRIVATE=true

api() { # api METHOD PATH [data]
  local method="$1" path="$2" data="${3:-}"
  if [ -n "$data" ]; then
    curl -fsS -X "$method" -H "Authorization: Bearer $TOKEN" -H "Accept: application/vnd.github+json" \
      -H "X-GitHub-Api-Version: 2022-11-28" -d "$data" "$API$path"
  else
    curl -fsS -X "$method" -H "Authorization: Bearer $TOKEN" -H "Accept: application/vnd.github+json" \
      -H "X-GitHub-Api-Version: 2022-11-28" "$API$path"
  fi
}

echo "-> checking token"
LOGIN="$(api GET /user | jq -r '.login // empty')"
[ -n "$LOGIN" ] || { echo "Token rejected by GitHub." >&2; exit 1; }
echo "   signed in as $LOGIN"

echo "-> creating repo $LOGIN/$REPO (ok if it already exists)"
TMP="$(mktemp)"
CODE="$(curl -s -o "$TMP" -w '%{http_code}' -X POST -H "Authorization: Bearer $TOKEN" \
  -H "Accept: application/vnd.github+json" "$API/user/repos" \
  -d "{\"name\":\"$REPO\",\"private\":$PRIVATE,\"description\":\"AdPatcher Android app\"}")"
case "$CODE" in
  201) echo "   created" ;;
  422) echo "   already exists, reusing" ;;
  *)   echo "   GitHub answered $CODE:"; cat "$TMP"; echo; exit 1 ;;
esac
rm -f "$TMP"

echo "-> pushing project"
[ -d .git ] || git init -q
git symbolic-ref HEAD refs/heads/main
git config user.email "adpatcher@users.noreply.github.com"
git config user.name "AdPatcher"
git add -A
git commit -qm "AdPatcher $(date +%s)" || true
SHA="$(git rev-parse HEAD)"
AUTH="$(printf 'x-access-token:%s' "$TOKEN" | base64 | tr -d '\n')"
git -c "http.extraheader=Authorization: Basic $AUTH" push -q -f "https://github.com/$LOGIN/$REPO.git" main
echo "   pushed $SHA"

echo "-> waiting for the build (usually 3-6 minutes)"
RUN_ID=""
DISPATCHED=0
for i in $(seq 1 240); do
  R="$(api GET "/repos/$LOGIN/$REPO/actions/runs?head_sha=$SHA&per_page=1")"
  RUN_ID="$(echo "$R" | jq -r '.workflow_runs[0].id // empty')"
  if [ -z "$RUN_ID" ]; then
    if [ "$i" -ge 12 ] && [ "$DISPATCHED" -eq 0 ]; then
      echo "   no run started, triggering one manually"
      api POST "/repos/$LOGIN/$REPO/actions/workflows/build.yml/dispatches" '{"ref":"main"}' >/dev/null || true
      DISPATCHED=1
    fi
    sleep 10
    continue
  fi
  STATUS="$(echo "$R" | jq -r '.workflow_runs[0].status')"
  CONCL="$(echo "$R" | jq -r '.workflow_runs[0].conclusion // empty')"
  printf '\r   status: %-12s' "$STATUS"
  if [ "$STATUS" = "completed" ]; then
    echo
    if [ "$CONCL" != "success" ]; then
      echo "Build failed ($CONCL). See: https://github.com/$LOGIN/$REPO/actions/runs/$RUN_ID" >&2
      exit 1
    fi
    break
  fi
  sleep 10
done
[ -n "$RUN_ID" ] && [ "${STATUS:-}" = "completed" ] || { echo "Timed out waiting for the build." >&2; exit 1; }

echo "-> downloading APK"
AID="$(api GET "/repos/$LOGIN/$REPO/actions/runs/$RUN_ID/artifacts" | jq -r '.artifacts[0].id // empty')"
[ -n "$AID" ] || { echo "No artifact found on the run." >&2; exit 1; }
WORK="$(mktemp -d)"
curl -fsSL -H "Authorization: Bearer $TOKEN" -o "$WORK/a.zip" "$API/repos/$LOGIN/$REPO/actions/artifacts/$AID/zip"
unzip -qo "$WORK/a.zip" -d "$WORK"

DEST_DIR="$HOME"
if have termux-setup-storage; then
  if [ ! -d "$HOME/storage/downloads" ]; then
    echo "   asking for storage access (tap Allow)"
    termux-setup-storage || true
    sleep 6
  fi
  [ -d "$HOME/storage/downloads" ] && DEST_DIR="$HOME/storage/downloads"
fi
cp "$WORK/app-debug.apk" "$DEST_DIR/AdPatcher.apk"
rm -rf "$WORK"

echo
echo "Done: $DEST_DIR/AdPatcher.apk"
if have termux-open; then
  echo "Opening the installer..."
  termux-open "$DEST_DIR/AdPatcher.apk" || true
fi
