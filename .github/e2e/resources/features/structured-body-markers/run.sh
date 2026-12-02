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
# run.sh — E2E tests for the structured-body-markers feature (#1132)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET, MCP_SERVER_TOKEN
#
# The workflow starts ikanos before calling this script and stops it after.
# The Microcks mock of create-voyage echoes shipImo, departurePort and
# arrivalPort from the request body, so the tool's output shows which $first
# variant the engine sent.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
# Written into secrets.yaml by the workflow before the container starts.
TOKEN="${MCP_SERVER_TOKEN}"

echo "================================================================"
echo "Feature: structured-body-markers (\$onlyIf and \$first on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# With a destination: the first variant holds, and its arrivalPort is sent
run_mcp_test "first-variant-with-destination" "plan-voyage" "$PORT" \
  '{"imo":"IMO-9321483","destination":"Singapore","urgent":true}' "$TOKEN" \
  'type == "object"' \
  '.shipImo == "IMO-9321483"' \
  '.departurePort == "Oslo"' \
  '.arrivalPort == "Singapore"'

# Without it: the $onlyIf does not hold, so the fallback variant is sent
run_mcp_test "fallback-variant-without-destination" "plan-voyage" "$PORT" \
  '{"imo":"IMO-9321483"}' "$TOKEN" \
  'type == "object"' \
  '.shipImo == "IMO-9321483"' \
  '.arrivalPort == "To be assigned"'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
