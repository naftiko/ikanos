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
# run.sh — E2E tests for the url-elicitation feature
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
TOOL="register-ship"
KEY="steps/confirm"

echo "================================================================"
echo "Feature: url-elicitation (URL mode elicit step on :$PORT)"
echo "================================================================"

TOKEN=$(mint_token)
if [ -z "$TOKEN" ] || [ "$TOKEN" = "null" ]; then
  echo "  FAIL: could not mint OAuth2.1 token from Keycloak"
  exit 1
fi

assert_ready mcp "$PORT" "$TOKEN"

# call_tool PARAMS_JSON ELICITATION_CAPABILITY_JSON
# Sends tools/call for $TOOL with PARAMS_JSON (an object holding at least
# "arguments"), declaring ELICITATION_CAPABILITY_JSON as the request's
# elicitation capability, and prints the JSON-RPC response.
call_tool() {
  local PARAMS="$1" ELICITATION="$2"
  local BODY
  BODY=$(jq -cn --argjson params "$PARAMS" --argjson elicitation "$ELICITATION" \
    --arg tool "$TOOL" --arg version "$MCP_VERSION" \
    '{jsonrpc: "2.0", id: 1, method: "tools/call",
      params: ($params + {name: $tool, _meta: {
        "io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": {elicitation: $elicitation}}})}')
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

# ── 1. A client that declares form mode only cannot be sent to a page ────────
FORM_ONLY=$(call_tool '{"arguments":{}}' '{}')
check "url-elicitation-form-only-client-32021" "$FORM_ONLY" \
  '.error.code == -32021' \
  '.error.data.requiredCapabilities.elicitation | has("url")'

# ── 2. The first call asks with a URL request ─────────────────────────────────
ASKED=$(call_tool '{"arguments":{}}' '{"url":{}}')
check "url-elicitation-asks-with-a-url" "$ASKED" \
  '.result.resultType == "input_required"' \
  ".result.inputRequests[\"$KEY\"].params.mode == \"url\"" \
  ".result.inputRequests[\"$KEY\"].params.url | test(\"^https://registry\\\\.shipyard\\\\.naftiko\\\\.io/confirm\\\\?ref=[A-Za-z0-9_-]+$\")" \
  ".result.inputRequests[\"$KEY\"].params | has(\"requestedSchema\") | not" \
  '.result.requestState | type == "string"'

# ── 3. The retry that accepts completes once the check finds the step done ────
STATE=$(echo "$ASKED" | jq -r '.result.requestState // empty')
RETRY=$(jq -cn --arg state "$STATE" --arg key "$KEY" \
  '{arguments: {}, requestState: $state, inputResponses: {($key): {action: "accept"}}}')
DONE=$(call_tool "$RETRY" '{"url":{}}')
check "url-elicitation-completes-after-the-check" "$DONE" \
  '(.result.resultType // "complete") == "complete"' \
  '(.result.isError // false) == false' \
  '.result.content[0].text | fromjson | .imo_number == "IMO-9321483"'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
