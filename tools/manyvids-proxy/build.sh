#!/usr/bin/env bash
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
version="${AGORA_GO_SERVER_SDK_VERSION:-2.2.8}"
sdk_dir="${AGORA_GO_SERVER_SDK_DIR:-$HOME/.cache/xhrec/Agora-Golang-Server-SDK}"

if [[ ! -f "$sdk_dir/go_sdk/agoraservice/agora_service.go" ]]; then
  mkdir -p "$(dirname "$sdk_dir")"
  git clone --depth 1 --branch "release/$version" \
    https://github.com/AgoraIO-Extensions/Agora-Golang-Server-SDK.git "$sdk_dir"
fi

# The Go SDK's cgo directives locate its native headers and libraries relative to
# its own checkout. make deps downloads the platform libraries/headers.
(cd "$sdk_dir" && make deps)

cd "$here"
mkdir -p bin
work_file="$(mktemp "${TMPDIR:-/tmp}/manyvids-proxy-go.work.XXXXXX")"
trap 'rm -f "$work_file"' EXIT
cat > "$work_file" <<EOF
go 1.23.0

use (
	"$here"
	"$sdk_dir"
)
EOF

printf 'Building manyvids-proxy with Agora Go Server SDK %s…\n' "$version"
GOWORK="$work_file" go build -trimpath -ldflags "-s -w" -o "$here/bin/manyvids-proxy" .

# Keep the native libraries used by the Go SDK next to the binary. Kotlin's
# launcher prepends bin/native to DYLD_LIBRARY_PATH / LD_LIBRARY_PATH.
case "$(uname -s)" in
  Darwin)
    native_src="$sdk_dir/agora_sdk_mac"
    native_glob='*.dylib'
    ;;
  Linux)
    native_src="$sdk_dir/agora_sdk"
    native_glob='*.so'
    ;;
  *)
    echo "Unsupported OS $(uname -s); Agora Server Gateway runs on Linux or macOS for development." >&2
    exit 1
    ;;
esac
rm -rf "$here/bin/native"
mkdir -p "$here/bin/native"
find "$native_src" -maxdepth 1 -type f -name "$native_glob" -exec cp -f {} "$here/bin/native/" \;
printf 'Built %s\n' "$here/bin/manyvids-proxy"
printf 'Native libraries copied to %s\n' "$here/bin/native"
