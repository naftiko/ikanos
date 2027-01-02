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
# prepare.sh — runs before the workflow starts ikanos for this feature
#
# Starts the DICOMweb gateway (ikanos-e2e-orthanc: Orthanc with its DICOMweb plugin, basic auth
# with a password generated here), then stores two synthetic instances through Orthanc's own REST
# API (/tools/create-dicom), one per patient, with fixed UIDs that run.sh checks (Force: true: without it
# Orthanc refuses to overwrite the UIDs it generates and rejects the request with a 400). Every tag is made
# up and the pixel data is an 8x8 gradient: no real patient data. Writes the credentials where the
# capability's binds read them (a file the workflow mounts at /app/shared). run.sh stops Orthanc.
#
# Env: SECRETS_DIR.

set -Eeuo pipefail

# Pinned: a new Orthanc or DICOMweb plugin release must not change the run without a commit
ORTHANC_IMAGE=orthancteam/orthanc:26.12.0
GATEWAY=ikanos-e2e-orthanc
PORT=8042
BASE="http://localhost:${PORT}"
USER_NAME=ikanos-e2e
# A failing step says which one, and never leaves the gateway container behind
trap 'echo "prepare.sh failed at line $LINENO: $BASH_COMMAND" >&2; docker logs "$GATEWAY" 2>&1 | tail -n 40 >&2 || true; docker rm -f "$GATEWAY" > /dev/null 2>&1 || true' ERR

PASSWORD="$(openssl rand -hex 16)"

# ── Credentials for the capability's binds ──────────────────────────────────────────────────
{
  echo "orthanc-user: \"${USER_NAME}\""
  echo "orthanc-password: \"${PASSWORD}\""
} > "${SECRETS_DIR}/consumed-dicomweb-gateway.yaml"

# ── Orthanc (stopped by run.sh) ─────────────────────────────────────────────────────────────
docker rm -f "$GATEWAY" > /dev/null 2>&1 || true
docker run -d --name "$GATEWAY" -p "${PORT}:8042" \
  -e DICOM_WEB_PLUGIN_ENABLED=true \
  -e ORTHANC__AUTHENTICATION_ENABLED=true \
  -e ORTHANC__REGISTERED_USERS="{\"${USER_NAME}\": \"${PASSWORD}\"}" \
  "$ORTHANC_IMAGE" > /dev/null

up=false
for _ in $(seq 1 45); do
  if curl -sf -u "${USER_NAME}:${PASSWORD}" "${BASE}/dicom-web/studies" > /dev/null; then
    up=true; break
  fi
  sleep 2
done
if [ "$up" != "true" ]; then
  echo "  Orthanc did not answer on :${PORT}"
  docker logs "$GATEWAY" || true
  docker rm -f "$GATEWAY" > /dev/null 2>&1 || true
  exit 1
fi

# The gateway must refuse a request without the credential, or the negative test proves nothing
STATUS="$(curl -s -o /dev/null -w '%{http_code}' "${BASE}/dicom-web/studies")"
if [ "$STATUS" != "401" ]; then
  echo "  Orthanc answered HTTP ${STATUS} to a request without credentials, expected 401"
  docker rm -f "$GATEWAY" > /dev/null 2>&1 || true
  exit 1
fi

# ── Synthetic instances ─────────────────────────────────────────────────────────────────────
# An 8x8 grayscale gradient, as a PNG Orthanc encodes into the pixel data
PIXELS="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAAAAADhZOFXAAAAU0lEQVR42gFIALf/AAAgQGCAoMDgAAQkRGSEpMTkAAgoSGiIqMjoAAwsTGyMrMzsABAwUHCQsNDwABQ0VHSUtNT0ABg4WHiYuNj4ABw8XHycvNz8FUQfgXGwCFQAAAAASUVORK5CYII="

# create_instance PATIENT_ID PATIENT_NAME ACCESSION DESCRIPTION STUDY_UID SERIES_UID INSTANCE_UID
create_instance() {
  local body
  body="$(jq -cn --arg pid "$1" --arg name "$2" --arg acc "$3" --arg desc "$4" \
    --arg study "$5" --arg series "$6" --arg instance "$7" --arg pixels "$PIXELS" \
    '{Force: true, Tags: {PatientID: $pid, PatientName: $name, PatientBirthDate: "19700101",
       PatientSex: "O", StudyInstanceUID: $study, SeriesInstanceUID: $series,
       SOPInstanceUID: $instance, StudyDate: "20261224", StudyTime: "120000",
       AccessionNumber: $acc, StudyDescription: $desc, Modality: "OT"},
      Content: $pixels}')"
  # Orthanc's answer is printed only on a failure, where it says why
  local answer
  answer="$(curl -sS --fail-with-body -u "${USER_NAME}:${PASSWORD}" -X POST \
    "${BASE}/tools/create-dicom" -H "Content-Type: application/json" -d "$body")" \
    || { echo "  /tools/create-dicom refused $1: ${answer}" >&2; return 1; }
}

create_instance "IKANOS-E2E-001" "SYNTHETIC^ALPHA" "E2E0001" "Ikanos e2e synthetic study A" \
  "2.25.11582096888651530369237434007394183287" \
  "2.25.197800287549015052868176428868109386595" \
  "2.25.64410863895707795198615861463329492878"
create_instance "IKANOS-E2E-002" "SYNTHETIC^BETA" "E2E0002" "Ikanos e2e synthetic study B" \
  "2.25.258577603673424494057272535633547329051" \
  "2.25.89370200805645938231512063322551672587" \
  "2.25.62137493221737322947609533323892275453"

COUNT="$(curl -sS --fail-with-body -u "${USER_NAME}:${PASSWORD}" "${BASE}/dicom-web/studies" | jq 'length')"
if [ "$COUNT" != "2" ]; then
  echo "  Orthanc lists ${COUNT} studies after seeding, expected 2"
  docker logs "$GATEWAY" || true
  docker rm -f "$GATEWAY" > /dev/null 2>&1 || true
  exit 1
fi
echo "  Orthanc is up on :${PORT} (DICOMweb, basic auth) with 2 synthetic studies"
