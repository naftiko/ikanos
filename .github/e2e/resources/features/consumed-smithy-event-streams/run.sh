#!/usr/bin/env bash
# Copyright 2025-2026 Naftiko
#
# Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
# in compliance with the License. You may obtain a copy of the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software distributed under the License
# is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
# or implied. See the License for the specific language governing permissions and limitations under
# the License.
# run.sh — E2E tests for the consumed-smithy-event-streams feature (#1368)
#
# Called by the workflow with IKANOS_IMAGE, IKANOS_CONTAINER, IKANOS_LIB_DIR and SECRETS_DIR set.
# The workflow's start cannot load this capability: its model sits next to it, and only the
# capability file is mounted there. So this script starts upstream.py, then Ikanos itself, with the
# feature directory mounted and the ikanos-client-smithy module in /app/lib.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
UPSTREAM_PORT=3007

echo "================================================================"
echo "Feature: consumed-smithy-event-streams (tools on :$PORT, upstream on :$UPSTREAM_PORT)"
echo "================================================================"

python3 "$SCRIPT_DIR/upstream.py" "$UPSTREAM_PORT" &
UPSTREAM_PID=$!
trap 'kill "$UPSTREAM_PID" 2> /dev/null || true' EXIT

cleanup_ikanos
LIB_MOUNT=()
if [ -n "${IKANOS_LIB_DIR:-}" ]; then LIB_MOUNT=(-v "${IKANOS_LIB_DIR}:/app/lib:ro"); fi
docker run -d --name "$IKANOS_CONTAINER" --network host \
  -v "$SCRIPT_DIR:/app/feature:ro" \
  "${LIB_MOUNT[@]}" \
  "$IKANOS_IMAGE" serve /app/feature/capability.yml > /dev/null
assert_ready mcp "$PORT" "unused"

# ── 1. The events of an output stream, collected in arrival order ─────────────
run_mcp_test "smithy-output-event-stream" "subscribe" "$PORT" '{"topic":"news","count":3}' \
  "unused" '.topic == "news"' '.texts == ["e0","e1","e2"]'

# ── 2. An empty stream gives an empty array ────────────────────────────────────
run_mcp_test "smithy-empty-output-event-stream" "subscribe" "$PORT" '{"topic":"quiet","count":0}' \
  "unused" '.topic == "quiet"' '(.texts // []) == []'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
