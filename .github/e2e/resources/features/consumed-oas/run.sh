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
# run.sh — E2E tests for the consumed-oas feature (#1417)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET, MCP_SERVER_TOKEN
#
# The workflow runs prepare.sh, starts ikanos, calls this script and stops ikanos after.
# Each tool calls an operation that ikanos expanded from the Maritime Registry OpenAPI
# document: a path parameter, a query parameter with a default, a JSON request body, and a
# body the capability shapes itself.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

MCP_PORT=3001
# Written into secrets.yaml by the workflow before the container starts.
TOKEN="${MCP_SERVER_TOKEN}"
IMO="IMO-9321483"

echo "================================================================"
echo "Feature: consumed-oas (MCP :$MCP_PORT)"
echo "================================================================"

assert_ready mcp "$MCP_PORT" "$TOKEN"

# A path parameter: imo_number fills /ships/{imo_number}
run_mcp_test "oas-path-parameter" "get-ship" "$MCP_PORT" \
  "{\"imo\":\"$IMO\"}" "$TOKEN" \
  'type == "object"' \
  ".imo_number == \"$IMO\"" \
  '.vessel_name | length > 0'

# A query default: status=active reaches Microcks, which answers the active ships only
run_mcp_test "oas-query-default" "list-active-ships" "$MCP_PORT" \
  "{}" "$TOKEN" \
  'type == "array"' \
  'length == 1' \
  'all(.operational_status == "active")'

# A JSON body: the CreateVoyageRequest properties, which Microcks echoes back
run_mcp_test "oas-json-body" "plan-voyage" "$MCP_PORT" \
  "{\"shipImo\":\"$IMO\",\"departurePort\":\"Bergen\",\"arrivalPort\":\"Rotterdam\",\"departureDate\":\"2026-04-10T08:00:00Z\",\"arrivalDate\":\"2026-04-14T14:00:00Z\",\"crewIds\":[\"CREW-001\"]}" \
  "$TOKEN" \
  ".shipImo == \"$IMO\"" \
  '.departurePort == "Bergen"' \
  '.arrivalPort == "Rotterdam"' \
  '.status == "planned"'

# A shaped body (#1427): the capability writes the body, with the arrival port fixed, and adds a
# header the contract does not declare; Microcks echoes the body it receives
run_mcp_test "oas-shaped-body" "plan-voyage-to-rotterdam" "$MCP_PORT" \
  "{\"ship\":\"$IMO\",\"from\":\"Hamburg\",\"departs\":\"2026-05-02T08:00:00Z\",\"arrives\":\"2026-05-03T18:00:00Z\"}" \
  "$TOKEN" \
  ".shipImo == \"$IMO\"" \
  '.departurePort == "Hamburg"' \
  '.arrivalPort == "Rotterdam"' \
  '.departureDate == "2026-05-02T08:00:00Z"' \
  '.status == "planned"'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
