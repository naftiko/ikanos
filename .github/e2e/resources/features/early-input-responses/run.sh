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
# run.sh — E2E tests for the early-input-responses feature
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
TOOL="look-up-ship"
KEY="ship_imo"

echo "================================================================"
echo "Feature: early-input-responses (inputResponses on a first call on :$PORT)"
echo "================================================================"

TOKEN=$(mint_token)
if [ -z "$TOKEN" ] || [ "$TOKEN" = "null" ]; then
  echo "  FAIL: could not mint OAuth2.1 token from Keycloak"
  exit 1
fi

assert_ready mcp "$PORT" "$TOKEN"

# call_tool PARAMS_JSON
# Sends tools/call for $TOOL with PARAMS_JSON (an object holding at least
# "arguments"), declaring the elicitation capability, and prints the JSON-RPC
# response.
call_tool() {
  local PARAMS="$1"
  local BODY
  BODY=$(jq -cn --argjson params "$PARAMS" --arg tool "$TOOL" --arg version "$MCP_VERSION" \
    '{jsonrpc: "2.0", id: 1, method: "tools/call",
      params: ($params + {name: $tool, _meta: {
        "io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": {elicitation: {}}}})}')
  # See run_mcp_test for why `|| true` is required here.
  curl -s "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: tools/call" \
    -H "Mcp-Name: $TOOL" \
    -d "$BODY" || true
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

# ── 1. A first call that answers early completes, the unexpected keys ignored ─
EARLY=$(jq -cn --arg key "$KEY" \
  '{arguments: {}, inputResponses: {
     ($key): {action: "accept", content: {imo_number: "IMO-9321483"}},
     unknown_extra_key: {action: "accept", content: {foo: "bar"}},
     another_unexpected: {action: "accept", content: {baz: 123}}}}')
DONE=$(call_tool "$EARLY")
check "early-input-responses-first-call-completes" "$DONE" \
  '(.result.resultType // "complete") == "complete"' \
  '(.result.isError // false) == false' \
  '.result.content[0].text | fromjson | .imo_number == "IMO-9321483"'

# ── 2. A first call with only unexpected keys is asked as usual ───────────────
UNEXPECTED=$(call_tool '{"arguments":{},"inputResponses":{"wrong_key":{"action":"accept","content":{"data":"wrong"}}}}')
check "early-input-responses-unexpected-keys-ask" "$UNEXPECTED" \
  '.result.resultType == "input_required"' \
  ".result.inputRequests | keys == [\"$KEY\"]" \
  '.result.requestState | type == "string"'

# ── 3. A first call whose early response is no InputResponse object is refused ─
# MCP 2026-07-28 (Multi Round-Trip Requests, Error Handling): a request whose
# inputResponses break the schema gets a JSON-RPC error, here -32602.
INVALID=$(jq -cn --arg key "$KEY" '{arguments: {}, inputResponses: {($key): 12345}}')
REFUSED=$(call_tool "$INVALID")
check "early-input-responses-invalid-response-refused" "$REFUSED" \
  '.error.code == -32602' \
  "(.error.message | contains(\"$KEY\"))" \
  'has("result") | not'

# ── 4. The retry of the call asked in 2, with its state, completes as before ──
STATE=$(echo "$UNEXPECTED" | jq -r '.result.requestState // empty')
RETRY=$(jq -cn --arg state "$STATE" --arg key "$KEY" \
  '{arguments: {}, requestState: $state,
    inputResponses: {($key): {action: "accept", content: {imo_number: "IMO-9321483"}}}}')
RETRIED=$(call_tool "$RETRY")
check "early-input-responses-retry-completes" "$RETRIED" \
  '(.result.resultType // "complete") == "complete"' \
  '(.result.isError // false) == false' \
  '.result.content[0].text | fromjson | .imo_number == "IMO-9321483"'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
