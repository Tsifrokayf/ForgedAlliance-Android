#!/usr/bin/env bash
# Syncs Tsifrokayf's ForgedAlliance-Android port with the latest upstream Draiget/scfa-re commits,
# refreshes the official-MD5 offline FAF bundle if a newer FAF version is released, rebuilds the
# ARM64 native libraries and release APK, and optionally installs it on connected ADB devices.
#
# Usage:
#   ./sync_upstream.sh                  # fetch + merge Draiget/scfa-re + refresh FAF + build APK
#   ./sync_upstream.sh --install        # also adb install -r onto all connected devices
#   ./sync_upstream.sh --no-faf-refresh # skip checking FAF CDN for newer bundled .nx2 files
#   ./sync_upstream.sh --check-only     # only show new upstream commits without merging/building

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD_DIR="$REPO_ROOT/build/release-android-arm64"
FAF_BUNDLE_DIR="$REPO_ROOT/build/faf-bundle"
OUT_APK="$(dirname "$REPO_ROOT")/ForgedAlliance-arm64.apk"

DO_INSTALL=0
REFRESH_FAF=1
CHECK_ONLY=0
for arg in "$@"; do
  case "$arg" in
    --install) DO_INSTALL=1 ;;
    --no-faf-refresh) REFRESH_FAF=0 ;;
    --check-only) CHECK_ONLY=1 ;;
    *) echo "Unknown flag: $arg" >&2; exit 1 ;;
  esac
done

cd "$REPO_ROOT"

# Ensure upstream remote points to Draiget/scfa-re
if ! git remote get-url upstream >/dev/null 2>&1; then
  git remote add upstream https://github.com/Draiget/scfa-re.git
fi

echo "==> [1/5] Fetching latest commits from Draiget/scfa-re..."
git fetch upstream master --tags

NEW_COUNT=$(git rev-list --count HEAD..upstream/master)
echo "    Upstream commits ahead of current port: $NEW_COUNT"
if [ "$NEW_COUNT" -gt 0 ]; then
  git log --oneline -n 20 HEAD..upstream/master
fi

if [ "$CHECK_ONLY" -eq 1 ]; then
  exit 0
fi

if [ -n "$(git status --porcelain)" ]; then
  echo "ERROR: Working tree has uncommitted changes. Commit or stash them before syncing." >&2
  exit 1
fi

if [ "$NEW_COUNT" -gt 0 ]; then
  echo "==> [2/5] Merging upstream/master into $(git branch --show-current)..."
  if ! git merge --no-edit upstream/master; then
    echo ""
    echo "CONFLICT detected while merging Draiget/scfa-re!" >&2
    echo "Conflicted files:" >&2
    git diff --name-only --diff-filter=U >&2
    echo "Resolve conflicts, run 'git add <files> && git commit', then re-run ./sync_upstream.sh" >&2
    exit 2
  fi
else
  echo "==> [2/5] Engine base is already up to date with Draiget/scfa-re."
fi

# Refresh official-MD5 bundled FAF archive if a newer FAF version is available
if [ "$REFRESH_FAF" -eq 1 ]; then
  echo "==> [3/5] Checking latest FAF release for offline bundle..."
  LATEST_FAF=$(curl -sSI -m 10 "https://github.com/FAForever/fa/releases/latest" \
    | awk -F'/' 'tolower($0) ~ /^location:/ { gsub("\r",""); print $NF }' | tail -n 1 || true)
  CURRENT_FAF=$(cat "$FAF_BUNDLE_DIR/version.txt" 2>/dev/null || echo "0")
  if [[ "$LATEST_FAF" =~ ^[0-9]{4,6}$ ]] && [ "$LATEST_FAF" != "$CURRENT_FAF" ]; then
    echo "    Updating bundled FAF: $CURRENT_FAF -> $LATEST_FAF (official CDN MD5 archives)..."
    TMP_FAF="$FAF_BUNDLE_DIR.new"
    rm -rf "$TMP_FAF"
    mkdir -p "$TMP_FAF/bin" "$TMP_FAF/gamedata"
    CDN_BASE=""
    for base in "https://content.faforever.com/faf/updaterNew/updates_faf_files" \
                "https://content.ru.faforever.com/faf/updaterNew/updates_faf_files"; do
      if curl -fsSL -m 15 "$base/init_faf_${LATEST_FAF}.lua" -o "$TMP_FAF/bin/init_faf.lua"; then
        CDN_BASE="$base"
        break
      fi
    done
    if [ -n "$CDN_BASE" ]; then
      for pkg in effects env etc loc lua meshes mods projectiles textures units; do
        code=$(curl -sS -o "$TMP_FAF/gamedata/${pkg}.nx2" -w "%{http_code}" "$CDN_BASE/${pkg}.${LATEST_FAF}.nx2" || echo 000)
        if [ "$code" = "404" ] && [ "$pkg" != "lua" ] && [ "$pkg" != "units" ]; then
          rm -f "$TMP_FAF/gamedata/${pkg}.nx2"
        elif [ "$code" != "200" ]; then
          echo "    WARN: $pkg.$LATEST_FAF.nx2 returned HTTP $code; keeping previous FAF bundle $CURRENT_FAF."
          rm -rf "$TMP_FAF"
          CDN_BASE=""
          break
        fi
      done
    fi
    if [ -n "$CDN_BASE" ]; then
      printf "%s\n" "$LATEST_FAF" > "$TMP_FAF/version.txt"
      rm -rf "$FAF_BUNDLE_DIR"
      mv "$TMP_FAF" "$FAF_BUNDLE_DIR"
      echo "    Bundled FAF updated to $LATEST_FAF!"
    fi
  else
    echo "    Bundled FAF is current ($CURRENT_FAF)."
  fi
fi

echo "==> [4/5] Building ARM64 native engine (libscfa_client.so + libscfa_import.so)..."
JOBS=$(sysctl -n hw.ncpu 2>/dev/null || nproc)
cmake --build "$BUILD_DIR" --target scfa_client scfa_import -j"$JOBS"

echo "==> [5/5] Building release APK..."
SDK_DIR="${ANDROID_HOME:-}"
if [ -z "$SDK_DIR" ] && [ -f "$BUILD_DIR/CMakeCache.txt" ]; then
  NDK_DIR=$(grep -E '^SCFA_ANDROID_NDK:' "$BUILD_DIR/CMakeCache.txt" | cut -d= -f2 || true)
  [ -n "$NDK_DIR" ] && SDK_DIR="$(dirname "$(dirname "$NDK_DIR")")"
fi
[ -z "$SDK_DIR" ] && [ -d "$HOME/Library/Android/sdk" ] && SDK_DIR="$HOME/Library/Android/sdk"

(
  cd "$REPO_ROOT/android"
  ANDROID_HOME="$SDK_DIR" ./gradlew assembleRelease -PscfaBuildDir=build/release-android-arm64
)
cp "$REPO_ROOT/android/app/build/outputs/apk/release/app-release.apk" "$OUT_APK"
ls -lh "$OUT_APK"

if [ "$DO_INSTALL" -eq 1 ]; then
  for dev in $(adb devices | awk 'NR>1 && $2=="device" {print $1}'); do
    echo "==> Installing APK onto $dev..."
    adb -s "$dev" install -r "$OUT_APK"
  done
fi

echo "==> Done! APK ready at: $OUT_APK"
