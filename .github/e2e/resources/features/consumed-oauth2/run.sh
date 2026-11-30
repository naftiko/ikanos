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
# run.sh — E2E tests for the consumed-oauth2 feature
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET
# prepare.sh has registered the Keycloak clients and started the upstream MCP server.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3003
trap 'docker rm -f ikanos-e2e-rs > /dev/null 2>&1 || true' EXIT

echo "================================================================"
echo "Feature: consumed-oauth2 (tools on :$PORT, upstream MCP server on :3004)"
echo "================================================================"

# The exposed surface is open: the tokens under test are the ones the adapters send upstream
assert_ready mcp "$PORT" "unused"

# Each tool calls Keycloak's userinfo with the adapter's own token: an answer with a subject
# means the token was fetched with that client authentication, and Keycloak accepted it.
run_mcp_test "client-secret-basic" "whoami-basic"   "$PORT" "{}" "unused" 'type == "object"' '.sub | length > 0'
run_mcp_test "client-secret-post"  "whoami-post"    "$PORT" "{}" "unused" 'type == "object"' '.sub | length > 0'
run_mcp_test "private-key-jwt"     "whoami-jwt"     "$PORT" "{}" "unused" 'type == "object"' '.sub | length > 0'
run_mcp_test "refresh-token"       "whoami-refresh" "$PORT" "{}" "unused" 'type == "object"' '.sub | length > 0'

# The upstream MCP server needs a token audienced for it: the adapter sends the canonical URI of
# its endpoint as the RFC 8707 resource, and Keycloak puts it in the token's audience
run_mcp_test "mcp-with-resource-indicator" "list-ships-upstream" "$PORT" "{}" "unused" \
  'type == "array"' 'length > 0'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
