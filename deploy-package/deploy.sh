#!/usr/bin/env bash
# Traditional Linux (systemd + nginx) deployment.
# Usage: FREEZER_PASSWORD_PLAIN='change-me' sudo -E bash deploy.sh your-domain.com
set -euo pipefail

DOMAIN="${1:-your-domain.com}"
FREEZER_USERNAME="${FREEZER_USERNAME:-admin}"
if [ -z "${FREEZER_PASSWORD_PLAIN:-}" ]; then
  echo "Set FREEZER_PASSWORD_PLAIN before running: FREEZER_PASSWORD_PLAIN=... sudo -E bash deploy.sh your-domain.com" >&2
  exit 1
fi

echo "=== Freezer Server Deployment ==="
echo "Domain: $DOMAIN"
echo ""

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SERVER_DIR="$SCRIPT_DIR/docker"
APP_DIR="/opt/freezer"

# 1. Create user and directories
echo "[1/6] Creating system user and directories..."
id -u freezer >/dev/null 2>&1 || sudo useradd --system --create-home --home-dir "$APP_DIR" --shell /usr/sbin/nologin freezer
sudo mkdir -p "$APP_DIR/data" "$APP_DIR/logs" "$APP_DIR/downloads"

# 2. Copy application files
echo "[2/6] Copying server files..."
sudo cp "$SERVER_DIR/freezer_app.py" "$SERVER_DIR/freezer_web_server.py" \
  "$SERVER_DIR/freezer-web.html" "$SERVER_DIR/freezer-mobile.html" \
  "$SERVER_DIR/index.html" "$SERVER_DIR/xlsx.full.min.js" \
  "$SERVER_DIR/desktop-login-cryostorage.jpg" \
  "$SERVER_DIR/quark_drive.py" "$SERVER_DIR/quark_qr_login.py" \
  "$SERVER_DIR/translate_service.py" "$APP_DIR/"
for dir in i18n pwa mobile downloads; do
  if [ -d "$SERVER_DIR/$dir" ]; then
    sudo rm -rf "$APP_DIR/$dir"
    sudo cp -r "$SERVER_DIR/$dir" "$APP_DIR/"
  fi
done

# 3. Generate server_config.json and users.json
echo "[3/6] Writing configuration..."
HASH=$(python3 -c "import hashlib,sys; print(hashlib.sha256(sys.argv[1].encode()).hexdigest())" "$FREEZER_PASSWORD_PLAIN")
sudo tee "$APP_DIR/server_config.json" > /dev/null <<EOF
{
  "dataRoot": "$APP_DIR/data",
  "listenHost": "127.0.0.1",
  "listenPort": 8362,
  "tokenTtlHours": 168,
  "usersFile": "$APP_DIR/users.json",
  "logLevel": "INFO"
}
EOF
sudo tee "$APP_DIR/users.json" > /dev/null <<EOF
{
  "tokenTtlHours": 168,
  "users": [
    {
      "username": "$FREEZER_USERNAME",
      "passwordSha256": "$HASH",
      "displayName": "$FREEZER_USERNAME",
      "role": "admin"
    }
  ]
}
EOF
sudo chown -R freezer:freezer "$APP_DIR"
sudo chmod 600 "$APP_DIR/server_config.json" "$APP_DIR/users.json"
sudo chmod 755 "$APP_DIR"/*.py

# 4. Install systemd service
echo "[4/6] Installing systemd service..."
sudo tee /etc/systemd/system/freezer.service > /dev/null <<EOF
[Unit]
Description=Freezer sample storage server
After=network.target

[Service]
User=freezer
Group=freezer
WorkingDirectory=$APP_DIR
ExecStart=/usr/bin/python3 $APP_DIR/freezer_web_server.py --html freezer-mobile.html --host 127.0.0.1 --port 8362 --server-config $APP_DIR/server_config.json
Restart=on-failure
RestartSec=3

[Install]
WantedBy=multi-user.target
EOF
sudo systemctl daemon-reload
sudo systemctl enable freezer

# 5. Install nginx config (if nginx is installed)
if command -v nginx >/dev/null 2>&1; then
    echo "[5/6] Installing nginx config..."
    sed "s/your-domain.com/$DOMAIN/g" "$SCRIPT_DIR/nginx-freezer.conf" \
        | sudo tee /etc/nginx/sites-available/freezer.conf > /dev/null
    sudo ln -sf /etc/nginx/sites-available/freezer.conf /etc/nginx/sites-enabled/freezer.conf
    sudo nginx -t && sudo systemctl reload nginx || echo "nginx config test failed, check manually"
else
    echo "[5/6] nginx not found; skipping reverse-proxy config"
fi

# 6. Start service
echo "[6/6] Starting Freezer server..."
sudo systemctl restart freezer
sudo systemctl status freezer --no-pager || true

echo ""
echo "=== Deployment complete ==="
echo "Service: sudo systemctl status freezer"
echo "Logs: sudo journalctl -u freezer -f"
echo "URL: https://$DOMAIN"
