#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$ROOT"

if [ -f "$HOME/.local/share/rosper-android/env" ]; then
  # shellcheck disable=SC1090
  source "$HOME/.local/share/rosper-android/env"
fi

usage() {
  cat <<'EOF'
Usage: scripts/release.sh [options]

Build, sign, tag, and publish a Rosper Android release.

Options:
  --version X.Y.Z      Release version (defaults to versionName in app/build.gradle).
                       If different from app/build.gradle, bumps versionCode and commits
                       "Bump version to X.Y.Z".
  --notes-file FILE    Read release notes from FILE. If omitted, prompts for notes.
  --skip-tests         Skip cargo test/clippy and Gradle unit tests.
  --no-push            Prepare signed APK, release-assets branch, and local tag only.
  --yes                Skip the final publish confirmation prompt.
  --help               Show this help.

The publish step pushes main, release-assets/vX.Y.Z, and tag vX.Y.Z. Pushing the tag
triggers .github/workflows/release.yml to create the GitHub release with the APK and
SHA256SUMS.
EOF
}

die() {
  echo "error: $*" >&2
  exit 1
}

REQUESTED_VERSION=""
NOTES_FILE=""
SKIP_TESTS=0
NO_PUSH=0
ASSUME_YES=0

while [ "$#" -gt 0 ]; do
  case "$1" in
    --version)
      [ "$#" -ge 2 ] || die "--version requires an argument"
      REQUESTED_VERSION=$2
      shift 2
      ;;
    --version=*)
      REQUESTED_VERSION=${1#*=}
      shift
      ;;
    --notes-file)
      [ "$#" -ge 2 ] || die "--notes-file requires an argument"
      NOTES_FILE=$2
      shift 2
      ;;
    --notes-file=*)
      NOTES_FILE=${1#*=}
      shift
      ;;
    --skip-tests)
      SKIP_TESTS=1
      shift
      ;;
    --no-push)
      NO_PUSH=1
      shift
      ;;
    --yes|-y)
      ASSUME_YES=1
      shift
      ;;
    --help|-h)
      usage
      exit 0
      ;;
    *)
      die "unknown option: $1 (use --help)"
      ;;
  esac
done

command -v git >/dev/null 2>&1 || die "git is required"
command -v sha256sum >/dev/null 2>&1 || die "sha256sum is required"

BRANCH=$(git symbolic-ref --short -q HEAD || true)
[ "$BRANCH" = "main" ] || die "must be run on the main branch (currently '${BRANCH:-detached}')"
git diff --quiet || die "tracked working-tree changes are present; commit or stash them first"
git diff --cached --quiet || die "staged changes are present; commit or stash them first"

current_version=$(sed -nE 's/^[[:space:]]*versionName[[:space:]]+"([^"]+)".*/\1/p' app/build.gradle | head -1)
current_code=$(sed -nE 's/^[[:space:]]*versionCode[[:space:]]+([0-9]+).*/\1/p' app/build.gradle | head -1)
[ -n "$current_version" ] || die "could not read versionName from app/build.gradle"
[ -n "$current_code" ] || die "could not read versionCode from app/build.gradle"

