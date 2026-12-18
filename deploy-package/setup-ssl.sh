#!/usr/bin/env bash
# Setup HTTPS on port 8443 with self-signed cert + nginx
set -euo pipefail

DOMAIN="${1:-freezer.local}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

echo "== Freezer HTTPS Setup (port 8443) =="

# 1. Install nginx if not present
if ! command -v nginx &>/dev/null; then
    echo "Installing nginx..."
    sudo apt-get update && sudo apt-get install -y nginx
fi

# 2. Create SSL directory and generate self-signed cert
sudo mkdir -p /etc/nginx/ssl
if [ ! -f /etc/nginx/ssl/freezer.crt ]; then
    echo "Generating self-signed certificate for $DOMAIN ..."
    sudo openssl req -x509 -nodes -days 3650 -newkey rsa:2048 \
        -keyout /etc/nginx/ssl/freezer.key \
        -out /etc/nginx/ssl/freezer.crt \
        -subj "/CN=$DOMAIN" 2>/dev/null
    echo "Certificate created"
fi

# 3. Copy nginx config
sudo sed "s/your-domain.com/$DOMAIN/g" "$SCRIPT_DIR/nginx-ssl.conf" \
    | sudo tee /etc/nginx/sites-available/freezer-ssl.conf > /dev/null

# Enable site
sudo ln -sf /etc/nginx/sites-available/freezer-ssl.conf /etc/nginx/sites-enabled/

# Remove default if exists
sudo rm -f /etc/nginx/sites-enabled/default

# 4. Test and reload
sudo nginx -t && sudo systemctl reload nginx || {
    echo "nginx config test failed"
    exit 1
}

echo ""
echo "== SSL Setup Complete =="
echo "Access: https://$DOMAIN:8443"
echo ""
echo "If using Cloudflare proxy:"
echo "  Cloudflare handles HTTPS, set DNS AAAA record proxied (orange)"
echo "  nginx listens on port 80 (HTTP) for Cloudflare, OR 8443 for direct access"
echo ""
echo "Current Python server runs on :8362 (HTTP)"
echo "nginx proxies :8443 (HTTPS) -> :8362 (HTTP)"
