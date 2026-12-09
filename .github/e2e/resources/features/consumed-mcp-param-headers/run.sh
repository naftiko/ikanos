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
# run.sh — E2E tests for the consumed-mcp-param-headers feature (#1338)
#
# A consumed MCP adapter, on Restlet's MCP client, against a small upstream (upstream.py)
# whose forecast tool annotates its region argument with x-mcp-header (SEP-2243) and
# refuses a call without the Mcp-Param-Region header: the argument goes as a header, a
# value outside visible ASCII goes Base64-encoded, and the broken tool, whose annotation
# is invalid, is left out and never called.
#
# The workflow starts the consumer before this script, while its upstream is down: with
# discovery off, its client starts on the first call, so the script starts the upstream,
# then calls the consumer. The workflow stops the consumer after.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
UPSTREAM_PORT=3007
UPSTREAM_CONTAINER=ikanos-e2e-param-headers
trap 'docker rm -f "$UPSTREAM_CONTAINER" > /dev/null 2>&1 || true' EXIT

echo "================================================================"
echo "Feature: consumed-mcp-param-headers (tools on :$PORT, upstream on :$UPSTREAM_PORT)"
echo "================================================================"

# ── 1. The upstream, then the consumer, started before it ─────────────────────
docker rm -f "$UPSTREAM_CONTAINER" > /dev/null 2>&1 || true
docker run -d --name "$UPSTREAM_CONTAINER" --network host \
  -v "$SCRIPT_DIR/upstream.py:/app/upstream.py:ro" \
  python:3.12-alpine python -u /app/upstream.py > /dev/null
if ! _wait_for_mcp "$UPSTREAM_PORT" "unused"; then
  docker logs "$UPSTREAM_CONTAINER" || true
  exit 1
fi
assert_ready mcp "$PORT" "unused"

# ── 2. The annotated argument goes as a header ────────────────────────────────
# The upstream refuses the call without Mcp-Param-Region, so a result is the proof;
# query is not annotated, so no other Mcp-Param header goes
run_mcp_test "param-header-mirrored" "forecast" "$PORT" \
  '{"region":"eu-west-1","query":"rain"}' "unused" \
  '.regionHeader == "eu-west-1"' \
  '.otherParamHeaders == []'

# ── 3. A value outside visible ASCII goes Base64-encoded ──────────────────────
# "Zürich" is UTF-8 Base64 "WsO8cmljaA=="
run_mcp_test "param-header-encoded" "forecast" "$PORT" '{"region":"Zürich","query":"sun"}' "unused" \
  '.regionHeader == "=?base64?WsO8cmljaA==?="'

# ── 4. A tool with an invalid annotation is left out ──────────────────────────
run_mcp_expect_error "invalid-annotation-call-fails" "broken" "$PORT" '{"value":"x"}' "unused"
run_mcp_test "invalid-annotation-never-sent" "forecast" "$PORT" '{"region":"eu","query":"wind"}' "unused" \
  '(.called | index("broken")) == null' \
  '(.called | length) >= 3'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
