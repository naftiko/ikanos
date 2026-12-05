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
# run.sh — E2E tests for the tool-progress feature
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
TOOL="compare-ships"
# Written into secrets.yaml by the workflow before the container starts.
TOKEN="${MCP_SERVER_TOKEN}"

echo "================================================================"
echo "Feature: tool-progress (notifications/progress on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# The Content-Type of the last call_tool, which runs in a subshell.
TYPE_FILE=$(mktemp)
trap 'rm -f "$TYPE_FILE"' EXIT

# call_tool META_JSON
# Sends tools/call for $TOOL with META_JSON merged into params._meta, accepting
# JSON and SSE as MCP clients do. Prints the JSON messages of the response as
# a JSON array (the data lines of an SSE body, or the JSON body) and writes the
# Content-Type to $TYPE_FILE.
call_tool() {
  local META="$1"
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

# ── 1. With a progressToken: an SSE stream of progress, then the result ──────
WITH_TOKEN=$(call_tool '{"progressToken":"e2e-progress"}')
TYPE=$(cat "$TYPE_FILE")
check "tool-progress-sse-response" "$(jq -cn --arg type "$TYPE" '{type: $type}')" \
  '.type | startswith("text/event-stream")'
check "tool-progress-notifications-then-result" "$WITH_TOKEN" \
  'length == 4' \
  '.[0:3] | all(.method == "notifications/progress" and (has("id") | not))' \
  '.[0:3] | all(.params.progressToken == "e2e-progress" and .params.total == 2)' \
  '[.[0:3][].params.progress] == [0, 1, 2]' \
  '.[1].params.message == "first-ship done"' \
  '.[2].params.message == "second-ship done"' \
  '.[3].id == 1' \
  '.[3].result.structuredContent.first == "Northern Star"' \
  '.[3].result.structuredContent.second == "Pacific Dawn"'

# ── 2. Without a token: the plain JSON answer, no notification ───────────────
WITHOUT_TOKEN=$(call_tool '{}')
TYPE=$(cat "$TYPE_FILE")
check "tool-progress-json-without-token" "$(jq -cn --arg type "$TYPE" '{type: $type}')" \
  '.type | startswith("application/json")'
check "tool-progress-no-notification-without-token" "$WITHOUT_TOKEN" \
  'length == 1' \
  '.[0].id == 1' \
  '.[0].result.structuredContent.first == "Northern Star"'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
