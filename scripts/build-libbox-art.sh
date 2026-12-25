#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
UPSTREAM_DIR="${1:?Pass the sing-box-for-android checkout directory}"
UPSTREAM_REPO="https://github.com/SagerNet/sing-box-for-android.git"
UPSTREAM_COMMIT="f87c2ebdb7e34754be751bb5e58926db2fed8f8c"
# sing-box-extended is a third-party fork of sing-box that adds the xhttp transport.
CORE_DIR="$ROOT/.sing-box-extended"
CORE_REPO="https://github.com/shtorm-7/sing-box-extended.git"
CORE_TAG="v1.14.10-extended-2.7.6"
# A moved tag must not silently change what gets into the APK.
CORE_COMMIT="e9c1af7515507aaed92385553fc7add38fbe5d2f"

# GitHub network hiccups must not leave the native-engine build stalled for
# the whole Actions timeout. Bound each operation and retry from a clean clone.
export GIT_TERMINAL_PROMPT=0
git config --global http.lowSpeedLimit 1024
git config --global http.lowSpeedTime 60

git_with_retry() {
  local attempt rc
  for attempt in 1 2 3; do
    if timeout --signal=TERM --kill-after=15s 5m git \
      -c http.lowSpeedLimit=1024 -c http.lowSpeedTime=60 "$@"; then
      return 0
    else
      rc=$?
      echo "[ART-BUILD] Git operation failed (attempt $attempt/3, exit $rc): $*" >&2
      if [[ "${1:-}" == "clone" ]]; then
        local destination="${@: -1}"
        rm -rf "$destination"
      fi
      if [[ "$attempt" -lt 3 ]]; then sleep 5; fi
    fi
  done
  return "$rc"
}

echo "[ART-BUILD] Git clone/fetch operations are bounded to 5 minutes per attempt, with three attempts"

# Prepare the Android source checkout before creating app/libs. The later app
# overlay script expects this directory to be a Git repository, and fetches
# the same pinned upstream commit again before applying ART changes.
if [[ ! -d "$UPSTREAM_DIR/.git" ]]; then
  if [[ -e "$UPSTREAM_DIR" ]]; then
    echo "Upstream path exists but is not a Git checkout: $UPSTREAM_DIR" >&2
    exit 1
  fi
  echo "[ART-BUILD] Cloning pinned Android app source"
  git_with_retry clone --depth 1 "$UPSTREAM_REPO" "$UPSTREAM_DIR"
fi
echo "[ART-BUILD] Fetching pinned Android app commit"
git_with_retry -C "$UPSTREAM_DIR" fetch --depth 1 origin "$UPSTREAM_COMMIT"
git_with_retry -C "$UPSTREAM_DIR" checkout --detach "$UPSTREAM_COMMIT"

if [[ ! -d "$CORE_DIR/.git" ]]; then
  echo "[ART-BUILD] Cloning pinned sing-box core"
  git_with_retry clone --depth 1 --branch "$CORE_TAG" "$CORE_REPO" "$CORE_DIR"
else
  git_with_retry -C "$CORE_DIR" fetch --depth 1 origin "refs/tags/$CORE_TAG:refs/tags/$CORE_TAG"
  git_with_retry -C "$CORE_DIR" checkout --detach "$CORE_TAG"
fi

test "$(git -C "$CORE_DIR" rev-parse HEAD)" = "$CORE_COMMIT" || {
  echo "Core tag $CORE_TAG no longer points at the reviewed commit" >&2
  exit 1
}

# The core is built unmodified: server selection lives in the app (ArtCore).
cd "$CORE_DIR"
GOPATH_DIR="$(go env GOPATH)"
mkdir -p "$GOPATH_DIR/bin"
export PATH="$GOPATH_DIR/bin:$PATH"
echo "[ART-BUILD] Installing gomobile (10 minute limit)"
timeout 10m go install github.com/sagernet/gomobile/cmd/gomobile@v0.1.13
echo "[ART-BUILD] Installing gobind (10 minute limit)"
timeout 10m go install github.com/sagernet/gomobile/cmd/gobind@v0.1.13

# gomobile needs an explicit NDK path; setup-android only guarantees the SDK
# root, while the NDK is installed in a versioned directory.
ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
test -n "$ANDROID_HOME"
ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/28.0.13004108}"
test -s "$ANDROID_NDK_HOME/source.properties"
export ANDROID_HOME
export ANDROID_SDK_HOME="$ANDROID_HOME"
export ANDROID_NDK_HOME
export NDK="$ANDROID_NDK_HOME"
echo "[ART-BUILD] Initializing gomobile (3 minute limit)"
timeout 3m gomobile init

# The Go builder copies AARs to ../sing-box-for-android/app/libs when that
# sibling exists. Use a temporary link so its output lands in this app.
mkdir -p "$UPSTREAM_DIR/app/libs"
LINK="$ROOT/sing-box-for-android"
if [[ ! -e "$LINK" ]]; then
  ln -s "$UPSTREAM_DIR" "$LINK"
  LINK_CREATED=1
else
  LINK_CREATED=0
fi
cleanup() {
  if [[ "$LINK_CREATED" == "1" && -L "$LINK" ]]; then rm "$LINK"; fi
}
trap cleanup EXIT

cd "$CORE_DIR"
echo "[ART-BUILD] Building multi-ABI Android libbox AAR (20 minute hard limit)"
# Do not pass -platform android/arm64 here: gomobile's default android target
# bundles arm, arm64, x86 and x86_64. The APK has an emulator test and a
# universal split, so every ABI it advertises must ship libbox.so.
timeout --signal=TERM --kill-after=30s 20m go run ./cmd/internal/build_libbox -target android
echo "[ART-BUILD] Android libbox AAR build command completed"

test -s "$UPSTREAM_DIR/app/libs/libbox.aar"
test -s "$UPSTREAM_DIR/app/libs/libbox-legacy.aar"
python3 - "$UPSTREAM_DIR/app/libs/libbox.aar" "$UPSTREAM_DIR/app/libs/libbox-legacy.aar" <<'PY'
import sys
import zipfile

required = {"arm64-v8a", "x86_64"}
for path in sys.argv[1:]:
    with zipfile.ZipFile(path) as aar:
        entries = aar.namelist()
    abis = {
        entry.split("/")[1]
        for entry in entries
        if entry.startswith("jni/") and entry.endswith("/libbox.so")
    }
    print(f"{path}: packaged libbox.so ABIs={sorted(abis)}")
    missing = required - abis
    if missing:
        raise SystemExit(f"{path} is missing native libbox.so for: {sorted(missing)}")
PY

echo "Built libbox AARs:"
sha256sum "$UPSTREAM_DIR/app/libs/libbox.aar" "$UPSTREAM_DIR/app/libs/libbox-legacy.aar"
