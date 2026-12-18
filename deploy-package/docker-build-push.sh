#!/usr/bin/env bash
set -euo pipefail

REGISTRY="${1:-}"
IMAGE="${2:-freezer-server}"
TAG="${3:-latest}"

if [ -z "$REGISTRY" ]; then
  echo "Usage: $0 <registry-url> [image-name] [tag]"
  echo ""
  echo "Examples:"
  echo "  $0 ghcr.io/myusername          # -> ghcr.io/myusername/freezer-server:latest"
  echo "  $0 docker.io/myusername myapp v1  # -> docker.io/myusername/myapp:v1"
  echo ""
  echo "Available registries:"
  echo "  ghcr.io            GitHub Container Registry"
  echo "  docker.io          Docker Hub"
  echo "  your-registry.com  Private registry"
  exit 1
fi

FULL_IMAGE="${REGISTRY}/${IMAGE}:${TAG}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

echo "== Building: $FULL_IMAGE"
docker build -t "$FULL_IMAGE" "$SCRIPT_DIR"

echo "== Pushing: $FULL_IMAGE"
docker push "$FULL_IMAGE"

echo ""
echo "Done! Image pushed: $FULL_IMAGE"
echo ""
echo "On your NAS, run:"
echo "  docker pull $FULL_IMAGE"
echo "  docker run -d --restart unless-stopped -p 8362:8362 -v freezer-data:/app/data $FULL_IMAGE"
