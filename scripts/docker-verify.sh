#!/usr/bin/env bash
# Smoke-tests the MoraNET runtime Docker image (build + /api/health).
# Requires a running Docker daemon.
set -euo pipefail

IMAGE="${MORANET_IMAGE:-moranet:local}"
NAME="moranet-docker-verify"

echo "Building ${IMAGE} ..."
docker build -t "${IMAGE}" .

docker rm -f "${NAME}" >/dev/null 2>&1 || true
echo "Starting container ${NAME} ..."
docker run -d --name "${NAME}" -p 18080:8080 "${IMAGE}" >/dev/null

cleanup() {
  docker rm -f "${NAME}" >/dev/null 2>&1 || true
}
trap cleanup EXIT

healthy=0
for _ in $(seq 1 30); do
  sleep 1
  if curl -fsS "http://127.0.0.1:18080/api/health" >/tmp/moranet-health.json; then
    echo "Health check OK: $(cat /tmp/moranet-health.json)"
    healthy=1
    break
  fi
done

if [[ "${healthy}" -ne 1 ]]; then
  docker logs "${NAME}" || true
  echo "Timed out waiting for /api/health on port 18080" >&2
  exit 1
fi

echo "Docker verify: PASS"
