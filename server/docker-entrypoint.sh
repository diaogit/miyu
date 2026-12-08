#!/bin/sh
set -eu

# Zero-dependency entrypoint: only busybox builtins, so the image builds
# without reaching any package repository.
#
# The bind-mounted ./data directory arrives owned by whoever the host uses
# (usually root). Fix ownership so the files are readable when the host browses
# them, then start the server.
DATA_DIR="${DATA_DIR:-/app/data}"
mkdir -p "$DATA_DIR"

if [ "$(id -u)" = "0" ]; then
  # Needs CAP_CHOWN; tolerated if the filesystem refuses (e.g. an SMB/NFS mount).
  chown -R node:node "$DATA_DIR" 2>/dev/null \
    || echo "entrypoint: could not chown $DATA_DIR, continuing anyway" >&2
fi

exec "$@"
