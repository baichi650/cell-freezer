#!/usr/bin/env bash
# NAS Docker build script with fallback registries
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
IMAGE_NAME="${1:-freezer-server}"
TAG="${2:-latest}"

# Try registries in order until one works
REGISTRIES=(
  "docker.io/library/python:3.12-slim"
  "docker.io/library/python:3.11-slim"
  "docker.io/library/debian:bookworm-slim"
  "docker.io/library/alpine:3.19"
)

build_with_base() {
  local base="$1"
  echo "== Trying base: $base"
  if docker build --build-arg "BASE_IMAGE=$base" -t "$IMAGE_NAME:$TAG" "$SCRIPT_DIR"; then
    echo "== Build succeeded with base: $base"
    return 0
  fi
  echo "== Failed with base: $base"
  return 1
}

for base in "${REGISTRIES[@]}"; do
  if build_with_base "$base"; then
    exit 0
  fi
done

echo ""
echo "================================================"
echo "All registries failed. Your NAS Docker mirror"
echo "($(docker info 2>/dev/null | grep -i mirror || echo 'unknown'))"
echo "may require authentication or is unreachable."
echo ""
echo "Solutions:"
echo ""
echo "1. Login to your registry mirror:"
echo "   docker login docker.fnnas.com"
echo ""
echo "2. Or build on any machine with internet, push to"
echo "   a registry, then pull on NAS:"
echo "   bash docker-build-push.sh ghcr.io/your-username"
echo ""
echo "3. Or deploy without Docker:"
echo "   sudo bash deploy.sh your-domain.com"
echo "================================================"
exit 1
