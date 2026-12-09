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
# For the mutual TLS adapter (#1371), it also generates a client certificate authority, a client
# certificate it issues, and a rogue client certificate another authority issues: the authority
# goes to the binds, the client certificates and keys to $SECRETS_DIR for run.sh's curl --cert.
# Nothing is committed: everything is generated here, on every run.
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

# authority NAME: a self-signed certificate authority, NAME.pem and NAME-key.pem
authority() {
  openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$WORK/$1-key.pem" 2>/dev/null
  printf '%s\n' "basicConstraints = critical, CA:TRUE" \
    "keyUsage = critical, keyCertSign, cRLSign" > "$WORK/$1.ext"
  openssl req -new -key "$WORK/$1-key.pem" -subj "/CN=ikanos-e2e-$1" -out "$WORK/$1.csr"
  openssl x509 -req -in "$WORK/$1.csr" -signkey "$WORK/$1-key.pem" -days 2 \
    -extfile "$WORK/$1.ext" -out "$WORK/$1.pem" 2>/dev/null
}

# client NAME AUTHORITY: a client certificate NAME.pem and its key NAME-key.pem, issued by
# AUTHORITY, so the chain a deployment uses is checked, not a self-signed certificate
client() {
  openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$WORK/$1-key.pem" 2>/dev/null
  printf '%s\n' "basicConstraints = CA:FALSE" "keyUsage = critical, digitalSignature" \
    "extendedKeyUsage = clientAuth" > "$WORK/$1.ext"
  openssl req -new -key "$WORK/$1-key.pem" -subj "/CN=ikanos-e2e-$1" -out "$WORK/$1.csr"
  openssl x509 -req -in "$WORK/$1.csr" -CA "$WORK/$2.pem" -CAkey "$WORK/$2-key.pem" \
    -CAcreateserial -days 2 -extfile "$WORK/$1.ext" -out "$WORK/$1.pem" 2>/dev/null
}

authority client-ca
authority rogue-ca
client client client-ca
client rogue-client rogue-ca

{
  echo "tls-certificate: |"
  sed 's/^/  /' "$WORK/cert.pem"
  echo "tls-private-key: |"
  sed 's/^/  /' "$WORK/key.pem"
  echo "client-ca-bundle: |"
  sed 's/^/  /' "$WORK/client-ca.pem"
} > "${SECRETS_DIR}/exposed-https.yaml"
cp "$WORK/cert.pem" "${SECRETS_DIR}/exposed-https-ca.pem"
for name in client rogue-client; do
  cp "$WORK/$name.pem" "${SECRETS_DIR}/exposed-https-$name.pem"
  cp "$WORK/$name-key.pem" "${SECRETS_DIR}/exposed-https-$name-key.pem"
done
echo "  self-signed certificate for localhost and client certificates written to ${SECRETS_DIR}"
