#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Runs inside the extraction image: libpg_query's own steps, in its own tree (/src), against the PostgreSQL tarball mounted at /pg.tar.bz2.
set -euo pipefail
make extract_source
make node_support
# the container runs as root: on Linux the files it wrote would belong to root and the next steps (as the caller) could not change them
if [ -n "${LETHE_UID:-}" ]; then chown -R "$LETHE_UID:${LETHE_GID:-$LETHE_UID}" /src 2>/dev/null || true; fi          # best effort: Docker Desktop on macOS refuses it and does not need it
