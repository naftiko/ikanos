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

# The HTTP status of the last call_tool, which runs in a subshell.
STATUS_FILE=$(mktemp)
trap 'rm -f "$STATUS_FILE"' EXIT

# call_tool PARAMS_JSON ELICITATION_CAPABILITY_JSON
# Sends tools/call for $TOOL with PARAMS_JSON (an object holding at least
# "arguments"), declaring ELICITATION_CAPABILITY_JSON as the request's
# elicitation capability, prints the JSON-RPC response and writes the HTTP
# status to $STATUS_FILE.
call_tool() {
  local PARAMS="$1" ELICITATION="$2"
  local BODY
  BODY=$(jq -cn --argjson params "$PARAMS" --argjson elicitation "$ELICITATION" \
    --arg tool "$TOOL" --arg version "$MCP_VERSION" \
    '{jsonrpc: "2.0", id: 1, method: "tools/call",
      params: ($params + {name: $tool, _meta: {
        "io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": {elicitation: $elicitation}}})}')
  local OUT
  # See run_mcp_test for why `|| true` is required here.
  OUT=$(curl -s -w '\n%{http_code}' "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $TOKEN" \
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

# ── 1. A client that declares form mode only cannot be sent to a page ────────
# The spec answers a -32021 over HTTP with 400 Bad Request.
FORM_ONLY=$(call_tool '{"arguments":{}}' '{}')
FORM_ONLY_STATUS=$(cat "$STATUS_FILE")
check "url-elicitation-form-only-client-32021" "$FORM_ONLY" \
  '.error.code == -32021' \
  '.error.data.requiredCapabilities.elicitation | has("url")'
check "url-elicitation-form-only-client-http-400" \
  "$(jq -cn --arg status "$FORM_ONLY_STATUS" '{status: $status}')" \
  '.status == "400"'

# ── 2. The first call asks with a URL request ─────────────────────────────────
ASKED=$(call_tool '{"arguments":{}}' '{"url":{}}')
check "url-elicitation-asks-with-a-url" "$ASKED" \
  '.result.resultType == "input_required"' \
  ".result.inputRequests[\"$KEY\"].params.mode == \"url\"" \
  ".result.inputRequests[\"$KEY\"].params.url | test(\"^https://registry\\\\.shipyard\\\\.naftiko\\\\.io/confirm\\\\?ref=[A-Za-z0-9_-]+$\")" \
  ".result.inputRequests[\"$KEY\"].params.message | type == \"string\" and length > 0" \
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

# ── 4. A step with a requestKey asks under that key, not under its path ──────
TOOL="register-ship-keyed"
REQUEST_KEY="registry_confirmation"
KEYED=$(call_tool '{"arguments":{}}' '{"url":{}}')
check "url-elicitation-asks-under-the-request-key" "$KEYED" \
  '.result.resultType == "input_required"' \
  ".result.inputRequests | keys == [\"$REQUEST_KEY\"]" \
  ".result.inputRequests[\"$REQUEST_KEY\"].params.mode == \"url\"" \
  ".result.inputRequests[\"$REQUEST_KEY\"].params.url | test(\"^https://registry\\\\.shipyard\\\\.naftiko\\\\.io/confirm\\\\?ref=[A-Za-z0-9_-]+$\")" \
  '.result.requestState | type == "string"'

# ── 5. Answering under the request key completes the call ─────────────────────
KEYED_STATE=$(echo "$KEYED" | jq -r '.result.requestState // empty')
KEYED_RETRY=$(jq -cn --arg state "$KEYED_STATE" --arg key "$REQUEST_KEY" \
  '{arguments: {}, requestState: $state, inputResponses: {($key): {action: "accept"}}}')
KEYED_DONE=$(call_tool "$KEYED_RETRY" '{"url":{}}')
check "url-elicitation-completes-under-the-request-key" "$KEYED_DONE" \
  '(.result.resultType // "complete") == "complete"' \
  '(.result.isError // false) == false' \
  '.result.content[0].text | fromjson | .imo_number == "IMO-9321483"'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
