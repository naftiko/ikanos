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
# run.sh — E2E tests for the batched-input-requests feature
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
TOOL="book-voyage"
SHIP="steps/ship"
CREW="crew_size"
CONFIRM="steps/confirm"

echo "================================================================"
echo "Feature: batched-input-requests (several input requests in one round on :$PORT)"
echo "================================================================"

TOKEN=$(mint_token)
if [ -z "$TOKEN" ] || [ "$TOKEN" = "null" ]; then
  echo "  FAIL: could not mint OAuth2.1 token from Keycloak"
  exit 1
fi

assert_ready mcp "$PORT" "$TOKEN"

# The client capabilities each call declares.
CAPABILITIES='{"elicitation":{"form":{}}}'

# call_tool PARAMS_JSON
# Sends tools/call for $TOOL with PARAMS_JSON (an object holding at least
# "arguments"), declaring $CAPABILITIES, and prints the JSON-RPC response.
call_tool() {
  local BODY
  BODY=$(jq -cn --argjson params "$1" --arg tool "$TOOL" --arg version "$MCP_VERSION" \
    --argjson capabilities "$CAPABILITIES" \
    '{jsonrpc: "2.0", id: 1, method: "tools/call",
      params: ($params + {name: $tool, _meta: {
        "io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": $capabilities}})}')
  # See run_mcp_test for why `|| true` is required here.
  curl -s "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: tools/call" \
    -H "Mcp-Name: $TOOL" \
    -d "$BODY" || true
}

# retry RESPONSE INPUT_RESPONSES_JSON
# Calls again with the requestState of RESPONSE and INPUT_RESPONSES_JSON.
retry() {
  local STATE
  STATE=$(echo "$1" | jq -r '.result.requestState // empty')
  call_tool "$(jq -cn --arg state "$STATE" --argjson responses "$2" \
    '{arguments: {}, requestState: $state, inputResponses: $responses}')"
}

# check NAME RESPONSE JQ_VALIDATIONS...
check() {
  local NAME="$1" RESPONSE="$2"
  shift 2
  echo ""
  echo "  Test: $NAME"
  local RULE
  for RULE in "$@"; do
    if ! echo "$RESPONSE" | jq -e "$RULE" > /dev/null 2>&1; then
      echo "  FAIL ✗ — validation failed: $RULE"
      echo "    Response: $RESPONSE"
      FAILED=$((FAILED + 1)); return
    fi
  done
  echo "  PASS ✓ — $NAME"
  PASSED=$((PASSED + 1))
}

# ── 1. The two independent questions are asked in one round ───────────────────
ASKED=$(call_tool '{"arguments":{}}')
check "batched-input-requests-one-round" "$ASKED" \
  '.result.resultType == "input_required"' \
  ".result.inputRequests | keys == ([\"$SHIP\", \"$CREW\"] | sort)" \
  ".result.inputRequests[\"$SHIP\"].method == \"elicitation/create\"" \
  ".result.inputRequests[\"$CREW\"].params.requestedSchema.properties.count.type == \"integer\"" \
  '.result.requestState | type == "string"'

# ── 2. A partial answer, with an unknown key, asks again for the missing one only
PARTIAL=$(retry "$ASKED" "$(jq -cn --arg ship "$SHIP" \
  '{($ship): {action: "accept", content: {name: "Northern Star"}},
    not_requested: {action: "accept", content: {foo: "bar"}}}')")
check "batched-input-requests-asks-again-for-the-missing-one" "$PARTIAL" \
  '.result.resultType == "input_required"' \
  ".result.inputRequests | keys == [\"$CREW\"]" \
  '.result.requestState | type == "string"'

# ── 3. An answer of the wrong type is asked again under the same key ──────────
INVALID=$(retry "$PARTIAL" "$(jq -cn --arg crew "$CREW" \
  '{($crew): {action: "accept", content: {count: "twelve"}}}')")
check "batched-input-requests-asks-again-for-an-invalid-answer" "$INVALID" \
  '.result.resultType == "input_required"' \
  ".result.inputRequests | keys == [\"$CREW\"]"

# ── 4. Once both are answered, the step that reads them is asked next ─────────
CONFIRMING=$(retry "$INVALID" "$(jq -cn --arg crew "$CREW" \
  '{($crew): {action: "accept", content: {count: 12}}}')")
check "batched-input-requests-asks-the-dependent-step-next" "$CONFIRMING" \
  '.result.resultType == "input_required"' \
  ".result.inputRequests | keys == [\"$CONFIRM\"]" \
  ".result.inputRequests[\"$CONFIRM\"].params.message == \"Book Northern Star with 12 crew?\""

# ── 5. The last answer completes the call with every answer ───────────────────
DONE=$(retry "$CONFIRMING" "$(jq -cn --arg confirm "$CONFIRM" \
  '{($confirm): {action: "accept", content: {ok: true}}}')")
check "batched-input-requests-completes" "$DONE" \
  '(.result.resultType // "complete") == "complete"' \
  '(.result.isError // false) == false' \
  '.result.content[0].text | fromjson | .ship == "Northern Star" and .crew == 12 and .confirmed == true'

# ── 6. Elicitation, sampling and roots requests are asked in one round (#1339) ─
TOOL="welcome"
CAPABILITIES='{"elicitation":{"form":{}},"sampling":{},"roots":{}}'
COMPLETION='{"role":"assistant","content":{"type":"text","text":"Hello there!"},"model":"test-model","stopReason":"endTurn"}'
ROOTS='{"roots":[{"uri":"file:///test/root","name":"Test Root"}]}'
MIXED=$(call_tool '{"arguments":{}}')
check "batched-input-requests-mixed-one-round" "$MIXED" \
  '.result.resultType == "input_required"' \
  '.result.inputRequests | keys == ["client_roots", "greeting", "user_name"]' \
  '.result.inputRequests.user_name.method == "elicitation/create"' \
  '.result.inputRequests.greeting.method == "sampling/createMessage"' \
  '.result.inputRequests.client_roots.method == "roots/list"'

# ── 7. A partial answer asks again for the other two, under the same keys ─────
MIXED_REST=$(retry "$MIXED" "$(jq -cn --argjson completion "$COMPLETION" \
  '{greeting: $completion}')")
check "batched-input-requests-mixed-asks-again-for-the-rest" "$MIXED_REST" \
  '.result.resultType == "input_required"' \
  '.result.inputRequests | keys == ["client_roots", "user_name"]'

# ── 8. The other answers complete the call with all three ─────────────────────
MIXED_DONE=$(retry "$MIXED_REST" "$(jq -cn --argjson roots "$ROOTS" \
  '{user_name: {action: "accept", content: {name: "Alice"}}, client_roots: $roots}')")
check "batched-input-requests-mixed-completes" "$MIXED_DONE" \
  '(.result.resultType // "complete") == "complete"' \
  '(.result.isError // false) == false' \
  '.result.content[0].text | fromjson | .name == "Alice" and .greeting == "Hello there!" and .root == "file:///test/root"'

# ── 9. A client without sampling gets -32021 for the mixed round ──────────────
CAPABILITIES='{"elicitation":{"form":{}},"roots":{}}'
MISSING=$(call_tool '{"arguments":{}}')
check "batched-input-requests-mixed-missing-capability" "$MISSING" \
  '.error.code == -32021' \
  '.error.data.requiredCapabilities.sampling | type == "object"'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
