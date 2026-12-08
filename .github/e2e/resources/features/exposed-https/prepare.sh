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
# Generates a self-signed certificate for localhost and its private key (PKCS#8 PEM, as the tls
# block requires), and writes them where the capability's binds read them (a file the workflow
# mounts at /app/shared). The certificate is also written alone, for run.sh's curl --cacert.
# Nothing is committed: both are generated here, on every run.
#
# Env: SECRETS_DIR.

set -Eeuo pipefail

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
trap 'echo "prepare.sh failed at line $LINENO: $BASH_COMMAND" >&2' ERR

# genpkey writes a PKCS#8 key (BEGIN PRIVATE KEY)
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$WORK/key.pem" 2>/dev/null
openssl req -new -x509 -key "$WORK/key.pem" -subj "/CN=localhost" -days 2 \
  -addext "subjectAltName=DNS:localhost,IP:127.0.0.1" -out "$WORK/cert.pem" 2>/dev/null

{
  echo "tls-certificate: |"
  sed 's/^/  /' "$WORK/cert.pem"
  echo "tls-private-key: |"
  sed 's/^/  /' "$WORK/key.pem"
} > "${SECRETS_DIR}/exposed-https.yaml"
cp "$WORK/cert.pem" "${SECRETS_DIR}/exposed-https-ca.pem"
echo "  self-signed certificate for localhost written to ${SECRETS_DIR}/exposed-https.yaml"
