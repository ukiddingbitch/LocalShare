#!/bin/sh
set -eu
cd "$(dirname "$0")"
if ! command -v python3 >/dev/null 2>&1; then
    printf '%s\n' 'Python 3.11 or newer is required. On Debian install a supported python3 and python3-pip through the system package manager.' >&2
    exit 1
fi
exec python3 -I -S scripts/launch.py "$@"
