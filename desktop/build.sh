#!/bin/sh
set -eu
cd "$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
action=${1:-build}
if [ "$action" = run ]; then exec sh ./gradlew run --no-daemon; fi
sh ./gradlew test portableLibs --no-daemon
if [ "$action" != package ]; then exit 0; fi
: "${JAVA_HOME:?Set JAVA_HOME to a full Linux JDK with jlink}"
destination="build/packages-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$destination/LocalShare/app"
"$JAVA_HOME/bin/jlink" --add-modules java.desktop,java.logging,java.management,java.net.http,jdk.management,jdk.crypto.ec,jdk.unsupported --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output "$destination/LocalShare/runtime"
cp build/portable-libs/*.jar "$destination/LocalShare/app/"
cp README.md THIRD_PARTY_NOTICES.md LICENSE "$destination/LocalShare/app/"
cp -R licenses "$destination/LocalShare/app/"
mkdir "$destination/LocalShare/icons"
cp src/main/resources/icons/localshare-256.png "$destination/LocalShare/icons/localshare.png"
cp tools/create-desktop-entry.sh "$destination/LocalShare/create-desktop-entry.sh"
chmod 755 "$destination/LocalShare/create-desktop-entry.sh"
cat > "$destination/LocalShare/localshare" <<'LAUNCHER'
#!/bin/sh
set -eu
DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
exec "$DIR/runtime/bin/java" -cp "$DIR/app/*" dev.localshare.desktop.MainKt "$@"
LAUNCHER
chmod 755 "$destination/LocalShare/localshare"
tar -czf "$destination/LocalShare-1.1.1-linux-$(uname -m).tar.gz" -C "$destination" LocalShare
printf 'Portable application: %s/LocalShare/localshare\n' "$destination"
