#!/bin/bash
# 5.0 spike: checks that the relay takes mailbox blobs of the sizes protocol v4 needs.
# Posts to a fresh random mailbox and polls it back. Usage: tools/pq_relay_probe.sh [relay base URL]
set -uo pipefail
RELAY="${1:-https://relaypony.app}"
BOX=$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\n')
echo "relay $RELAY"
echo "info: $(curl -sS -m 20 -H 'Content-Type: application/json' -d '{"op":"info"}' "$RELAY/api/signal")"
for N in 7000 12000 16384 16388; do
  PAYLOAD=$(openssl rand -hex $((N / 2)) | tr -d '\n' | cut -c1-"$N")
  SEND=$(curl -sS -m 20 -H 'Content-Type: application/json' \
    -d "{\"op\":\"mbox.send\",\"to\":\"$BOX\",\"payload\":\"$PAYLOAD\"}" "$RELAY/api/signal")
  POLL=$(curl -sS -m 20 -H 'Content-Type: application/json' \
    -d "{\"op\":\"mbox.poll\",\"for\":\"$BOX\"}" "$RELAY/api/signal")
  if [[ "$POLL" == *"$PAYLOAD"* ]]; then BACK="came back intact"; else BACK="did NOT come back"; fi
  echo "$N chars: send -> ${SEND:0:80} | poll: $BACK"
done
echo "expected: 7000, 12000 and 16384 come back intact; 16388 is refused"
