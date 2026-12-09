#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
BRIDGE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$BRIDGE_DIR/../.." && pwd)"

ANDROID_SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  ANDROID_NDK_HOME="$(ls -d "$ANDROID_SDK"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [[ -z "$ANDROID_NDK_HOME" || ! -d "$ANDROID_NDK_HOME" ]]; then
  echo "error: Android NDK not found under $ANDROID_SDK/ndk" >&2
  exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
HOST_TAG="${HOST_OS}-x86_64"
if [[ "$HOST_OS" == "darwin" ]]; then
  HOST_TAG="darwin-x86_64"
fi
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"
READELF="$TOOLCHAIN/llvm-readelf"

# Build all 3 Asuka Android ABIs (arm64-v8a, armeabi-v7a, x86_64).
ABIS="${ABIS:-arm64-v8a armeabi-v7a x86_64}"
OUT_JNILIBS="${OUT_JNILIBS:-$REPO_ROOT/packages/mygo-core/android/src/main/jniLibs}"
OUT_HEADER_DIR="${OUT_HEADER_DIR:-$REPO_ROOT/packages/mygo-core/android/src/main/jni}"

mkdir -p "$OUT_HEADER_DIR"

cd "$BRIDGE_DIR"

# Build using a temporary Go workspace (GOWORK) with:
# 1) 1-line 32-bit int overflow patch for moejs v0.1.0-alpha.11 (armeabi-v7a)
# 2) stripping both Go 1.23+ disallowed //go:linkname directives (net.zoneCache &
#    x/net/internal/socket.zoneCache) in wlynxg/anet v0.0.5 (safe for UDP4 & global IPv6)
# so all 3 ABIs build cleanly on Go 1.27.2 without -checklinkname=0 or mutating GOMODCACHE.
MOEJS_DIR="$(go list -m -f '{{.Dir}}' github.com/MoeForge/moejs)"
ANET_DIR="$(go list -m -f '{{.Dir}}' github.com/wlynxg/anet)"
WORK_TMP="$(mktemp -d)"
trap 'rm -rf "$WORK_TMP"' EXIT
cp -R "$MOEJS_DIR" "$WORK_TMP/moejs"
chmod -R u+w "$WORK_TMP/moejs"
MOEJS_URL="$WORK_TMP/moejs/webapi/internal/whatwgurl/url.go"
if [[ "$(grep -c 'if w\.n > 1<<32-1 {' "$MOEJS_URL")" -ne 1 ]]; then
  echo "error: expected moejs 32-bit overflow pattern not found in $MOEJS_URL" >&2
  exit 1
fi
sed -i.bak 's/if w\.n > 1<<32-1 {/if w.n < 0 || uint64(w.n) > 1<<32-1 {/' "$MOEJS_URL"
rm -f "$MOEJS_URL.bak"

cp -R "$ANET_DIR" "$WORK_TMP/anet"
chmod -R u+w "$WORK_TMP/anet"
ANET_ANDROID="$WORK_TMP/anet/interface_android.go"
if [[ "$(grep -c '^//go:linkname zoneCache' "$ANET_ANDROID")" -ne 2 ]]; then
  echo "error: expected 2 zoneCache //go:linkname lines in $ANET_ANDROID" >&2
  exit 1
fi
sed -i.bak '/^\/\/go:linkname zoneCache/d' "$ANET_ANDROID"
rm -f "$ANET_ANDROID.bak"

cat > "$WORK_TMP/go.work" <<EOF
go 1.27.2

use (
	$BRIDGE_DIR
	$WORK_TMP/moejs
	$WORK_TMP/anet
)
EOF

build_one_abi() {
  local ABI="$1"
  local GOARCH GOARM CC
  case "$ABI" in
    arm64-v8a)
      GOARCH="arm64"
      GOARM=""
      CC="$TOOLCHAIN/aarch64-linux-android24-clang"
      ;;
    armeabi-v7a)
      GOARCH="arm"
      GOARM="7"
      CC="$TOOLCHAIN/armv7a-linux-androideabi24-clang"
      ;;
    x86_64)
      GOARCH="amd64"
      GOARM=""
      CC="$TOOLCHAIN/x86_64-linux-android24-clang"
      ;;
    *)
      echo "error: unsupported ABI $ABI" >&2
      return 1
      ;;
  esac

  if [[ ! -x "$CC" ]]; then
    echo "error: NDK compiler not found at $CC" >&2
    return 1
  fi

  local DEST_DIR="$OUT_JNILIBS/$ABI"
  mkdir -p "$DEST_DIR"
  local OUT_SO="$DEST_DIR/libmygoplugin.so"

  echo "==> Building libmygoplugin.so for $ABI (GOARCH=$GOARCH)"
  env \
    GOWORK="$WORK_TMP/go.work" \
    GOOS=android \
    GOARCH="$GOARCH" \
    ${GOARM:+GOARM="$GOARM"} \
    CGO_ENABLED=1 \
    CC="$CC" \
    CGO_LDFLAGS="-Wl,-z,max-page-size=16384 -Wl,--soname,libmygoplugin.so" \
    go build -buildmode=c-shared -trimpath -ldflags="-s -w" -o "$OUT_SO" ./bridge

  # Keep canonical 64-bit header (LP64) and delete per-ABI duplicate headers inside jniLibs.
  if [[ -f "$DEST_DIR/libmygoplugin.h" ]]; then
    if [[ "$ABI" == "arm64-v8a" ]]; then
      mv "$DEST_DIR/libmygoplugin.h" "$OUT_HEADER_DIR/libmygoplugin.h"
    else
      rm -f "$DEST_DIR/libmygoplugin.h"
    fi
  fi

  local SIZE_H
  SIZE_H="$(ls -lh "$OUT_SO" | awk '{print $5}')"
  echo "    Built $OUT_SO ($SIZE_H)"

  if [[ -x "$READELF" ]]; then
    echo "    Verifying 16KB (0x4000) ELF LOAD segment alignment:"
    local LOAD_LINES BAD_ALIGN
    LOAD_LINES="$("$READELF" -lW "$OUT_SO" | grep -E '^[[:space:]]*LOAD[[:space:]]')"
    if [[ -z "$LOAD_LINES" ]]; then
      echo "error: no ELF LOAD segments found in $OUT_SO" >&2
      return 1
    fi
    echo "$LOAD_LINES"
    BAD_ALIGN="$(echo "$LOAD_LINES" | awk '{ if ($NF != "0x4000") print $0 }')"
    if [[ -n "$BAD_ALIGN" ]]; then
      echo "error: non-16KB LOAD alignment detected in $OUT_SO:" >&2
      echo "$BAD_ALIGN" >&2
      return 1
    fi
  else
    echo "error: llvm-readelf not found at $READELF; cannot assert 16KB alignment" >&2
    return 1
  fi
}

ABI_LIST=($ABIS)
if [[ "${#ABI_LIST[@]}" -le 1 ]]; then
  for ABI in "${ABI_LIST[@]}"; do
    build_one_abi "$ABI"
  done
else
  PIDS=()
  for ABI in "${ABI_LIST[@]}"; do
    build_one_abi "$ABI" > "$WORK_TMP/$ABI.log" 2>&1 &
    PIDS+=("$!")
  done
  STATUS=0
  for i in "${!ABI_LIST[@]}"; do
    ABI="${ABI_LIST[$i]}"
    if ! wait "${PIDS[$i]}"; then
      STATUS=1
    fi
    cat "$WORK_TMP/$ABI.log"
  done
  if [[ "$STATUS" -ne 0 ]]; then
    exit "$STATUS"
  fi
fi
