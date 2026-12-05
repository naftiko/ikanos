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
# run.sh — E2E tests for the sampling-roots feature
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
echo "Feature: sampling-roots (sample and roots steps on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$MCP_SERVER_TOKEN"

# The HTTP status of the last call_tool, which runs in a subshell.
STATUS_FILE=$(mktemp)
trap 'rm -f "$STATUS_FILE"' EXIT

# call_tool TOOL PARAMS_JSON CLIENT_CAPABILITIES_JSON
# Sends tools/call for TOOL with PARAMS_JSON (an object holding at least
# "arguments"), declaring CLIENT_CAPABILITIES_JSON as the request's client
# capabilities, prints the JSON-RPC response and writes the HTTP status to
# $STATUS_FILE.
call_tool() {
  local TOOL="$1" PARAMS="$2" CAPABILITIES="$3"
  local BODY
  BODY=$(jq -cn --argjson params "$PARAMS" --argjson capabilities "$CAPABILITIES" \
    --arg tool "$TOOL" --arg version "$MCP_VERSION" \
    '{jsonrpc: "2.0", id: 1, method: "tools/call",
      params: ($params + {name: $tool, _meta: {
        "io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": $capabilities}})}')
  local OUT
  # See run_mcp_test for why `|| true` is required here.
  OUT=$(curl -s -w '\n%{http_code}' "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: tools/call" \
    -H "Mcp-Name: $TOOL" \
    -d "$BODY" || true)
  printf '%s' "${OUT##*$'\n'}" > "$STATUS_FILE"
  printf '%s\n' "${OUT%$'\n'*}"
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

# ── 1. A client that does not declare sampling is never asked ─────────────────
# The spec answers a -32021 over HTTP with 400 Bad Request.
NO_SAMPLING=$(call_tool brief-ship '{"arguments":{}}' '{"elicitation":{}}')
NO_SAMPLING_STATUS=$(cat "$STATUS_FILE")
check "sampling-undeclared-client-32021" "$NO_SAMPLING" \
  '.error.code == -32021' \
  '.error.data.requiredCapabilities | has("sampling")' \
  '.error.data.requiredCapabilities | has("elicitation") | not'
check "sampling-undeclared-client-http-400" \
  "$(jq -cn --arg status "$NO_SAMPLING_STATUS" '{status: $status}')" \
  '.status == "400"'

# ── 2. The first call asks the client's model, rendered from the earlier step ─
ASKED=$(call_tool brief-ship '{"arguments":{}}' '{"sampling":{}}')
check "sampling-asks-with-a-create-message-request" "$ASKED" \
  '.result.resultType == "input_required"' \
  '.result.inputRequests | keys == ["ship_briefing"]' \
  '.result.inputRequests.ship_briefing.method == "sampling/createMessage"' \
  '.result.inputRequests.ship_briefing.params.messages[0].role == "user"' \
  '.result.inputRequests.ship_briefing.params.messages[0].content.text == "Brief the ship IMO-9321483."' \
  '.result.inputRequests.ship_briefing.params.systemPrompt | test("harbour masters")' \
  '.result.inputRequests.ship_briefing.params.maxTokens == 120' \
  '.result.requestState | type == "string"'

# ── 3. A malformed completion fails the call with a tool error ───────────────
STATE=$(echo "$ASKED" | jq -r '.result.requestState // empty')
BAD=$(jq -cn --arg state "$STATE" \
  '{arguments: {}, requestState: $state,
    inputResponses: {ship_briefing: {action: "accept", content: {text: "hi"}}}}')
REFUSED=$(call_tool brief-ship "$BAD" '{"sampling":{}}')
check "sampling-refuses-a-malformed-completion" "$REFUSED" \
  '.result.isError == true' \
  '.result.content[0].text | test("sampling request names no model")'

# ── 4. The retry with the completion finishes the call with its text ──────────
RETRY=$(jq -cn --arg state "$STATE" \
  '{arguments: {}, requestState: $state,
    inputResponses: {ship_briefing: {role: "assistant",
      content: {type: "text", text: "A bulk carrier cleared for departure."},
      model: "e2e-model", stopReason: "endTurn"}}}')
DONE=$(call_tool brief-ship "$RETRY" '{"sampling":{}}')
check "sampling-completes-with-the-completion" "$DONE" \
  '(.result.resultType // "complete") == "complete"' \
  '(.result.isError // false) == false' \
  '.result.content[0].text | fromjson | .briefing == "A bulk carrier cleared for departure."' \
  '.result.content[0].text | fromjson | .model == "e2e-model"' \
  '.result.content[0].text | fromjson | .imo_number == "IMO-9321483"'

# ── 5. A client that does not declare roots is never asked ────────────────────
NO_ROOTS=$(call_tool list-workspaces '{"arguments":{}}' '{"sampling":{}}')
check "roots-undeclared-client-32021" "$NO_ROOTS" \
  '.error.code == -32021' \
  '.error.data.requiredCapabilities | has("roots")'

# ── 6. The roots step asks with roots/list, and the answer is returned ───────
ROOTS_ASKED=$(call_tool list-workspaces '{"arguments":{}}' '{"roots":{}}')
check "roots-asks-with-a-list-request" "$ROOTS_ASKED" \
  '.result.resultType == "input_required"' \
  '.result.inputRequests["steps/workspace"].method == "roots/list"'
ROOTS_STATE=$(echo "$ROOTS_ASKED" | jq -r '.result.requestState // empty')
ROOTS_RETRY=$(jq -cn --arg state "$ROOTS_STATE" \
  '{arguments: {}, requestState: $state,
    inputResponses: {"steps/workspace": {roots: [{uri: "file:///work/fleet", name: "Fleet"}]}}}')
ROOTS_DONE=$(call_tool list-workspaces "$ROOTS_RETRY" '{"roots":{}}')
check "roots-completes-with-the-roots" "$ROOTS_DONE" \
  '(.result.resultType // "complete") == "complete"' \
  '(.result.isError // false) == false' \
  '.result.content[0].text | fromjson | .roots[0].uri == "file:///work/fleet"'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
