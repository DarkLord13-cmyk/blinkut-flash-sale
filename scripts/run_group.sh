#!/bin/sh
set -e

GROUP="${GROUP:-gateway-edge}"
JVM_FLAGS="${JVM_FLAGS:--XX:+UseSerialGC -Xms32m -Djava.security.egd=file:/dev/./urandom}"

wait_for_inventory() {
  if [ -n "$INVENTORY_URL" ]; then
    echo "[run_group] Waiting for inventory at ${INVENTORY_URL}/health ..."
    i=0
    while [ "$i" -lt 45 ]; do
      if wget -q -T 2 -O /dev/null "${INVENTORY_URL}/health" 2>/dev/null; then
        echo "[run_group] Inventory is ready."
        return 0
      fi
      i=$((i + 1))
      sleep 2
    done
    echo "[run_group] Warning: inventory health wait timed out, proceeding anyway."
  fi
}

pids=""
stopping=0
cleanup() {
  stopping=1
  echo "[run_group] Stopping group=${GROUP}..."
  for pid in $pids; do
    kill -TERM "$pid" 2>/dev/null || true
  done
  wait 2>/dev/null || true
  exit 0
}
trap cleanup TERM INT

start_jar() {
  jar_path="$1"
  mem_flag="$2"
  echo "[run_group] Starting ${jar_path} (${mem_flag}) ..."
  java $JVM_FLAGS $mem_flag -jar "$jar_path" &
  pids="$pids $!"
}

case "$GROUP" in
  inventory)
    echo "[run_group] Exec /app/inventory-service.jar (-Xmx192m) as PID 1 ..."
    exec java $JVM_FLAGS -Xmx192m -jar /app/inventory-service.jar
    ;;
  checkout-workers)
    wait_for_inventory
    start_jar "/app/mock-payment-service.jar" "-Xmx96m"
    start_jar "/app/notification-worker.jar" "-Xmx112m"
    start_jar "/app/checkout-service.jar" "-Xmx128m"
    ;;
  gateway-edge)
    wait_for_inventory
    start_jar "/app/ai-ops-service.jar" "-Xmx96m"
    start_jar "/app/catalog-service.jar" "-Xmx128m"
    start_jar "/app/gateway-service.jar" "-Xmx144m"
    ;;
  *)
    echo "[run_group] Unknown GROUP=${GROUP}"
    exit 1
    ;;
esac

# Crash-fast supervisor loop: if ANY child JVM exits unexpectedly, terminate siblings
# and exit non-zero so Railway/Docker restarts the whole container cleanly.
while [ "$stopping" -eq 0 ]; do
  for pid in $pids; do
    if ! kill -0 "$pid" 2>/dev/null; then
      wait "$pid" 2>/dev/null || code=$?
      code="${code:-0}"
      if [ "$code" -eq 0 ]; then code=1; fi
      echo "[run_group] ERROR: child PID ${pid} exited (code=${code}); tearing down group=${GROUP} for restart."
      for other in $pids; do
        if [ "$other" != "$pid" ]; then
          kill -TERM "$other" 2>/dev/null || true
        fi
      done
      wait 2>/dev/null || true
      exit "$code"
    fi
  done
  sleep 2
done