validate_version() {
  [[ "$1" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "version must look like X.Y.Z (got '$1')"
}

tag_exists() {
  git rev-parse -q --verify "refs/tags/v$1" >/dev/null 2>&1
}

remote_ref_exists() {
  git ls-remote --exit-code "$1" "$2" >/dev/null 2>&1
}

version_is_taken() {
  local v=$1
  if tag_exists "$v"; then
    return 0
  fi
  if remote_ref_exists origin "refs/tags/v$v"; then
    return 0
  fi
  if remote_ref_exists origin "refs/heads/release-assets/v$v"; then
    return 0
  fi
  return 1
}

VERSION=""
if [ -n "$REQUESTED_VERSION" ]; then
  validate_version "$REQUESTED_VERSION"
  VERSION=$REQUESTED_VERSION
else
  VERSION=$current_version
  if version_is_taken "$VERSION"; then
    if [ -t 0 ]; then
      echo "Version $VERSION already has a tag or release-assets branch."
      while true; do
        read -r -p "New release version (X.Y.Z): " VERSION
        validate_version "$VERSION"
        if ! version_is_taken "$VERSION"; then
          break
        fi
        echo "Version $VERSION is already taken."
      done
    else
      die "version $VERSION is already released; pass --version X.Y.Z"
    fi
  fi
fi

if version_is_taken "$VERSION"; then
  die "version $VERSION is already released (tag or release-assets branch exists)"
fi

if [ "$VERSION" != "$current_version" ]; then
  validate_version "$VERSION"
  NEXT_CODE=$((current_code + 1))
  echo "Bumping app version: $current_version ($current_code) -> $VERSION ($NEXT_CODE)"
  sed -i -E \
    "s/^([[:space:]]*versionCode[[:space:]]+)[0-9]+/\1${NEXT_CODE}/; s/^([[:space:]]*versionName[[:space:]]+)\"[^\"]+\"/\1\"${VERSION}\"/" \
    app/build.gradle
  git add app/build.gradle
  git commit -m "Bump version to $VERSION"
  current_version=$VERSION
  current_code=$NEXT_CODE
fi

[ "$VERSION" = "$current_version" ] || die "app/build.gradle version is $current_version, expected $VERSION"

cleanup_files=()
cleanup() {
  local f
  for f in "${cleanup_files[@]}"; do
    [ -n "$f" ] && rm -f "$f"
  done
}
trap cleanup EXIT

NOTES_TMP=""
if [ -n "$NOTES_FILE" ]; then
  [ -f "$NOTES_FILE" ] || die "notes file not found: $NOTES_FILE"
  [ -s "$NOTES_FILE" ] || die "notes file is empty: $NOTES_FILE"
else
  if [ ! -t 0 ]; then
    die "no --notes-file supplied and stdin is not interactive; provide --notes-file FILE"
  fi
  NOTES_TMP=$(mktemp)
  cleanup_files+=("$NOTES_TMP")
  echo "Enter release notes for v$VERSION (finish with an empty line):"
  while IFS= read -r line; do
    [ -z "$line" ] && break
    printf '%s\n' "$line" >> "$NOTES_TMP"
  done
  [ -s "$NOTES_TMP" ] || die "release notes cannot be empty"
  NOTES_FILE=$NOTES_TMP
fi

if [ "$SKIP_TESTS" -eq 0 ]; then
  echo "==> Running Rust tests"
  cargo test --locked --manifest-path native/Cargo.toml
  echo "==> Running Rust clippy"
  cargo clippy --locked --manifest-path native/Cargo.toml --all-targets -- -D warnings
fi

echo "==> Building release APK and running unit tests"
if [ "$SKIP_TESTS" -eq 0 ]; then
  ./gradlew testDebugUnitTest :app:assembleRelease --console=plain
else
  ./gradlew :app:assembleRelease --console=plain
fi

UNSIGNED=app/build/outputs/apk/release/app-release-unsigned.apk
[ -f "$UNSIGNED" ] || die "release APK not found at $UNSIGNED"

if [ -z "${ANDROID_HOME:-}" ] || [ ! -d "$ANDROID_HOME/build-tools" ]; then
  die "ANDROID_HOME with build-tools is required"
fi
BUILD_TOOLS=$ANDROID_HOME/build-tools/35.0.0
if [ ! -x "$BUILD_TOOLS/zipalign" ] || [ ! -x "$BUILD_TOOLS/apksigner" ]; then
  BUILD_TOOLS=$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
fi
[ -x "$BUILD_TOOLS/zipalign" ] || die "zipalign not found under $ANDROID_HOME/build-tools"
[ -x "$BUILD_TOOLS/apksigner" ] || die "apksigner not found under $ANDROID_HOME/build-tools"

KEYSTORE=${ROSPER_KEYSTORE:-$HOME/.android/debug.keystore}
KEY_ALIAS=${ROSPER_KEY_ALIAS:-androiddebugkey}
KEYSTORE_PASS=${ROSPER_KEYSTORE_PASS:-android}
KEY_PASS=${ROSPER_KEY_PASS:-android}
[ -f "$KEYSTORE" ] || die "signing keystore not found: $KEYSTORE"

TOOLS_DIR=${ROSPER_TOOLS:-$HOME/.local/share/rosper-android}
RELEASE_DIR="$TOOLS_DIR/release-v$VERSION"
ALIGNED_TMP=$(mktemp --suffix=.apk)
cleanup_files+=("$ALIGNED_TMP")

echo "==> Signing APK"
rm -rf "$RELEASE_DIR"
mkdir -p "$RELEASE_DIR"
SIGNED_APK="$RELEASE_DIR/rosper-v$VERSION.apk"
"$BUILD_TOOLS/zipalign" -f 4 "$UNSIGNED" "$ALIGNED_TMP"
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass "pass:$KEYSTORE_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --v4-signing-enabled false \
  --out "$SIGNED_APK" \
  "$ALIGNED_TMP"
"$BUILD_TOOLS/apksigner" verify "$SIGNED_APK" >/dev/null

if [ -x "$BUILD_TOOLS/aapt2" ]; then
  BADGING=$("$BUILD_TOOLS/aapt2" dump badging "$SIGNED_APK")
  echo "$BADGING" | grep -q "versionCode='$current_code' versionName='$VERSION'" \
    || die "signed APK version does not match $VERSION ($current_code)"
fi

cp "$NOTES_FILE" "$RELEASE_DIR/release-notes.md"
(cd "$RELEASE_DIR" && sha256sum "rosper-v$VERSION.apk" > SHA256SUMS)
git rev-parse HEAD > "$RELEASE_DIR/source-commit"

echo "==> Creating orphan release-assets branch"
TMP_INDEX=$(mktemp)
cleanup_files+=("$TMP_INDEX")
GIT_INDEX_FILE="$TMP_INDEX" git -C "$ROOT" read-tree --empty
GIT_INDEX_FILE="$TMP_INDEX" git -C "$ROOT" --work-tree="$RELEASE_DIR" add \
  "rosper-v$VERSION.apk" SHA256SUMS release-notes.md source-commit
TREE=$(GIT_INDEX_FILE="$TMP_INDEX" git -C "$ROOT" write-tree)
ASSET_COMMIT=$(printf 'Release assets for v%s\n' "$VERSION" | git -C "$ROOT" commit-tree "$TREE")
git -C "$ROOT" update-ref "refs/heads/release-assets/v$VERSION" "$ASSET_COMMIT"

echo
echo "Release prepared:"
echo "  Version:      v$VERSION (versionCode $current_code)"
echo "  Source:       $(git rev-parse HEAD)"
echo "  APK:          $SIGNED_APK"
echo "  SHA256:       $(cut -d' ' -f1 "$RELEASE_DIR/SHA256SUMS")"
echo "  Assets branch: release-assets/v$VERSION ($ASSET_COMMIT)"
echo

if [ "$NO_PUSH" -eq 1 ]; then
  git tag "v$VERSION" HEAD
  echo "Local tag v$VERSION created. --no-push was set; nothing was pushed."
  exit 0
fi

if [ "$ASSUME_YES" -eq 0 ]; then
  if [ -t 0 ]; then
    read -r -p "Push main, release-assets/v$VERSION, and tag v$VERSION to origin to publish? [y/N] " reply
    case "$reply" in
      y|Y|yes|YES) ;;
      *) echo "Aborted; release was built locally but not tagged or pushed."; exit 0 ;;
    esac
  else
    die "publishing requires confirmation; pass --yes (or --no-push to prepare locally)"
  fi
fi

git tag "v$VERSION" HEAD
echo "==> Pushing main"
git push origin main
echo "==> Pushing release assets branch"
git push origin "refs/heads/release-assets/v$VERSION"
echo "==> Pushing tag v$VERSION (triggers GitHub release workflow)"
git push origin "refs/tags/v$VERSION"

echo
echo "Published tag v$VERSION. GitHub Actions will create the release:"
echo "  https://github.com/marktible/Rosper/actions"
echo "  https://github.com/marktible/Rosper/releases/tag/v$VERSION"
