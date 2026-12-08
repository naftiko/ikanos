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
# run.sh — E2E tests for the dns-rebinding feature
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

echo "================================================================"
echo "Feature: dns-rebinding (MCP adapter on 0.0.0.0:$PORT, allowedHosts: [localhost])"
echo "================================================================"

# The adapter has no authentication: the token is not checked.
assert_ready mcp "$PORT" "unused"

# discover NAME EXPECTED_STATUS EXPECT_JSON_RPC_ERROR [CURL_HEADER_ARGS...]
# Sends server/discover with the extra headers and checks the HTTP status. When
# EXPECT_JSON_RPC_ERROR is "yes", the body must be a JSON-RPC error with id null.
discover() {
  local NAME="$1" EXPECTED="$2" JSON_RPC_ERROR="$3"
  shift 3
  echo ""
  echo "  Test: $NAME  (expected: HTTP $EXPECTED)"
  local OUT STATUS BODY
  # See run_mcp_test for why `|| true` is required here.
  OUT=$(curl -s -w '\n%{http_code}' "http://localhost:$PORT" \
    "$@" \
    -H "Content-Type: application/json" \
    -H "Accept: application/json, text/event-stream" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: server/discover" \
    -d '{"jsonrpc":"2.0","id":1,"method":"server/discover","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"'"$MCP_VERSION"'","io.modelcontextprotocol/clientCapabilities":{}}}}' \
    || true)
  STATUS="${OUT##*$'\n'}"
  BODY="${OUT%$'\n'*}"
  if [ "$STATUS" != "$EXPECTED" ]; then
    echo "  FAIL ✗ — expected HTTP $EXPECTED, got $STATUS"
    echo "    Body: $BODY"
    FAILED=$((FAILED + 1)); return
  fi
  if [ "$JSON_RPC_ERROR" = "yes" ] \
    && ! echo "$BODY" | jq -e '.jsonrpc == "2.0" and .id == null and (.error.code | type == "number")' > /dev/null 2>&1; then
    echo "  FAIL ✗ — the body is not a JSON-RPC error: $BODY"
    FAILED=$((FAILED + 1)); return
  fi
  echo "  PASS ✓ — $NAME (HTTP $STATUS)"
  PASSED=$((PASSED + 1))
}

# ── 1. A rebound Host is refused before the request reaches MCP ────────────────
discover "dns-rebinding-foreign-host-403" 403 yes -H "Host: evil.example.com"

# ── 2. A foreign Origin is refused, even on an allowed Host ────────────────────
discover "dns-rebinding-foreign-origin-403" 403 yes \
  -H "Host: localhost:$PORT" -H "Origin: http://evil.example.com"

# ── 3. The allowed Host is served ──────────────────────────────────────────────
discover "dns-rebinding-localhost-200" 200 no -H "Host: localhost:$PORT"

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
