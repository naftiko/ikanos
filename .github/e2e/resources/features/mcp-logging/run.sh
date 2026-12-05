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
# run.sh — E2E tests for the mcp-logging feature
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
# Written into secrets.yaml by the workflow before the container starts.
TOKEN="${MCP_SERVER_TOKEN}"
# The token the capability sends to the registry: no log message may show it.
REGISTRY_TOKEN=$(sed -n 's/^registry-bearer-token: *//p' "$SECRETS_DIR/secrets.yaml" | tr -d '"\r')

echo "================================================================"
echo "Feature: mcp-logging (notifications/message on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# The Content-Type of the last call_tool, which runs in a subshell.
TYPE_FILE=$(mktemp)
trap 'rm -f "$TYPE_FILE"' EXIT

# call_tool TOOL META_JSON
# Sends tools/call for TOOL with META_JSON merged into params._meta, accepting
# JSON and SSE as MCP clients do. Prints the JSON messages of the response as
# a JSON array (the data lines of an SSE body, or the JSON body) and writes the
# Content-Type to $TYPE_FILE.
call_tool() {
  local TOOL="$1" META="$2"
  local BODY
  BODY=$(jq -cn --argjson meta "$META" --arg tool "$TOOL" --arg version "$MCP_VERSION" \
    '{jsonrpc: "2.0", id: 1, method: "tools/call",
      params: {name: $tool, arguments: {},
        _meta: ({"io.modelcontextprotocol/protocolVersion": $version,
          "io.modelcontextprotocol/clientCapabilities": {}} + $meta)}}')
  local HEADERS
  HEADERS=$(mktemp)
  local OUT
  # See run_mcp_test for why `|| true` is required here.
  OUT=$(curl -s -N -D "$HEADERS" "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Accept: application/json, text/event-stream" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: tools/call" \
    -H "Mcp-Name: $TOOL" \
    -d "$BODY" || true)
  grep -i '^content-type:' "$HEADERS" | head -n 1 | cut -d' ' -f2- | tr -d '\r' > "$TYPE_FILE"
  rm -f "$HEADERS"
  if grep -qi 'text/event-stream' "$TYPE_FILE"; then
    printf '%s\n' "$OUT" | sed -n 's/^data: \{0,1\}//p' | jq -cs '.'
  else
    printf '%s\n' "$OUT" | jq -cs '.'
  fi
}

# check NAME MESSAGES JQ_VALIDATIONS...
check() {
  local NAME="$1" MESSAGES="$2"
  shift 2
  echo ""
  echo "  Test: $NAME"
  local RULE
  for RULE in "$@"; do
    if ! echo "$MESSAGES" | jq -e "$RULE" > /dev/null 2>&1; then
      echo "  FAIL ✗ — validation failed: $RULE"
      echo "    Messages: $MESSAGES"
      echo "    Content-Type: $(cat "$TYPE_FILE")"
      FAILED=$((FAILED + 1)); return
    fi
  done
  echo "  PASS ✓ — $NAME"
  PASSED=$((PASSED + 1))
}

# ── 1. logLevel debug: every message, then the result ────────────────────────
DEBUG=$(call_tool compare-ships '{"io.modelcontextprotocol/logLevel":"debug"}')
TYPE=$(cat "$TYPE_FILE")
check "mcp-logging-sse-response" "$(jq -cn --arg type "$TYPE" '{type: $type}')" \
  '.type | startswith("text/event-stream")'
check "mcp-logging-debug-messages-then-result" "$DEBUG" \
  'length == 7' \
  '.[0:6] | all(.method == "notifications/message" and (has("id") | not))' \
  '.[0].params == {level: "info", logger: "ikanos.call", data: "Tool '"'"'compare-ships'"'"' started"}' \
  '.[1].params.data == "Step '"'"'first-ship'"'"' (call registry.get-ship) started"' \
  '.[1].params.level == "debug" and .[1].params.logger == "ikanos.steps"' \
  '.[2].params.data | test("^Step '"'"'first-ship'"'"' \\(call registry.get-ship\\) finished in [0-9]+ ms$")' \
  '.[5].params.data | test("^Tool '"'"'compare-ships'"'"' finished in [0-9]+ ms$")' \
  '.[6].id == 1' \
  '.[6].result.structuredContent.first == "Northern Star"' \
  '.[6].result.structuredContent.second == "Pacific Dawn"'

# ── 2. logLevel info: the less severe step messages are left out ─────────────
INFO=$(call_tool compare-ships '{"io.modelcontextprotocol/logLevel":"info"}')
check "mcp-logging-level-filters-messages" "$INFO" \
  'length == 3' \
  '.[0:2] | all(.params.level == "info")' \
  '.[2].result.structuredContent.first == "Northern Star"'

# ── 3. No logLevel: the plain JSON answer, no message ────────────────────────
NONE=$(call_tool compare-ships '{}')
TYPE=$(cat "$TYPE_FILE")
check "mcp-logging-json-without-level" "$(jq -cn --arg type "$TYPE" '{type: $type}')" \
  '.type | startswith("application/json")'
check "mcp-logging-no-message-without-level" "$NONE" \
  'length == 1' \
  '.[0].result.structuredContent.first == "Northern Star"'

# ── 4. A failed step: logged at error level with its status, no secret ───────
FAILED_STEP=$(call_tool read-unknown-ship '{"io.modelcontextprotocol/logLevel":"debug"}')
check "mcp-logging-failed-step-at-error-level" "$FAILED_STEP" \
  'any(.[]; .params.level == "error" and (.params.data | test("^Step '"'"'unknown-ship'"'"' \\(call registry.get-ship\\) failed after [0-9]+ ms: upstream answered HTTP [0-9]+$")))' \
  '.[-1].id == 1'
if [ -n "$REGISTRY_TOKEN" ] && printf '%s' "$DEBUG$FAILED_STEP" \
    | jq -c '[.[] | select(.method == "notifications/message")]' 2>/dev/null \
    | grep -qF "$REGISTRY_TOKEN"; then
  echo ""
  echo "  FAIL ✗ — mcp-logging-no-secret: a log message carries the registry token"
  FAILED=$((FAILED + 1))
else
  echo ""
  echo "  PASS ✓ — mcp-logging-no-secret"
  PASSED=$((PASSED + 1))
fi

# ── 5. An invalid logLevel is refused with -32602 ────────────────────────────
INVALID=$(call_tool compare-ships '{"io.modelcontextprotocol/logLevel":"verbose"}')
check "mcp-logging-invalid-level-refused" "$INVALID" \
  'length == 1' \
  '.[0].error.code == -32602'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
