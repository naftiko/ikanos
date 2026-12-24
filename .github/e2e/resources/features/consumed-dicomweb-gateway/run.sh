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
# run.sh — E2E tests for the consumed-dicomweb-gateway feature (#1098)
#
# Called by the workflow with these env vars already set:
#   IKANOS_IMAGE, IKANOS_CONTAINER, SECRETS_DIR, MCP_SERVER_TOKEN
# prepare.sh has started Orthanc with its DICOMweb plugin (ikanos-e2e-orthanc, basic auth) and
# stored two synthetic studies, one per patient, with the UIDs below.
# Exit code: 0 = all passed, 1 = at least one failure

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../_lib/helpers.sh
source "$SCRIPT_DIR/../_lib/helpers.sh"

MCP_PORT=3001
REST_PORT=3002
trap 'docker rm -f ikanos-e2e-orthanc > /dev/null 2>&1 || true' EXIT

# Seeded by prepare.sh
PATIENT="IKANOS-E2E-001"
STUDY="2.25.11582096888651530369237434007394183287"
SERIES="2.25.197800287549015052868176428868109386595"
INSTANCE="2.25.64410863895707795198615861463329492878"

echo "================================================================"
echo "Feature: consumed-dicomweb-gateway (MCP :$MCP_PORT, REST :$REST_PORT)"
echo "================================================================"

# ── 1. Obtain credentials ─────────────────────────────────────────────
# The workflow already injected the token into secrets.yaml: binds are resolved once.
TOKEN="${MCP_SERVER_TOKEN}"

# ── 2. Wait for readiness ─────────────────────────────────────────────
assert_ready mcp "$MCP_PORT" "$TOKEN"
assert_ready rest "$REST_PORT" "/studies?patient_id=$PATIENT"

# ── 3. Tests ──────────────────────────────────────────────────────────

# QIDO-RS: the gateway answers application/dicom+json, keyed by tag; the tool maps it to names.
# Only the patient's own study comes back: PatientID reaches the gateway as a QIDO match key.
run_mcp_test "qido-search-studies" "search-studies" "$MCP_PORT" \
  "{\"patient_id\":\"$PATIENT\"}" "$TOKEN" \
  'type == "array"' \
  'length == 1' \
  ".[0].study_uid == \"$STUDY\"" \
  ".[0].patient_id == \"$PATIENT\"" \
  '.[0].patient_name == "SYNTHETIC^ALPHA"' \
  '.[0].study_date == "20261224"' \
  '.[0].accession_number == "E2E0001"' \
  '.[0].description == "Ikanos e2e synthetic study A"'

run_mcp_test "qido-search-no-match" "search-studies" "$MCP_PORT" \
  '{"patient_id":"IKANOS-E2E-NOBODY"}' "$TOKEN" \
  'type == "array"' 'length == 0'

# WADO-RS metadata: one entry per instance of the study, its UIDs and image size
run_mcp_test "wado-study-metadata" "get-study-instances" "$MCP_PORT" \
  "{\"study_uid\":\"$STUDY\"}" "$TOKEN" \
  'type == "array"' \
  'length == 1' \
  ".[0].series_uid == \"$SERIES\"" \
  ".[0].instance_uid == \"$INSTANCE\"" \
  '.[0].modality == "OT"' \
  '.[0].rows == 8' \
  '.[0].columns == 8'

# The gateway checks the credential Ikanos sends
run_mcp_expect_error "gateway-rejects-wrong-credentials" \
  "search-studies-wrong-credentials" "$MCP_PORT" '{}' "$TOKEN"

# The same contract over REST
run_rest_test "rest-qido-search-studies" GET "$REST_PORT" "/studies?patient_id=$PATIENT" "" "" 200 \
  'type == "array"' 'length == 1' ".[0].study_uid == \"$STUDY\""

# WADO-RS rendered: a single-part binary answer, streamed on with its media type
echo ""
echo "  Test: rest-wado-rendered-instance  (type: rest binary, GET http://localhost:$REST_PORT/studies/.../rendered)"
RENDERED="$(mktemp)"
RENDERED_RESULT=$(curl -s -o "$RENDERED" -w '%{http_code} %{content_type}' \
  "http://localhost:$REST_PORT/studies/$STUDY/series/$SERIES/instances/$INSTANCE/rendered" || true)
RENDERED_MAGIC=$(head -c 8 "$RENDERED" | od -An -tx1 | tr -d ' \n')
rm -f "$RENDERED"
if [[ "$RENDERED_RESULT" == "200 image/png"* ]] && [ "$RENDERED_MAGIC" = "89504e470d0a1a0a" ]; then
  echo "  PASS ✓ — rest-wado-rendered-instance ($RENDERED_RESULT)"
  PASSED=$((PASSED + 1))
else
  echo "  FAIL ✗ — expected 200 image/png with a PNG signature, got '$RENDERED_RESULT', magic $RENDERED_MAGIC"
  FAILED=$((FAILED + 1))
fi

# ── 4. Summary ────────────────────────────────────────────────────────
print_summary
[ "$FAILED" -gt 0 ] && exit 1 || exit 0
