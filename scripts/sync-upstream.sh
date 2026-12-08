#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SUBMODULE_DIR="$REPO_ROOT/vendor/AutoAccounting"
PATCHES_DIR="$REPO_ROOT/patches"

export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}"
export ANDROID_HOME="${ANDROID_HOME:-/root/Android/Sdk}"
export PATH="$JAVA_HOME/bin:$PATH"

cd "$REPO_ROOT"

if [ ! -d "$SUBMODULE_DIR/.git" ] && [ ! -f "$SUBMODULE_DIR/.git" ]; then
  echo "[sync] Initializing submodule vendor/AutoAccounting..."
  git submodule update --init --depth 1 vendor/AutoAccounting
fi

OLD_SHA="$(git -C "$SUBMODULE_DIR" rev-parse HEAD)"
OLD_DESC="$(git -C "$SUBMODULE_DIR" log -1 --oneline)"
echo "[sync] Current upstream commit: $OLD_DESC ($OLD_SHA)"

echo "[sync] Fetching upstream AutoAccounting..."
git -C "$SUBMODULE_DIR" fetch origin --no-tags --depth=50
UPSTREAM_BRANCH="$(git -C "$SUBMODULE_DIR" remote show origin 2>/dev/null | sed -n 's/.*HEAD branch: //p' || true)"
UPSTREAM_BRANCH="${UPSTREAM_BRANCH:-master}"

if [ "${SYNC_CHECK_ONLY:-0}" = "1" ]; then
  NEW_SHA="$(git -C "$SUBMODULE_DIR" rev-parse "origin/$UPSTREAM_BRANCH")"
  if [ "$OLD_SHA" = "$NEW_SHA" ]; then
    echo "[sync] Up to date ($OLD_SHA)."
  else
    echo "[sync] Upstream has new commits: $OLD_SHA -> $NEW_SHA"
    git -C "$SUBMODULE_DIR" log --oneline "$OLD_SHA..$NEW_SHA" || true
  fi
  exit 0
fi

# Reset any stray working-tree edits before fast-forwarding
git -C "$SUBMODULE_DIR" checkout -- .
git -C "$SUBMODULE_DIR" checkout -q "origin/$UPSTREAM_BRANCH"
NEW_SHA="$(git -C "$SUBMODULE_DIR" rev-parse HEAD)"
NEW_DESC="$(git -C "$SUBMODULE_DIR" log -1 --oneline)"

# Verify patches cleanly apply if patches/ exists (expected: 0 patches!)
PATCH_COUNT=0
if [ -d "$PATCHES_DIR" ]; then
  shopt -s nullglob
  for p in "$PATCHES_DIR"/*.patch; do
    PATCH_COUNT=$((PATCH_COUNT + 1))
    echo "[sync] Checking patch: $(basename "$p")"
    git -C "$SUBMODULE_DIR" apply --check "$p"
    git -C "$SUBMODULE_DIR" apply "$p"
  done
  shopt -u nullglob
fi
echo "[sync] Active upstream patches: $PATCH_COUNT (zero-patch composition preferred)"

echo "[sync] Running unit tests and debug APK build..."
./gradlew :wire-crypto:test :upstream-hooks:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug --no-daemon

if command -v python3 >/dev/null 2>&1 && python3 -c "import cryptography" >/dev/null 2>&1; then
  echo "[sync] Running Kotlin <-> Python wire crypto interop test..."
  python3 "$REPO_ROOT/scripts/test-crypto-interop.py"
fi

echo ""
echo "================ UPSTREAM SYNC SUMMARY ================"
echo "Submodule : vendor/AutoAccounting (origin/$UPSTREAM_BRANCH)"
echo "Before    : $OLD_SHA ($OLD_DESC)"
echo "After     : $NEW_SHA ($NEW_DESC)"
echo "Patches   : $PATCH_COUNT"
if [ "$OLD_SHA" != "$NEW_SHA" ]; then
  echo "Changes   :"
  git -C "$SUBMODULE_DIR" log --oneline "$OLD_SHA..$NEW_SHA" || true
else
  echo "Changes   : Already at latest upstream commit."
fi
echo "APK       : $REPO_ROOT/app/build/outputs/apk/debug/app-debug.apk"
echo "======================================================="
