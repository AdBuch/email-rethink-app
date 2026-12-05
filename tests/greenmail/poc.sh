#!/usr/bin/env bash
# PoC: spielt die Beispieldateien (rust/mail-transport/examples/samples) in einen
# lokalen GreenMail-Testserver ein, liest sie per IMAPS zurueck und klassifiziert sie.
# Voraussetzungen: Docker, OpenSSL, Rust. Nur 127.0.0.1, keine echten Konten.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
COMPOSE=(docker compose -f "$HERE/compose.yaml")

"$HERE/gen-certs.sh" "$HERE/certs"

cleanup() { "${COMPOSE[@]}" down --volumes >/dev/null 2>&1 || true; }
trap cleanup EXIT
cleanup
"${COMPOSE[@]}" up -d

for port in 3993; do
  ok=0
  for _ in $(seq 1 60); do
    if (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then ok=1; break; fi
    sleep 1
  done
  if [ "$ok" -ne 1 ]; then
    echo "Port $port wurde nicht erreichbar." >&2
    "${COMPOSE[@]}" logs >&2
    exit 1
  fi
done

(
  cd "$ROOT/rust/mail-transport"
  GREENMAIL_CA_PEM="$HERE/certs/ca.pem" \
    cargo run --locked --features test-ca --example poc -- --greenmail
)
