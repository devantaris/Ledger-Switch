#!/usr/bin/env bash
# Demo: PSP_A degrades mid-test and traffic automatically shifts to the other PSPs.
# Prereqs: app on :8080, mock-psp on :8081 (see README), k6 or Docker.
#   ./scripts/demo-failover.sh            # uses Docker to run k6
set -euo pipefail
APP=${APP:-http://localhost:8080}
PSP=${PSP:-http://localhost:8081}
RATE=${RATE:-50}

curl -s -X POST "$PSP/admin/reset" >/dev/null
curl -s -X POST "$APP/admin/routing/reset" >/dev/null
echo "All PSPs healthy. Starting load at $RATE payments/s for 150s..."

if command -v k6 >/dev/null; then
  k6 run -q -e BASE_URL="$APP" -e RATE="$RATE" -e DURATION=150s load-tests/k6/payments.js >/tmp/k6-demo.log 2>&1 &
else
  docker run --rm -i -e BASE_URL="${APP/localhost/host.docker.internal}" -e RATE="$RATE" -e DURATION=150s \
    grafana/k6:0.57.0 run -q - < load-tests/k6/payments.js >/tmp/k6-demo.log 2>&1 &
fi
LOAD=$!

STATE=$(mktemp)
snapshot() {
  # Traffic share per PSP since the previous snapshot (from the routing-decision counters),
  # plus each PSP's sliding-window success rate and circuit-breaker state.
  local now
  now=$(curl -s "$APP/actuator/prometheus" | grep '^ledgerswitch_routing_decisions_total' | tr '
' ';')
  curl -s "$APP/admin/routing" | PREV="$(cat "$STATE")" NOW="$now" python -c '
import json, os, re, sys
def parse(s):
    return {m.group(1): float(m.group(2)) for m in re.finditer(r"psp=.(PSP_[A-Z])[^ ]* ([0-9.E]+)", s)}
prev, now = parse(os.environ["PREV"]), parse(os.environ["NOW"])
delta = {k: now.get(k, 0) - prev.get(k, 0) for k in now}
total = sum(delta.values()) or 1
cols = []
for p in json.load(sys.stdin)["psps"]:
    name = p["psp"]
    share = 100 * delta.get(name, 0) / total
    rate = 100 * p["smoothed_success_rate"]
    cols.append("%s traffic=%5.1f%% success=%5.1f%% breaker=%-9s" % (name, share, rate, p["circuit_breaker"]))
print(" | ".join(cols))'
  echo "$now" > "$STATE"
}

snapshot >/dev/null
for i in $(seq 1 6); do sleep 5; echo "t=$((i*5))s  $(snapshot)"; done
echo ">>> Degrading PSP_A (40% success, 10% errors, 5% timeouts, slow)"
curl -s -X POST "$PSP/admin/psps/PSP_A/scenario/degraded" >/dev/null
for i in $(seq 7 30); do sleep 5; echo "t=$((i*5))s  $(snapshot)"; done
wait $LOAD || true
curl -s -X POST "$PSP/admin/psps/PSP_A/scenario/healthy" >/dev/null
echo "Done. k6 summary in /tmp/k6-demo.log; Grafana: http://localhost:3000/d/ledgerswitch"
