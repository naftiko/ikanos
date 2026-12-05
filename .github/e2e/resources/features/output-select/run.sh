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
# run.sh — E2E tests for the output-select feature (#1104)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET, MCP_SERVER_TOKEN
#
# The workflow starts ikanos before calling this script and stops it after.
# The Microcks mock of list-ships returns two ships, Northern Star and Pacific
# Dawn; find-ship keeps the one whose vessel_name is the caller's input.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
# Written into secrets.yaml by the workflow before the container starts.
TOKEN="${MCP_SERVER_TOKEN}"

echo "================================================================"
echo "Feature: output-select (input placeholder and select: single on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# The one ship whose name is the input, not the list
run_mcp_test "single-match" "find-ship" "$PORT" \
  '{"name":"Pacific Dawn"}' "$TOKEN" \
  'type == "object"' \
  '.imo_number == "IMO-9456781"' \
  '.vessel_name == "Pacific Dawn"'

# No ship has that name: an error result, with no ship in it
run_mcp_expect_error "no-match" "find-ship" "$PORT" \
  '{"name":"Flying Dutchman"}' "$TOKEN" "No result matches the request"

# An input that tries to change the filter is compared as a literal, and
# matches nothing
run_mcp_expect_error "injection-attempt-matches-nothing" "find-ship" "$PORT" \
  "{\"name\":\"x' || @.vessel_name =~ /.*/ || '\"}" "$TOKEN" "No result matches the request"

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
