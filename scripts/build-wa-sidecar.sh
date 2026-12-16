#!/usr/bin/env bash
# Build supermux-wa, the WhatsApp (linked number) sidecar, for one target.
#
#   scripts/build-wa-sidecar.sh                       native target, into build/wa-sidecar/out-native
#   scripts/build-wa-sidecar.sh --target macos-arm64  linux-x64 | linux-arm64 | macos-x64 | macos-arm64 | windows-x64
#   scripts/build-wa-sidecar.sh --out DIR             where bin/ and manifest.json land
#   scripts/build-wa-sidecar.sh --test                run the sidecar's Go tests first (native only)
#   scripts/build-wa-sidecar.sh --check-latest        report how far the pinned whatsmeow is behind upstream main
#
# The sidecar is pure Go (whatsmeow + modernc SQLite, CGO off), so every target cross-compiles from any host and
# the binary is static. Output:
#   <out>/bin/supermux-wa[.exe]
#   <out>/manifest.json   {schema, target, protocol, sidecar_version, whatsmeow, go, sha256}
# src/channels/whatsapp-linked/binary.ts verifies the sha256 against the manifest before it execs anything.
#
# Go: the pinned toolchain below. A host with any Go >= 1.21 gets it through Go's own toolchain switch
# (GOTOOLCHAIN, verified against the Go checksum database); a host with no Go at all gets the pinned release
# archive, checked against the sha256 here, under ~/.local/supermux-go/.
set -euo pipefail

GO_VERSION="go1.27.4"
# (a case, not an associative array: macOS still ships bash 3.2)
go_sha256() {
  case "$1" in
    linux-amd64) echo 7226736c2339719cda28fbf3a54d71aa63bcefe376e98cef00034268dab24840 ;;
    linux-arm64) echo 3392582988a273a87ab5043ee1b2c9c17a2c3c00580bf9326c47a2e0aaaeac92 ;;
    darwin-amd64) echo 2b799377704ef12db39bd254995d5c348c9cc8d86562ca817724390e56c38f43 ;;
    darwin-arm64) echo 91a44a2b8a716600ad94a4f143e156116620db8828086a6e3602291be9bd0bb4 ;;
    windows-amd64) echo 178ab98950ac69ab25069307dc6ade79f3816e414cce95b4da166a115cde1e7e ;;
    windows-arm64) echo 9e7a72565792b8ab370b37ac9ac109799237abacb39ff2f541c438b963c0cc64 ;;
  esac
}

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC="$ROOT/sidecars/whatsapp"
TARGET=native
OUT=""
RUN_TESTS=0
CHECK_LATEST=0
VERSION="${SUPERMUX_BUILD_VERSION:-dev}"
while [ $# -gt 0 ]; do
  case "$1" in
    --target) TARGET="$2"; shift 2 ;;
    --out) OUT="$2"; shift 2 ;;
    --test) RUN_TESTS=1; shift ;;
    --check-latest) CHECK_LATEST=1; shift ;;
    --version) VERSION="$2"; shift 2 ;;
    *) echo "build-wa-sidecar.sh: unknown argument $1" >&2; exit 2 ;;
  esac
done

host_os() { case "$(uname -s)" in Linux) echo linux ;; Darwin) echo darwin ;; MINGW*|MSYS*|CYGWIN*|Windows_NT) echo windows ;; *) echo unknown ;; esac; }
host_arch() { case "$(uname -m)" in x86_64|amd64) echo amd64 ;; aarch64|arm64) echo arm64 ;; *) echo unknown ;; esac; }

# ---- Go ----
GO=""
if [ -n "${MUX_GO:-}" ]; then
  GO="$MUX_GO"
elif command -v go >/dev/null 2>&1; then
  GO="$(command -v go)"
elif [ -x "$HOME/.local/godist/go/bin/go" ]; then
  GO="$HOME/.local/godist/go/bin/go"
fi
if [ -n "$GO" ]; then
  # any Go >= 1.21 switches itself to the pinned release (downloaded through the module proxy, checked by sumdb)
  export GOTOOLCHAIN="$GO_VERSION"
else
  key="$(host_os)-$(host_arch)"
  sha="$(go_sha256 "$key")"
  [ -n "$sha" ] || { echo "build-wa-sidecar.sh: no Go on PATH and no pinned Go archive for $key" >&2; exit 1; }
  dest="$HOME/.local/supermux-go/$GO_VERSION"
  if [ ! -x "$dest/go/bin/go" ] && [ ! -x "$dest/go/bin/go.exe" ]; then
    ext=tar.gz; [ "$(host_os)" = windows ] && ext=zip
    tmp="$(mktemp -d)"
    trap 'rm -rf "$tmp"' EXIT
    echo "build-wa-sidecar.sh: fetching $GO_VERSION for $key"
    curl -fsSL "https://go.dev/dl/$GO_VERSION.$key.$ext" -o "$tmp/go.$ext"
    got="$( (sha256sum "$tmp/go.$ext" 2>/dev/null || shasum -a 256 "$tmp/go.$ext") | awk '{print $1}')"
    [ "$got" = "$sha" ] || { echo "build-wa-sidecar.sh: Go archive checksum mismatch ($got)" >&2; exit 1; }
    mkdir -p "$dest"
    if [ "$ext" = zip ]; then (cd "$dest" && unzip -q "$tmp/go.zip"); else tar -C "$dest" -xzf "$tmp/go.tar.gz"; fi
  fi
  GO="$dest/go/bin/go"
  [ -x "$GO" ] || GO="$dest/go/bin/go.exe"
  export GOTOOLCHAIN=local
