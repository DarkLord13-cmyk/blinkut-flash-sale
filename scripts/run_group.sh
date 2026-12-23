#!/bin/sh
set -e

GROUP="${GROUP:-gateway-edge}"
JVM_FLAGS="${JVM_FLAGS:--XX:+UseSerialGC -Xms32m -Xmx128m -Djava.security.egd=file:/dev/./urandom}"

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
cleanup() {
  echo "[run_group] Stopping group=${GROUP}..."
  for pid in $pids; do
    kill -TERM "$pid" 2>/dev/null || true
  done
  wait
  exit 0
}
trap cleanup TERM INT

start_jar() {
  jar_path="$1"
  mem_flag="$2"
  echo "[run_group] Starting ${jar_path} ..."
  java $JVM_FLAGS $mem_flag -jar "$jar_path" &
  pids="$pids $!"
}

case "$GROUP" in
  inventory)
    start_jar "/app/inventory-service.jar" "-Xmx192m"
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

wait
