#!/bin/sh
set -eu

# XhRec 2 uses rooms.json (catalog v2) and optional per-platform JSON configs.
# Paths, listen port, TLS and directories are set via XHREC_* in docker-compose.yml.
exec java -jar xhrec.jar "$@"
