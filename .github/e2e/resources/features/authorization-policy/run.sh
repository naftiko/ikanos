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
# run.sh — E2E tests for the authorization-policy feature (#1068)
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

REST_PORT=3001
MCP_PORT=3002
# Written into secrets.yaml by the workflow before the container starts.
TOKEN="${MCP_SERVER_TOKEN}"
ACTIVE="IMO-9321483"       # operational_status: active
MAINTENANCE="IMO-9456781"  # operational_status: maintenance

echo "================================================================"
echo "Feature: authorization-policy (REST on :$REST_PORT, MCP on :$MCP_PORT)"
echo "================================================================"

assert_ready rest "$REST_PORT" "/ships/$ACTIVE"
assert_ready mcp "$MCP_PORT" "$TOKEN"

# ── REST: the policy allows, denies, or cannot be reached ────────────────────
run_rest_test "rest-policy-allows" GET "$REST_PORT" "/ships/$ACTIVE" "" "" 200

run_rest_test "rest-policy-denies-403" GET "$REST_PORT" "/ships/$MAINTENANCE" "" "" 403

# A refusal is a plain 403: no challenge, and never the policy's answer
echo ""
echo "  Test: rest-policy-refusal-is-plain  (no challenge, no echo)"
REFUSAL_HEADERS=$(mktemp)
REFUSAL_BODY=$(curl -s -D "$REFUSAL_HEADERS" "http://localhost:$REST_PORT/ships/$MAINTENANCE" || true)
if [ "$REFUSAL_BODY" = "Forbidden" ] && ! grep -qi '^www-authenticate:' "$REFUSAL_HEADERS"; then
  echo "  PASS ✓ — rest-policy-refusal-is-plain"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected a plain 'Forbidden' without WWW-Authenticate"
  echo "    Body: $REFUSAL_BODY"
  FAILED=$((FAILED + 1))
fi
rm -f "$REFUSAL_HEADERS"

# A policy service nothing answers refuses the call, with an error reference
echo ""
echo "  Test: rest-policy-unreachable-403-reference"
UNREACHABLE_OUT=$(mktemp)
UNREACHABLE_STATUS=$(curl -s -o "$UNREACHABLE_OUT" -w "%{http_code}" --max-time 30 \
  "http://localhost:$REST_PORT/unreachable/$ACTIVE" || true)
UNREACHABLE_BODY=$(cat "$UNREACHABLE_OUT" 2>/dev/null || true)
rm -f "$UNREACHABLE_OUT"
if [ "$UNREACHABLE_STATUS" = "403" ] \
    && echo "$UNREACHABLE_BODY" | grep -q '^Forbidden (reference: '; then
  echo "  PASS ✓ — rest-policy-unreachable-403-reference ($UNREACHABLE_BODY)"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected 403 with an error reference, got $UNREACHABLE_STATUS: $UNREACHABLE_BODY"
  FAILED=$((FAILED + 1))
fi

# ── MCP: the same policy on a tool ───────────────────────────────────────────
run_mcp_test "mcp-policy-allows" "get-active-ship" "$MCP_PORT" "{\"imo_number\":\"$ACTIVE\"}" \
  "$TOKEN" 'has("imo_number")'

run_auth_test "mcp-policy-denies-403" "get-active-ship" "$MCP_PORT" \
  "{\"imo_number\":\"$MAINTENANCE\"}" "$TOKEN" 403

run_mcp_expect_error "mcp-policy-denies-forbidden" "get-active-ship" "$MCP_PORT" \
  "{\"imo_number\":\"$MAINTENANCE\"}" "$TOKEN" "Forbidden"

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
