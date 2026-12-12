#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Runs a command and runs it again, up to CI_RETRY_ATTEMPTS times (default 4), but ONLY when it failed and its output shows Maven Central (or another repository) rate
# limiting, "HTTP 429 Too Many Requests". Shared CI runner addresses get 429 when many jobs download at once. Any other failure, a test failure for example, is returned at once.
# Waits CI_RETRY_WAIT_BASE seconds (default 60) times the attempt number between attempts. Usage: tools/ci-retry.sh <command> [args...]
attempts="${CI_RETRY_ATTEMPTS:-4}"; base="${CI_RETRY_WAIT_BASE:-60}"
for i in $(seq 1 "$attempts"); do
  log="$(mktemp)"
  "$@" 2>&1 | tee "$log"; rc=${PIPESTATUS[0]}
  if [ "$rc" -eq 0 ]; then rm -f "$log"; exit 0; fi
  if [ "$i" -lt "$attempts" ] && grep -qiE "status:? 429|HTTP/[0-9.]+ 429|429 Too Many Requests|too many requests" "$log"; then
    wait=$((base * i)); echo "ci-retry: attempt $i of $attempts failed with HTTP 429 (rate limited); waiting ${wait}s before the next attempt"; rm -f "$log"; sleep "$wait"
  else rm -f "$log"; exit "$rc"; fi
done
