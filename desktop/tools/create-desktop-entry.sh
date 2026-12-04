#!/bin/sh
# Explicit, user-invoked creation only; never registers an OS-wide shortcut.
set -eu
DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
destination=${1:-"$DIR/LocalShare.desktop"}
case "$DIR" in *'
'*) printf 'A desktop entry cannot use a directory containing a newline.\n' >&2; exit 1 ;; esac
if [ -e "$destination" ]; then printf 'Destination already exists.\n' >&2; exit 1; fi
exec_path=$(printf '%s' "$DIR/localshare" | sed 's/%/%%/g; s/[\\"`$]/\\&/g')
icon_path=$(printf '%s' "$DIR/icons/localshare.png" | sed 's/\\/\\\\/g')
printf '[Desktop Entry]\nType=Application\nName=LocalShare\nComment=Local network sharing\nExec="%s"\nIcon=%s\nTerminal=false\nCategories=Network;Utility;\n' "$exec_path" "$icon_path" > "$destination"
chmod 755 "$destination"
printf 'Created %s\n' "$destination"
