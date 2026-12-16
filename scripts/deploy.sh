#!/usr/bin/env bash
# Deploy the stack to the demo server: build the mod here, sync the sources, build the images there.
# Usage: scripts/deploy.sh [ssh-host] [remote-dir]
# The server needs Docker and a .env in remote-dir (see "Demo server" in README.md).
set -euo pipefail

HOST="${1:-veepl.ca}"
DIR="${2:-/opt/minecraft-mcp-api}"
cd "$(dirname "$0")/.."

for f in mods/fabric-server-launch.jar eula.txt server.properties starlark-service/starlark-to-nbt/lib starlark-service/nbt-image-gen/pyproject.toml; do
    [ -e "$f" ] || { echo "Missing $f (see DOCKER_SETUP.md; submodules: git submodule update --init)" >&2; exit 1; }
done
ssh "$HOST" "test -f '$DIR/.env'" || { echo "No $DIR/.env on $HOST" >&2; exit 1; }

./gradlew prepareDocker

EXCLUDES=(--exclude=.git --exclude=.env --exclude=.venv --exclude=mcp-env --exclude=__pycache__
    --exclude=.pytest_cache --exclude='*.egg-info' --exclude=.DS_Store --exclude='*.so')

# Only what the image builds and compose need; -R keeps the paths.
rsync -azR --delete "${EXCLUDES[@]}" --exclude=target --exclude=training-samples \
    docker-compose.yml Caddyfile minecraft.Dockerfile minecraft-entrypoint.sh .dockerignore \
    server.properties eula.txt mods build/docker mcp schematic-service starlark-service \
    "$HOST:$DIR/"

if [ -d schematic-service-data/Schematics-nbt ]; then
    rsync -az --delete "${EXCLUDES[@]}" schematic-service-data/ "$HOST:$DIR/schematic-service-data/"
fi

# Scripts saved on the server live here too, so only seed it once.
if ! ssh "$HOST" "test -d '$DIR/starlark-library'"; then
    rsync -az "${EXCLUDES[@]}" starlark-library/ "$HOST:$DIR/starlark-library/"
fi

# Caddy doesn't watch its mounted config, and rsync replaces the file, so recreate it.
ssh "$HOST" "cd '$DIR' && docker compose up -d --build --remove-orphans && docker compose up -d --no-deps --force-recreate caddy && docker compose ps"
