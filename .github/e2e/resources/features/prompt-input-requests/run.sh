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
# run.sh — E2E tests for the prompt-input-requests feature (#1307)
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
PROMPT="voyage_briefing"
KEY="destination"

echo "================================================================"
echo "Feature: prompt-input-requests (prompts/get asks for input on :$PORT)"
echo "================================================================"

TOKEN=$(mint_token)
if [ -z "$TOKEN" ] || [ "$TOKEN" = "null" ]; then
  echo "  FAIL: could not mint OAuth2.1 token from Keycloak"
  exit 1
fi

assert_ready mcp "$PORT" "$TOKEN"

# The HTTP status of the last get_prompt, which runs in a subshell.
STATUS_FILE=$(mktemp)
trap 'rm -f "$STATUS_FILE"' EXIT

# get_prompt PARAMS_JSON CLIENT_CAPABILITIES_JSON
# Sends prompts/get for $PROMPT with PARAMS_JSON (an object holding at least
# "arguments"), declaring CLIENT_CAPABILITIES_JSON as the request's client
# capabilities, prints the JSON-RPC response and writes the HTTP status to
# $STATUS_FILE.
get_prompt() {
  local PARAMS="$1" CAPABILITIES="$2"
  local BODY
  BODY=$(jq -cn --argjson params "$PARAMS" --argjson capabilities "$CAPABILITIES" \
    --arg prompt "$PROMPT" --arg version "$MCP_VERSION" \
    '{jsonrpc: "2.0", id: 1, method: "prompts/get",
      params: ($params + {name: $prompt, _meta: {
        "io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": $capabilities}})}')
  local OUT
  # See run_mcp_test for why `|| true` is required here.
  OUT=$(curl -s -w '\n%{http_code}' "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: prompts/get" \
    -H "Mcp-Name: $PROMPT" \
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

ARGUMENTS='{"arguments":{"imo_number":"IMO-9321483"}}'

# ── 1. A client without the elicitation capability cannot be asked ───────────
# The spec answers a -32021 over HTTP with 400 Bad Request.
NO_ELICITATION=$(get_prompt "$ARGUMENTS" '{}')
NO_ELICITATION_STATUS=$(cat "$STATUS_FILE")
check "prompt-input-requests-no-elicitation-32021" "$NO_ELICITATION" \
  '.error.code == -32021' \
  '.error.data.requiredCapabilities | has("elicitation")'
check "prompt-input-requests-no-elicitation-http-400" \
  "$(jq -cn --arg status "$NO_ELICITATION_STATUS" '{status: $status}')" \
  '.status == "400"'

# ── 2. The first prompts/get asks for the destination ─────────────────────────
ASKED=$(get_prompt "$ARGUMENTS" '{"elicitation":{}}')
check "prompt-input-requests-asks-for-input" "$ASKED" \
  '.result.resultType == "input_required"' \
  ".result.inputRequests | keys == [\"$KEY\"]" \
  ".result.inputRequests[\"$KEY\"].method == \"elicitation/create\"" \
  ".result.inputRequests[\"$KEY\"].params.requestedSchema.properties.port.type == \"string\"" \
  '.result.requestState | type == "string"'

# ── 3. A tampered request state is refused ────────────────────────────────────
STATE=$(echo "$ASKED" | jq -r '.result.requestState // empty')
TAMPERED=$(jq -cn --arg state "${STATE%????}AAAA" --arg key "$KEY" \
  '{arguments: {imo_number: "IMO-9321483"}, requestState: $state,
    inputResponses: {($key): {action: "accept", content: {port: "Rotterdam"}}}}')
check "prompt-input-requests-tampered-state-refused" \
  "$(get_prompt "$TAMPERED" '{"elicitation":{}}')" \
  '.error.code == -32602'

# ── 4. The retry renders the answer and the lookup into the messages ──────────
RETRY=$(jq -cn --arg state "$STATE" --arg key "$KEY" \
  '{arguments: {imo_number: "IMO-9321483"}, requestState: $state,
    inputResponses: {($key): {action: "accept", content: {port: "Rotterdam"}}}}')
DONE=$(get_prompt "$RETRY" '{"elicitation":{}}')
check "prompt-input-requests-renders-the-answer" "$DONE" \
  '(.result.resultType // "complete") == "complete"' \
  '.result.messages[0].role == "user"' \
  '.result.messages[0].content.text == "Brief the crew of IMO-9321483 on the voyage to Rotterdam."'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
