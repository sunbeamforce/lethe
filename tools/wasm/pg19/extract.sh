#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Runs inside the extraction image: libpg_query's own steps, in its own tree (/src), against the PostgreSQL tarball mounted at /pg.tar.bz2.
set -euo pipefail
make extract_source
make node_support
