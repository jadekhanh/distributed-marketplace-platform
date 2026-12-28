#!/usr/bin/env bash
# Scans the whole git history with a pinned, checksum-verified gitleaks and its default rules. Matches are
# redacted. Set GITLEAKS to an existing binary to skip the download (the download is Linux only).
set -euo pipefail
cd "$(dirname "$0")/../.."
VERSION=8.30.1
if [ -z "${GITLEAKS:-}" ]; then
  case "$(uname -m)" in
    x86_64) arch=x64; sum=551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb ;;
    aarch64) arch=arm64; sum=e4a487ee7ccd7d3a7f7ec08657610aa3606637dab924210b3aee62570fb4b080 ;;
    *) echo "unsupported architecture" >&2; exit 2 ;;
  esac
  dir=$(mktemp -d)
  curl -sSfL -o "$dir/gitleaks.tar.gz" \
    "https://github.com/gitleaks/gitleaks/releases/download/v$VERSION/gitleaks_${VERSION}_linux_$arch.tar.gz"
  echo "$sum  $dir/gitleaks.tar.gz" | sha256sum -c -
  tar -xzf "$dir/gitleaks.tar.gz" -C "$dir" gitleaks
  GITLEAKS="$dir/gitleaks"
fi
# a shallow clone would silently scan only the last commit
if [ "$(git rev-parse --is-shallow-repository)" = true ]; then echo "shallow clone: fetch full history" >&2; exit 2; fi
"$GITLEAKS" git . --redact --no-banner --verbose
