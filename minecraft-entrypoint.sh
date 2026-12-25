#!/bin/sh
set -eu

DIST_DIR="/opt/minecraft-dist"
LIVE_DIR="/minecraft"

mkdir -p "$LIVE_DIR" "$LIVE_DIR/mods" "$LIVE_DIR/logs" "$LIVE_DIR/world"

copy_file() {
    src="$1"
    dest="$2"
    install -m 0644 "$src" "$dest"
}

# Refresh image-managed binaries on every start so image updates reach the volume.
copy_file "$DIST_DIR/fabric-server-launch.jar" "$LIVE_DIR/fabric-server-launch.jar"

# Migrate versioned jars from older images to the stable image-managed filename.
# Leave other mods alone, and only remove old jars when the replacement exists.
if [ -f "$DIST_DIR/mods/mcpapi.jar" ]; then
    for old_mod in "$LIVE_DIR"/mods/mcpapi-*-fat-remapped.jar; do
        [ -f "$old_mod" ] || continue
        rm -f "$old_mod"
    done
fi

# Same for Fabric API: a jar for an older Minecraft version must not stay next to the current one.
for old_mod in "$LIVE_DIR"/mods/fabric-api-*.jar; do
    [ -f "$old_mod" ] || continue
    [ -f "$DIST_DIR/mods/$(basename "$old_mod")" ] || rm -f "$old_mod"
done

for mod in "$DIST_DIR"/mods/*.jar; do
    [ -e "$mod" ] || continue
    copy_file "$mod" "$LIVE_DIR/mods/$(basename "$mod")"
done

# Seed default config only if it does not already exist in the persistent volume.
for config in server.properties eula.txt; do
    if [ ! -e "$LIVE_DIR/$config" ]; then
        copy_file "$DIST_DIR/$config" "$LIVE_DIR/$config"
    fi
done

chown -R minecraft:minecraft "$LIVE_DIR"

cd "$LIVE_DIR"

# The server runs in a detached tmux session so its console can be attached:
#   docker exec -it -u minecraft minecraft-fabric-server tmux attach
# This shell stays PID 1 to pass docker's stop signal to Java, which saves the world
# before exiting. With tmux as PID 1 the server was killed without saving.
gosu minecraft tmux new-session -d -s minecraft "$@"
server_pid="$(gosu minecraft tmux list-panes -t minecraft -F '#{pane_pid}')"
trap 'kill -TERM "$server_pid" 2>/dev/null || true' TERM INT

# Console output for `docker logs`; the server rotates latest.log when it starts.
tail -n 0 -F "$LIVE_DIR/logs/latest.log" 2>/dev/null &

while kill -0 "$server_pid" 2>/dev/null; do
    sleep 1 &
    wait $! || true
done
