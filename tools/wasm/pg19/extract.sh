#!/usr/bin/env bash
# Runs inside the extraction image: libpg_query's own steps, in its own tree (/src), against the PostgreSQL tarball mounted at /pg.tar.bz2.
set -euo pipefail
make extract_source
make node_support
