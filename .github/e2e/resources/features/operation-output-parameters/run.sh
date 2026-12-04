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
# run.sh — E2E tests for the operation-output-parameters feature (#1321)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET, MCP_SERVER_TOKEN
#
# The workflow starts ikanos before calling this script and stops it after.
# A direct call: returns the consumed operation's outputParameters (imo, name)
# when the tool or REST operation declares none, its own when it does, and the
# raw registry document when neither does.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

MCP_PORT=3001
REST_PORT=3002
# Written into secrets.yaml by the workflow before the container starts.
TOKEN="${MCP_SERVER_TOKEN}"
IMO="IMO-9321483"

echo "================================================================"
echo "Feature: operation-output-parameters (MCP :$MCP_PORT, REST :$REST_PORT)"
echo "================================================================"

assert_ready mcp "$MCP_PORT" "$TOKEN"
assert_ready rest "$REST_PORT" "/ships/$IMO"

# The tool declares no outputParameters: the operation's apply
run_mcp_test "tool-gets-operation-output" "get-ship" "$MCP_PORT" \
  "{\"imo\":\"$IMO\"}" "$TOKEN" \
  'type == "object"' \
  ".imo == \"$IMO\"" \
  '.name | length > 0' \
  '(keys | sort) == ["imo", "name"]'

# The tool declares its own: they win over the operation's
run_mcp_test "tool-output-wins" "get-ship-flag" "$MCP_PORT" \
  "{\"imo\":\"$IMO\"}" "$TOKEN" \
  'type == "object"' \
  '.flag | length > 0' \
  'keys == ["flag"]'

# Neither declares any: the raw registry document
run_mcp_test "tool-gets-raw-document" "get-raw-ship" "$MCP_PORT" \
  "{\"imo\":\"$IMO\"}" "$TOKEN" \
  'type == "object"' \
  ".imo_number == \"$IMO\"" \
  'has("vessel_name")'

# A REST operation with a direct call: gets the operation's too
run_rest_test "rest-gets-operation-output" GET "$REST_PORT" "/ships/$IMO" "" "" 200 \
  ".imo == \"$IMO\"" \
  '(keys | sort) == ["imo", "name"]'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
