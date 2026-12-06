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
# run.sh — E2E tests for the flow steps feature (#1166 to #1171)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET, MCP_SERVER_TOKEN
#
# The workflow starts ikanos before calling this script and stops it after.
# Each tool's answer shows which steps ran: a skipped or unreached step maps
# to null. The Microcks mock knows IMO-9321483, IMO-9456781 and IMO-9512345,
# and answers 400 for any other IMO.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
# Written into secrets.yaml by the workflow before the container starts.
TOKEN="${MCP_SERVER_TOKEN}"

echo "================================================================"
echo "Feature: flow-steps (onlyIf, successCriteria, choice, parallel, forEach on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# Known ship, crew asked: the guarded crew step runs, the choice takes `then`
run_mcp_test "known-ship-with-crew" "ship-status" "$PORT" \
  '{"imo":"IMO-9321483","with_crew":true}' "$TOKEN" \
  '.name == "Northern Star"' \
  '.crew[0].crewId == "CREW-001"' \
  '.cargo[0].cargoId == "CARGO-2024-0451"'

# Crew not asked: the onlyIf does not hold, so the crew step is skipped
run_mcp_test "known-ship-guard-skips-crew" "ship-status" "$PORT" \
  '{"imo":"IMO-9321483","with_crew":false}' "$TOKEN" \
  '.name == "Northern Star"' \
  '.crew == null' \
  '.cargo[0].cargoId == "CARGO-2024-0451"'

# Unknown ship: the 400 is accepted by successCriteria as a `failure`
# outcome, the guard skips the crew, and the choice's `else` ends the flow
run_mcp_test "unknown-ship-accepted-and-ended" "ship-status" "$PORT" \
  '{"imo":"IMO-0000000","with_crew":true}' "$TOKEN" \
  '.name == null' \
  '.crew == null' \
  '.cargo == null'

# Crew and cargo read together, then one call per ship, two at most (limit)
run_mcp_test "parallel-then-foreach-with-limit" "fleet-overview" "$PORT" \
  '{"imos":["IMO-9321483","IMO-9456781","IMO-9512345"]}' "$TOKEN" \
  '.crew[0].crewId == "CREW-001"' \
  '.cargo[0].cargoId == "CARGO-2024-0451"' \
  '.ships | length == 2' \
  '[.ships[].vessel_name] == ["Northern Star", "Pacific Dawn"]'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
