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
# run.sh — E2E tests for the SEP-2575 stateless lifecycle errors (#1304)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET, MCP_SERVER_TOKEN
#
# The workflow starts ikanos before calling this script and stops it after.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
TOKEN="${MCP_SERVER_TOKEN}"
CAPS='"io.modelcontextprotocol/clientCapabilities":{}'
VERSION="\"io.modelcontextprotocol/protocolVersion\":\"$MCP_VERSION\""

echo "================================================================"
echo "Feature: stateless-lifecycle-errors (SEP-2575 on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# expect NAME METHOD PARAMS STATUS CODE [HEADER_VERSION]
# POSTs METHOD with PARAMS as an MCP 2026-07-28 client does (headers included),
# then checks the HTTP status and the JSON-RPC error code.
expect() {
  local NAME="$1" METHOD="$2" PARAMS="$3" STATUS="$4" CODE="$5" HEADER_VERSION="${6:-$MCP_VERSION}"
  echo ""
  echo "  Test: $NAME"
  local OUT BODY GOT_STATUS
  # See run_mcp_test for why `|| true` is required here.
  OUT=$(curl -s -w '\n%{http_code}' "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Accept: application/json, text/event-stream" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $HEADER_VERSION" \
    -H "Mcp-Method: $METHOD" \
    -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"$METHOD\",\"params\":$PARAMS}" || true)
  GOT_STATUS=$(printf '%s\n' "$OUT" | tail -n 1)
  BODY=$(printf '%s\n' "$OUT" | sed '$d')
  if [ "$GOT_STATUS" != "$STATUS" ] \
      || ! echo "$BODY" | jq -e --argjson code "$CODE" '.error.code == $code and .id == 1' > /dev/null 2>&1; then
    echo "  FAIL ✗ — expected HTTP $STATUS with $CODE, got HTTP $GOT_STATUS"
    echo "    Body: $BODY"
    FAILED=$((FAILED + 1)); return
  fi
  LAST_BODY="$BODY"
  echo "  PASS ✓ — $NAME (HTTP $STATUS, $CODE)"
  PASSED=$((PASSED + 1))
}

# ── 1. An incomplete _meta is Invalid params with 400 ────────────────────────
expect "stateless-missing-meta" tools/list '{}' 400 -32602
expect "stateless-missing-protocol-version" tools/list "{\"_meta\":{$CAPS}}" 400 -32602
expect "stateless-missing-client-capabilities" tools/list "{\"_meta\":{$VERSION}}" 400 -32602

# ── 2. An unsupported version names the supported and requested versions ────
expect "stateless-unsupported-version" tools/list \
  "{\"_meta\":{$CAPS,\"io.modelcontextprotocol/protocolVersion\":\"1900-01-01\"}}" 400 -32022 1900-01-01
if echo "$LAST_BODY" | jq -e --arg v "$MCP_VERSION" \
    '.error.data.requested == "1900-01-01" and (.error.data.supported | index($v))' > /dev/null 2>&1; then
  echo "  PASS ✓ — stateless-unsupported-version-data"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — stateless-unsupported-version-data: $LAST_BODY"
  FAILED=$((FAILED + 1))
fi

# server/discover lists every version the error names (SEP-2575)
DISCOVERED=$(curl -s "http://localhost:$PORT" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "Authorization: Bearer $TOKEN" \
  -H "MCP-Protocol-Version: $MCP_VERSION" \
  -H "Mcp-Method: server/discover" \
  -d "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"server/discover\",\"params\":{\"_meta\":{$CAPS,$VERSION}}}" || true)
if jq -e -n --argjson refused "$LAST_BODY" --argjson discovered "$DISCOVERED" \
    '($discovered.result.supportedVersions | length) > 0
      and ($refused.error.data.supported - $discovered.result.supportedVersions) == []' \
    > /dev/null 2>&1; then
  echo "  PASS ✓ — stateless-unsupported-version-discovered"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — stateless-unsupported-version-discovered: $DISCOVERED"
  FAILED=$((FAILED + 1))
fi

# ── 3. A removed method is Method not found with 404 ─────────────────────────
expect "stateless-initialize-not-found" initialize "{\"_meta\":{$CAPS,$VERSION}}" 404 -32601
expect "stateless-ping-not-found" ping "{\"_meta\":{$CAPS,$VERSION}}" 404 -32601

# ── 4. A complete request still works ────────────────────────────────────────
run_mcp_test "stateless-complete-request" read-ship "$PORT" '{}' "$TOKEN" \
  '.name == "Northern Star"'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