fi

# a relative --out is relative to where the script was called from, not to the sidecar's sources
case "$OUT" in ""|/*) ;; *) OUT="$PWD/$OUT" ;; esac
cd "$SRC"

if [ "$CHECK_LATEST" = 1 ]; then
  pinned="$("$GO" list -m -f '{{.Version}}' go.mau.fi/whatsmeow)"
  latest="$(GOFLAGS=-mod=mod "$GO" list -m -f '{{.Version}}' go.mau.fi/whatsmeow@main)"
  ts() { echo "$1" | sed -E 's/.*-([0-9]{14})-[0-9a-f]+$/\1/'; }
  p="$(ts "$pinned")"; l="$(ts "$latest")"
  days=$(( ( $(date -u -d "${l:0:8}" +%s 2>/dev/null || date -u -j -f %Y%m%d "${l:0:8}" +%s) - $(date -u -d "${p:0:8}" +%s 2>/dev/null || date -u -j -f %Y%m%d "${p:0:8}" +%s) ) / 86400 ))
  echo "{\"pinned\":\"$pinned\",\"latest\":\"$latest\",\"behind_days\":$days}"
  exit 0
fi

if [ "$TARGET" = native ]; then
  GOOS="$(host_os)"; GOARCH="$(host_arch)"
else
  case "$TARGET" in
    linux-x64) GOOS=linux GOARCH=amd64 ;;
    linux-arm64) GOOS=linux GOARCH=arm64 ;;
    macos-x64) GOOS=darwin GOARCH=amd64 ;;
    macos-arm64) GOOS=darwin GOARCH=arm64 ;;
    windows-x64) GOOS=windows GOARCH=amd64 ;;
    *) echo "build-wa-sidecar.sh: unsupported target '$TARGET'" >&2; exit 2 ;;
  esac
fi
[ -n "$OUT" ] || OUT="$ROOT/build/wa-sidecar/out-$TARGET"
EXE=""; [ "$GOOS" = windows ] && EXE=".exe"

if [ "$RUN_TESTS" = 1 ]; then
  CGO_ENABLED=0 "$GO" vet ./...
  CGO_ENABLED=0 "$GO" test ./...
fi

mkdir -p "$OUT/bin"
BIN="$OUT/bin/supermux-wa$EXE"
CGO_ENABLED=0 GOOS="$GOOS" GOARCH="$GOARCH" "$GO" build -trimpath -buildvcs=false \
  -ldflags "-s -w -X main.SidecarVersion=$VERSION" -o "$BIN.tmp" .
mv -f "$BIN.tmp" "$BIN"

sha256_of() { (sha256sum "$@" 2>/dev/null || shasum -a 256 "$@") | awk '{print $1}'; }
sha="$(sha256_of "$BIN")"
# What the binary was built from: every non-test .go file plus go.mod and go.sum, as "<path>\n<sha256>\n" in
# byte order of path, hashed. A source-checkout broker recomputes this (src/channels/whatsapp-linked/binary.ts,
# sidecarSourceHash) and rebuilds when it differs, so a git pull never leaves a stale sidecar running.
source_sha="$(find . -type f \( \( -name '*.go' ! -name '*_test.go' \) -o -name go.mod -o -name go.sum \) | sed 's#^\./##' | LC_ALL=C sort \
  | while IFS= read -r f; do printf '%s\n%s\n' "$f" "$(sha256_of "$f")"; done | (sha256sum 2>/dev/null || shasum -a 256) | awk '{print $1}')"
wm="$("$GO" list -m -f '{{.Version}}' go.mau.fi/whatsmeow)"
gov="$("$GO" env GOVERSION)"
protocol="$(sed -n 's/^const ProtocolVersion = \([0-9][0-9]*\)$/\1/p' protocol.go)"
cat > "$OUT/manifest.json.tmp" <<JSON
{
  "schema": 1,
  "target": "$GOOS-$GOARCH",
  "protocol": $protocol,
  "sidecar_version": "$VERSION",
  "whatsmeow": "$wm",
  "go": "$gov",
  "binary": "supermux-wa$EXE",
  "sha256": "$sha",
  "source_sha256": "$source_sha"
}
JSON
mv -f "$OUT/manifest.json.tmp" "$OUT/manifest.json"
echo "build-wa-sidecar.sh: $BIN ($GOOS/$GOARCH, whatsmeow $wm, $(wc -c < "$BIN" | tr -d ' ') bytes)"
