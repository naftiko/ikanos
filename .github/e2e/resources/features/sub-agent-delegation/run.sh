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
# run.sh — E2E tests for the sub-agent-delegation feature (#1610)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET
#
# The workflow runs prepare.sh and starts ikanos before calling this script, and stops it after.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
TOKEN_ENDPOINT="http://localhost:8180/realms/e2e-test/protocol/openid-connect/token"
VOYAGE='{"imo":"IMO-9321483","from":"Oslo","to":"Singapore"}'
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT

echo "================================================================"
echo "Feature: sub-agent-delegation (one scope per tool on :$PORT, tokens from RFC 8693 exchanges)"
echo "================================================================"

# parent_token SCOPE [CLIENT_ID] — the parent agent's own access token, with the space-separated
# scopes given
parent_token() {
  curl -s -u "${2:-fleet-agent}:${KC_CLIENT_SECRET}" \
    -d "grant_type=client_credentials" --data-urlencode "scope=$1" \
    "$TOKEN_ENDPOINT" | jq -r '.access_token'
}

# exchange SUBJECT_TOKEN SCOPE — the token endpoint's JSON answer to the exchange
exchange() {
  curl -s -u "fleet-delegator:${KC_CLIENT_SECRET}" \
    -d "grant_type=urn:ietf:params:oauth:grant-type:token-exchange" \
    -d "subject_token=$1" \
    -d "subject_token_type=urn:ietf:params:oauth:token-type:access_token" \
    --data-urlencode "scope=$2" \
    "$TOKEN_ENDPOINT"
}

# claims TOKEN — the JSON claims of a JWT
claims() {
  jq -Rn --arg token "$1" '$token | split(".")[1] | gsub("-"; "+") | gsub("_"; "/")
    | . + ("=" * ((4 - length % 4) % 4)) | @base64d | fromjson'
}

# check NAME JSON JQ_FILTER [JQ_ARGS...] — passes when the filter is true on the JSON
check() {
  local NAME="$1" JSON="$2" FILTER="$3"
  shift 3
  echo ""
  echo "  Test: $NAME"
  if echo "$JSON" | jq -e "$@" "$FILTER" > /dev/null 2>&1; then
    echo "  PASS ✓ — $NAME"
    PASSED=$((PASSED + 1))
  else
    echo "  FAIL ✗ — expected: $FILTER"
    echo "    Got: $(echo "$JSON" | jq -c 'del(.access_token?)' 2>/dev/null || echo "$JSON")"
    FAILED=$((FAILED + 1))
  fi
}

# ── 1. The parent's token, and the one exchanged for its sub-agent ────────────
PARENT_TOKEN=$(parent_token "fleet:read voyages:write")
if [ -z "$PARENT_TOKEN" ] || [ "$PARENT_TOKEN" = "null" ]; then
  echo "  FAIL: could not mint the parent's token from Keycloak"
  exit 1
fi
EXCHANGE=$(exchange "$PARENT_TOKEN" "fleet:read")
SUB_TOKEN=$(echo "$EXCHANGE" | jq -r '.access_token // empty')
if [ -z "$SUB_TOKEN" ]; then
  echo "  FAIL: Keycloak refused the exchange: $EXCHANGE"
  exit 1
fi
PARENT_CLAIMS=$(claims "$PARENT_TOKEN")

# 61 when the clock ticks between Keycloak's readings for iat and exp.
check "delegation-exchanged-token-is-narrower" "$(claims "$SUB_TOKEN")" \
  '.scope == "fleet:read" and .aud == "http://ikanos-e2e" and .sub == $parent.sub
   and .azp == "fleet-delegator" and (.exp - .iat | . == 60 or . == 61)' \
  --argjson parent "$PARENT_CLAIMS"

# The parent's token names its subject's roles. The exchanged one must not: a tool may require one.
check "delegation-parent-token-has-roles" "$PARENT_CLAIMS" 'has("realm_access")'
check "delegation-exchanged-token-has-no-role" "$(claims "$SUB_TOKEN")" \
  '.scope == "fleet:read" and (has("realm_access") or has("resource_access") | not)'

