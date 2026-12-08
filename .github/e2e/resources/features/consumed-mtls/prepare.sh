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
# Generates, on every run, a certificate authority for the mtls gateway, the gateway's server
# certificate, a client certificate that authority issues, and a rogue client certificate that
# another authority issues. Writes the client material where the capability's binds read it (a
# file the workflow mounts at /app/shared), then starts the gateway (ikanos-e2e-mtls, see
# mtls-gateway.conf), which run.sh stops. Nothing is committed: every key is generated here.
#
# Env: SECRETS_DIR.

set -Eeuo pipefail

WORK="$(mktemp -d)"
GATEWAY=ikanos-e2e-mtls
PORT=8094
# A failing step says which one, and never leaves the gateway container behind
trap 'rm -rf "$WORK"' EXIT
trap 'echo "prepare.sh failed at line $LINENO: $BASH_COMMAND" >&2; docker rm -f "$GATEWAY" > /dev/null 2>&1 || true' ERR

FEATURE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$WORK"

new_key() {
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$1" 2>/dev/null
}

# authority NAME: a self-signed certificate authority, NAME.pem and NAME-key.pem
authority() {
  new_key "$1-key.pem"
  printf '%s\n' "basicConstraints = critical, CA:TRUE" \
    "keyUsage = critical, keyCertSign, cRLSign" > "$1.ext"
  openssl req -new -key "$1-key.pem" -subj "/CN=ikanos-e2e-$1" -out "$1.csr"
  openssl x509 -req -in "$1.csr" -signkey "$1-key.pem" -days 2 -extfile "$1.ext" \
    -out "$1.pem" 2>/dev/null
}

# issue NAME AUTHORITY USAGE [SAN]: NAME.pem and NAME-key.pem, issued by AUTHORITY
issue() {
  new_key "$1-key.pem"
  printf '%s\n' "basicConstraints = CA:FALSE" \
    "keyUsage = critical, digitalSignature, keyEncipherment" \
    "extendedKeyUsage = $3" > "$1.ext"
  if [ -n "${4:-}" ]; then echo "subjectAltName = $4" >> "$1.ext"; fi
  openssl req -new -key "$1-key.pem" -subj "/CN=ikanos-e2e-$1" -out "$1.csr"
  openssl x509 -req -in "$1.csr" -CA "$2.pem" -CAkey "$2-key.pem" -CAcreateserial -days 2 \
    -extfile "$1.ext" -out "$1.pem" 2>/dev/null
}

authority ca
authority rogue-ca
issue server ca serverAuth "DNS:localhost, IP:127.0.0.1"
issue client ca clientAuth
issue rogue-client rogue-ca clientAuth

# The client key of the main adapter is encrypted, so the passphrase field is covered too
PASSPHRASE="$(openssl rand -hex 16)"
openssl pkcs8 -topk8 -v2 aes-256-cbc -in client-key.pem -out client-key-encrypted.pem \
  -passout "pass:${PASSPHRASE}"

# ── Credentials for the capability's binds ──────────────────────────────────────────────────
block() { echo "$1: |"; sed 's/^/  /' "$2"; }
{
  block client-certificate client.pem
  block client-private-key client-key-encrypted.pem
  echo "client-private-key-passphrase: \"${PASSPHRASE}\""
  block server-certificate-authorities ca.pem
  block rogue-client-certificate rogue-client.pem
  block rogue-client-private-key rogue-client-key.pem
} > "${SECRETS_DIR}/consumed-mtls.yaml"

# ── mtls gateway (stopped by run.sh) ────────────────────────────────────────────────────────
# The files are copied into the container rather than mounted, since this directory goes away
# on exit, and streamed as a tar, which works whatever the daemon can see of this directory
docker rm -f "$GATEWAY" > /dev/null 2>&1 || true
docker create --name "$GATEWAY" --network host httpd:2.4 > /dev/null
mkdir -p gateway/mtls
cp "${FEATURE_DIR}/mtls-gateway.conf" gateway/httpd.conf
cp ca.pem server.pem server-key.pem gateway/mtls/
tar -C gateway -cf - httpd.conf mtls | docker cp - "$GATEWAY:/usr/local/apache2/conf"
docker start "$GATEWAY" > /dev/null

# Up when it answers a request with the client certificate, and refuses one without it
HEALTH="https://localhost:${PORT}/api/health"
for _ in $(seq 1 30); do
  if curl -sf --cacert ca.pem --cert client.pem --key client-key.pem "$HEALTH" > /dev/null; then
    if curl -s --cacert ca.pem -o /dev/null "$HEALTH"; then
      echo "  mtls gateway answered a request without a client certificate"
      docker logs "$GATEWAY" || true
      docker rm -f "$GATEWAY" > /dev/null 2>&1 || true
      exit 1
    fi
    echo "  mtls gateway is up on :${PORT} (client certificate required)"
    exit 0
  fi
  sleep 2
done
echo "  mtls gateway did not answer on :${PORT}"
docker logs "$GATEWAY" || true
docker rm -f "$GATEWAY" > /dev/null 2>&1 || true
exit 1
