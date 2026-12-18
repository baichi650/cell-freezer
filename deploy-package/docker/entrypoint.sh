#!/bin/sh
set -eu

USERS_FILE="/app/data/users.json"
LEGACY_USERS_FILE="/app/users.json"

# Migrate legacy users.json to persistent volume
if [ ! -f "$USERS_FILE" ] && [ -f "$LEGACY_USERS_FILE" ]; then
  echo "Migrating users.json from $LEGACY_USERS_FILE to $USERS_FILE"
  cp "$LEGACY_USERS_FILE" "$USERS_FILE"
fi

# Create default users.json only on first run
if [ ! -f "$USERS_FILE" ]; then
  if [ -n "${FREEZER_USERNAME:-}" ] && [ -n "${FREEZER_PASSWORD_PLAIN:-}" ]; then
    HASH=$(python3 -c "import hashlib,sys; print(hashlib.sha256(sys.argv[1].encode()).hexdigest())" "$FREEZER_PASSWORD_PLAIN")
    cat > "$USERS_FILE" <<EOF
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
    echo "Generated users.json from FREEZER_USERNAME env"
  else
    DEFAULT_PW=$(python3 -c "import secrets; print(secrets.token_urlsafe(12))")
    HASH=$(python3 -c "import hashlib,sys; print(hashlib.sha256(sys.argv[1].encode()).hexdigest())" "$DEFAULT_PW")
    cat > "$USERS_FILE" <<EOF
{
  "tokenTtlHours": 168,
  "users": [
    {
      "username": "admin",
      "passwordSha256": "$HASH",
      "displayName": "Freezer Admin",
      "role": "admin"
    }
  ]
}
EOF
    echo "Created users.json with a random admin password: $DEFAULT_PW"
    echo "Set FREEZER_PASSWORD_PLAIN to choose your own credentials before first start."
  fi
else
  echo "users.json exists at $USERS_FILE, preserving"
fi

# Generate server_config.json if not mounted
if [ ! -f /app/server_config.json ]; then
  cat > /app/server_config.json <<EOF
{
  "dataRoot": "/app/data",
  "listenHost": "0.0.0.0",
  "listenPort": 8362,
  "tokenTtlHours": 168,
  "usersFile": "$USERS_FILE",
  "logLevel": "INFO"
}
EOF
else
  # Always ensure usersFile points to the persistent path
  # If JSON parse fails (e.g. corrupted file), generate a fresh minimal config
  TMP=$(mktemp)
  if python3 -c "
import json, sys
try:
    with open('/app/server_config.json') as f:
        cfg = json.load(f)
    cfg['usersFile'] = '$USERS_FILE'
    with open('$TMP', 'w') as f:
        json.dump(cfg, f, indent=2)
    sys.exit(0)
except Exception as e:
    print('Warning: failed to parse server_config.json, regenerating:', e, file=sys.stderr)
    sys.exit(1)
" 2>&1; then
    mv "$TMP" /app/server_config.json
  else
    rm -f "$TMP"
    echo "Regenerating server_config.json with defaults" >&2
    cat > /app/server_config.json <<EOF
{
  "dataRoot": "/app/data",
  "listenHost": "0.0.0.0",
  "listenPort": 8362,
  "tokenTtlHours": 168,
  "usersFile": "$USERS_FILE",
  "logLevel": "INFO"
}
EOF
  fi
fi

HTML="${FREEZER_HTML:-freezer-mobile.html}"

exec python3 freezer_web_server.py \
  --html "$HTML" \
  --host 0.0.0.0 \
  --port 8362 \
  --server-config /app/server_config.json \
  --log-level "${LOG_LEVEL:-INFO}"
