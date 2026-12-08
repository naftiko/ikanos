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
# run.sh — E2E tests for the mcp-completions feature (completion/complete, #1210)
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

echo "================================================================"
echo "Feature: mcp-completions (completion/complete on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# mcp METHOD PARAMS_JSON
# Sends a JSON-RPC request for METHOD with PARAMS_JSON and prints the response.
mcp() {
  local METHOD="$1" PARAMS="$2"
  local BODY
  BODY=$(jq -cn --arg method "$METHOD" --argjson params "$PARAMS" --arg version "$MCP_VERSION" \
    '{jsonrpc: "2.0", id: 1, method: $method,
      params: ($params + {_meta: {"io.modelcontextprotocol/protocolVersion": $version,
        "io.modelcontextprotocol/clientCapabilities": {}}})}')
  # See run_mcp_test for why `|| true` is required here.
  curl -s "http://localhost:$PORT" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "MCP-Protocol-Version: $MCP_VERSION" \
    -H "Mcp-Method: $METHOD" \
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

# ── 1. server/discover advertises the completions capability ─────────────────
check "completions-capability-advertised" "$(mcp server/discover '{}')" \
  '.result.capabilities | has("completions")'

# ── 2. A prompt argument's values, filtered by prefix, ignoring case ─────────
check "completions-prompt-argument-prefix" "$(mcp completion/complete \
  '{"ref":{"type":"ref/prompt","name":"summarize-ship-class"},"argument":{"name":"ship_class","value":"f"}}')" \
  '.result.completion.values == ["frigate", "Freighter"]' \
  '.result.completion.total == 2' \
  '.result.completion.hasMore == false'

# ── 3. A resource-template variable's values ──────────────────────────────────
check "completions-resource-template-variable" "$(mcp completion/complete \
  '{"ref":{"type":"ref/resource","uri":"registry://ships/{imo_number}"},"argument":{"name":"imo_number","value":"IMO-93"}}')" \
  '.result.completion.values == ["IMO-9321483", "IMO-9321484"]' \
  '.result.completion.total == 2'

# ── 4. An argument without completions gets an empty list, not an error ──────
check "completions-undeclared-argument-empty" "$(mcp completion/complete \
  '{"ref":{"type":"ref/prompt","name":"summarize-ship-class"},"argument":{"name":"tone","value":"f"}}')" \
  '.result.completion.values == []' \
  '.result.completion.total == 0'

# ── 5. A malformed reference is rejected with -32602 ──────────────────────────
check "completions-unknown-ref-type-32602" "$(mcp completion/complete \
  '{"ref":{"type":"ref/tool","name":"get-ship"},"argument":{"name":"imo_number","value":""}}')" \
  '.error.code == -32602'

# ── 6. An unknown prompt name is rejected with -32602 ─────────────────────────
check "completions-unknown-prompt-32602" "$(mcp completion/complete   '{"ref":{"type":"ref/prompt","name":"unknown-prompt"},"argument":{"name":"ship_class","value":""}}')"   '.error.code == -32602'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
