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
# run.sh — E2E tests for the mapping-sets feature (#1133, #1150)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, KC_CLIENT_SECRET, MCP_SERVER_TOKEN
#
# The workflow starts ikanos before calling this script and stops it after.
# The Microcks mock of get-ship returns Pacific Dawn for IMO-9456781 (a tanker
# in maintenance, 55000 gross tonnage, 274 m long) and Northern Star for
# IMO-9321483 (active, 42000 gross tonnage, 229 m long); the one of list-ships
# returns Northern Star (cargo) and Pacific Dawn (tanker).
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

PORT=3001
# Written into secrets.yaml by the workflow before the container starts.
TOKEN="${MCP_SERVER_TOKEN}"

echo "================================================================"
echo "Feature: mapping-sets (schemas bound by named mapping sets on :$PORT)"
echo "================================================================"

assert_ready mcp "$PORT" "$TOKEN"

# Two sets merged: the identity and the specs of one ship
run_mcp_test "call-mode-merged-sets" "get-ship" "$PORT" \
  '{"imo":"IMO-9456781"}' "$TOKEN" \
  '.imo == "IMO-9456781"' \
  '.name == "Pacific Dawn"' \
  '.label == "maintenance"' \
  '.specs.tonnage == 55000' \
  '.specs.length == 274'

# One set for each ship, the output's own mappings overriding its label
run_mcp_test "call-mode-set-overridden-by-mappings" "list-ships" "$PORT" \
  '{}' "$TOKEN" \
  'type == "array" and length == 2' \
  '.[0].imo == "IMO-9321483"' \
  '.[0].name == "Northern Star"' \
  '.[0].label == "cargo"' \
  '.[1].name == "Pacific Dawn"' \
  '.[1].label == "tanker"'

# Steps mode: the same two sets, rooted under the step's result by one entry
run_mcp_test "steps-mode-sets" "get-fleet-ship" "$PORT" \
  '{"imo":"IMO-9321483"}' "$TOKEN" \
  '.ship.imo == "IMO-9321483"' \
  '.ship.name == "Northern Star"' \
  '.ship.label == "active"' \
  '.ship.specs.tonnage == 42000' \
  '.ship.specs.length == 229'

print_summary

[ "$FAILED" -gt 0 ] && exit 1 || exit 0
