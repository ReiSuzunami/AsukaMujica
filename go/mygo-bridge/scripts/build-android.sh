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

# Build using a temporary Go workspace (GOWORK) with a 1-line 32-bit int overflow
# patch for moejs v0.1.0-alpha.11 (webapi/internal/whatwgurl/url.go:194) so
# armeabi-v7a builds cleanly without vendoring 17 MiB or mutating GOMODCACHE.
MOEJS_DIR="$(go list -m -f '{{.Dir}}' github.com/MoeForge/moejs)"
WORK_TMP="$(mktemp -d)"
trap 'rm -rf "$WORK_TMP"' EXIT
cp -R "$MOEJS_DIR" "$WORK_TMP/moejs"
chmod -R u+w "$WORK_TMP/moejs"
sed -i.bak 's/if w\.n > 1<<32-1 {/if w.n < 0 || uint64(w.n) > 1<<32-1 {/' "$WORK_TMP/moejs/webapi/internal/whatwgurl/url.go"
rm -f "$WORK_TMP/moejs/webapi/internal/whatwgurl/url.go.bak"
cat > "$WORK_TMP/go.work" <<EOF
go 1.27.2

use (
	$BRIDGE_DIR
	$WORK_TMP/moejs
)
EOF

for ABI in $ABIS; do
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
      exit 1
      ;;
  esac

  if [[ ! -x "$CC" ]]; then
    echo "error: NDK compiler not found at $CC" >&2
    exit 1
  fi

  DEST_DIR="$OUT_JNILIBS/$ABI"
  mkdir -p "$DEST_DIR"
  OUT_SO="$DEST_DIR/libmygoplugin.so"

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

  SIZE_H="$(ls -lh "$OUT_SO" | awk '{print $5}')"
  echo "    Built $OUT_SO ($SIZE_H)"

  if [[ -x "$READELF" ]]; then
    echo "    Verifying 16KB (0x4000) ELF LOAD segment alignment:"
    LOAD_LINES="$("$READELF" -lW "$OUT_SO" | grep -E '^[[:space:]]*LOAD[[:space:]]')"
    if [[ -z "$LOAD_LINES" ]]; then
      echo "error: no ELF LOAD segments found in $OUT_SO" >&2
      exit 1
    fi
    echo "$LOAD_LINES"
    BAD_ALIGN="$(echo "$LOAD_LINES" | awk '{ if ($NF != "0x4000") print $0 }')"
    if [[ -n "$BAD_ALIGN" ]]; then
      echo "error: non-16KB LOAD alignment detected in $OUT_SO:" >&2
      echo "$BAD_ALIGN" >&2
      exit 1
    fi
  else
    echo "error: llvm-readelf not found at $READELF; cannot assert 16KB alignment" >&2
    exit 1
  fi
done