# An exchanged token ends with the parent's when that comes first (CVE-2026-96460 before 26.8.2):
# this parent token has 30 seconds left, the delegator's tokens would live 60.
BRIEF_TOKEN=$(parent_token "fleet:read" fleet-agent-brief)
BRIEF_CLAIMS=$(claims "$BRIEF_TOKEN")
BRIEF_SUB_TOKEN=$(exchange "$BRIEF_TOKEN" "fleet:read" | jq -r '.access_token // empty')
check "delegation-exchanged-token-ends-with-parent" "$(claims "$BRIEF_SUB_TOKEN")" \
  '.azp == "fleet-delegator" and .exp == $parent.exp' --argjson parent "$BRIEF_CLAIMS"

# The exchanging client does not know voyages:write, so Keycloak itself refuses to delegate it.
check "delegation-write-scope-not-delegable" "$(exchange "$PARENT_TOKEN" "voyages:write")" \
  '.error == "invalid_scope" and (has("access_token") | not)'

# The ceiling is the exchanging client's scopes, not the parent token's: Keycloak grants fleet:read
# on a parent token without it. The guide warns about it, so a change here must reach the guide.
UPSCOPED=$(exchange "$(parent_token "voyages:write")" "fleet:read" | jq -r '.access_token // empty')
check "delegation-keycloak-does-not-compare-scopes" "$(claims "$UPSCOPED")" \
  '.scope == "fleet:read"'

# ── 2. What each token can do on the adapter ──────────────────────────────────
assert_ready mcp "$PORT" "$PARENT_TOKEN"

run_mcp_test "delegation-parent-lists-ships" "list-ships" "$PORT" "{}" "$PARENT_TOKEN" \
  'type == "array"' 'length > 0'
run_mcp_test "delegation-parent-creates-voyage" "create-voyage" "$PORT" "$VOYAGE" \
  "$PARENT_TOKEN" 'has("voyageId")' '.shipImo == "IMO-9321483"'

# Readiness can take most of the first sub-agent token's 60 seconds, so exchange another one.
SUB_TOKEN=$(exchange "$PARENT_TOKEN" "fleet:read" | jq -r '.access_token // empty')

run_mcp_test "delegation-sub-agent-lists-ships" "list-ships" "$PORT" "{}" "$SUB_TOKEN" \
  'type == "array"' 'length > 0'

echo ""
echo "  Test: delegation-sub-agent-cannot-create-voyage-403"
STATUS=$(curl -s -D "$OUT/headers" -o "$OUT/body" -w "%{http_code}" "http://localhost:$PORT" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "Authorization: Bearer $SUB_TOKEN" \
  -H "MCP-Protocol-Version: $MCP_VERSION" \
  -H "Mcp-Method: tools/call" \
  -H "Mcp-Name: create-voyage" \
  -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"create-voyage\",\"arguments\":$VOYAGE,\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"$MCP_VERSION\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}" || true)
CHALLENGE=$(grep -i '^www-authenticate:' "$OUT/headers" | tr -d '\r' || true)
if [ "$STATUS" = "403" ] \
    && echo "$CHALLENGE" | grep -q 'error="insufficient_scope"' \
    && echo "$CHALLENGE" | grep -q "'voyages:write' not present in token"; then
  echo "  PASS ✓ — delegation-sub-agent-cannot-create-voyage-403 ($CHALLENGE)"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected HTTP 403 with insufficient_scope naming voyages:write;" \
    "got $STATUS, '$CHALLENGE'"
  echo "    Body: $(cat "$OUT/body" 2>/dev/null)"
  FAILED=$((FAILED + 1))
fi

# tools/list is not filtered by scope: the sub-agent sees both tools and may call only one.
run_mcp_request_test "delegation-sub-agent-sees-both-tools" "tools/list" "" "$PORT" '{}' \
  "$SUB_TOKEN" \
  '.tools | map(.name) | (index("list-ships") != null) and (index("create-voyage") != null)'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
