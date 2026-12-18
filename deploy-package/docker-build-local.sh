#!/usr/bin/env bash
# Build Docker image using the NAS's own Python (no internet needed)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SERVER_DIR="$SCRIPT_DIR/docker"
IMAGE_NAME="${1:-freezer-server}"
TAG="${2:-latest}"
FULL_IMAGE="${IMAGE_NAME}:${TAG}"

echo "== Building $FULL_IMAGE using local Python =="

# 1. Create a minimal root filesystem with Python from the NAS
BUILD_DIR=$(mktemp -d)
echo "Build dir: $BUILD_DIR"

mkdir -p "$BUILD_DIR/rootfs/app"
mkdir -p "$BUILD_DIR/rootfs/app/data"

# Copy application files
cp "$SERVER_DIR/freezer_app.py" "$BUILD_DIR/rootfs/app/"
cp "$SERVER_DIR/freezer_web_server.py" "$BUILD_DIR/rootfs/app/"
[ -f "$SERVER_DIR/freezer-mobile.html" ] && cp "$SERVER_DIR/freezer-mobile.html" "$BUILD_DIR/rootfs/app/" || true
cp "$SCRIPT_DIR/server_config.json" "$BUILD_DIR/rootfs/app/" 2>/dev/null || true

# Create entrypoint
cat > "$BUILD_DIR/rootfs/app/entrypoint.sh" << 'SHEOF'
#!/usr/bin/env bash
set -euo pipefail
cd /app
exec python3 freezer_web_server.py --html freezer-mobile.html --host 0.0.0.0 --port 8362 --server-config server_config.json --log-level "${LOG_LEVEL:-INFO}"
SHEOF
chmod +x "$BUILD_DIR/rootfs/app/entrypoint.sh"

# 2. Create Dockerfile
cat > "$BUILD_DIR/Dockerfile" << 'EOF'
FROM scratch
COPY rootfs/ /
WORKDIR /app
EXPOSE 8362
ENTRYPOINT ["/app/entrypoint.sh"]
EOF

# 3. Build using system python as base
# First create a minimal Debian-based rootfs with python3
ROOTFS="$BUILD_DIR/rootfs"

# Find python3 and its dependencies
PYTHON_BIN=$(which python3)
echo "Using Python: $PYTHON_BIN"

# Create necessary directories
for dir in /usr/bin /usr/lib /usr/share /lib /lib64 /etc; do
  mkdir -p "$ROOTFS$dir" 2>/dev/null || true
done

# Copy python3 binary
cp "$PYTHON_BIN" "$ROOTFS/usr/bin/"
cp "$(which bash)" "$ROOTFS/usr/bin/" 2>/dev/null || true
cp "$(which sh)" "$ROOTFS/bin/" 2>/dev/null || true

# Find and copy shared libraries
echo "Copying shared libraries..."
LIBS=$(ldd "$PYTHON_BIN" 2>/dev/null | grep -o '/[^ ]*' | sort -u || true)
for lib in $LIBS; do
  mkdir -p "$ROOTFS$(dirname "$lib")" 2>/dev/null || true
  cp "$lib" "$ROOTFS$lib" 2>/dev/null || true
done

# Copy python stdlib
PYTHON_LIB=$(python3 -c "import sysconfig; print(sysconfig.get_path('stdlib'))")
PYTHON_DIR=$(dirname "$PYTHON_LIB")
echo "Copying Python stdlib from $PYTHON_DIR ..."
mkdir -p "$ROOTFS$PYTHON_DIR"
cp -r "$PYTHON_LIB" "$ROOTFS$PYTHON_DIR/" 2>/dev/null || true

# Create /etc/passwd for root user
echo "root:x:0:0:root:/root:/bin/sh" > "$ROOTFS/etc/passwd"
echo "root:!x:19891:0:99999:7:::" > "$ROOTFS/etc/shadow"

# Copy essential configs
cp /etc/nsswitch.conf "$ROOTFS/etc/" 2>/dev/null || true
cp /etc/hosts "$ROOTFS/etc/" 2>/dev/null || true
cp /etc/resolv.conf "$ROOTFS/etc/" 2>/dev/null || true

# 4. Create tar and import
echo "Creating rootfs tar..."
cd "$BUILD_DIR"
tar cf rootfs.tar -C rootfs .

echo "Importing base image..."
docker import rootfs.tar freezer-base:local

# 5. Build final image
cat > "$BUILD_DIR/Dockerfile.final" << EOF
FROM freezer-base:local
WORKDIR /app
EXPOSE 8362
ENTRYPOINT ["/app/entrypoint.sh"]
EOF

echo "Building final image..."
docker build -t "$FULL_IMAGE" -f "$BUILD_DIR/Dockerfile.final" "$BUILD_DIR"

# 6. Cleanup
echo "Cleaning up..."
rm -rf "$BUILD_DIR"
docker rmi freezer-base:local 2>/dev/null || true

echo ""
echo "== Build complete: $FULL_IMAGE =="
echo ""
echo "To run:"
echo "  docker run -d --restart unless-stopped -p 8362:8362 --name freezer $FULL_IMAGE"
echo ""
echo "Or use docker-compose:"
echo "  docker compose up -d"
