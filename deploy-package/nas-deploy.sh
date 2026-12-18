#!/usr/bin/env bash
# NAS one-click deploy script
# Usage: curl -fsSL https://raw.githubusercontent.com/YOUR_USER/YOUR_REPO/main/deploy-package/nas-deploy.sh | bash
set -euo pipefail

REGISTRY="${1:-ghcr.io/your-username/freezer-server:latest}"
DATA_DIR="${2:-./freezer-data}"
PORT="${3:-80}"

echo "== Freezer NAS Deployment =="
echo "Image: $REGISTRY"
echo "Data:  $DATA_DIR"
echo "Port:  $PORT"
echo ""

# Create compose file
mkdir -p "$DATA_DIR"
cat > docker-compose.yml <<EOF
services:
  freezer:
    image: $REGISTRY
    container_name: freezer
    restart: unless-stopped
    ports:
      - "${PORT}:8362"
    volumes:
      - ${DATA_DIR}:/app/data
    environment:
      - LOG_LEVEL=INFO
      - FREEZER_USERNAME=\${FREEZER_USERNAME:-admin}
      - FREEZER_PASSWORD_PLAIN=\${FREEZER_PASSWORD_PLAIN:-change-me}
EOF

echo "Compose file created. Starting..."
docker compose pull
docker compose up -d

echo ""
echo "== Done =="
echo "URL: http://localhost:${PORT}"
echo "Login: \${FREEZER_USERNAME:-admin} / \${FREEZER_PASSWORD_PLAIN:-change-me}"
echo ""
echo "To customize credentials:"
echo "  FREEZER_USERNAME=admin FREEZER_PASSWORD_PLAIN=my-secret bash nas-deploy.sh"
