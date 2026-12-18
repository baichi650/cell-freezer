ARG BASE_IMAGE=python:3.12-slim
FROM $BASE_IMAGE

WORKDIR /app

# Native Quark QR login reuses Debian's chromium plus the Playwright driver,
# so the container can render the official QR itself.
ENV DEBIAN_FRONTEND=noninteractive
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        chromium \
        chromium-sandbox \
        fonts-liberation \
        ca-certificates \
    && rm -rf /var/lib/apt/lists/*

RUN pip install --no-cache-dir --disable-pip-version-check \
        playwright==1.58.0 \
        onnxruntime==1.32.0 \
        tokenizers==0.23.3

COPY docker/freezer_app.py docker/freezer_web_server.py docker/freezer-web.html docker/freezer-mobile.html docker/index.html docker/xlsx.full.min.js ./
COPY docker/i18n ./i18n
# PWA: manifest, service worker, install/update helper, offline store and icons.
# Served by the same static handler next to freezer-mobile.html, so manifest
# start_url "../freezer-mobile.html" and scope "../" resolve to the app root.
COPY pwa ./pwa
# Mobile web client (HTML+JS rewrite of the Android app), served at /mobile/.
COPY docker/mobile ./mobile
# Server-hosted release downloads (Android package + apk.json). Staged by the
# release script; the static handler serves them at /downloads/.
COPY docker/downloads ./downloads
# Login background used by the shared two-column login page.
COPY docker/desktop-login-cryostorage.jpg ./
# Runtime helper modules imported by freezer_app.py: without these the packaged
# app silently loses Quark upload/QR login and server-side translation.
COPY docker/quark_drive.py docker/quark_qr_login.py docker/translate_service.py ./
COPY docker/entrypoint.sh /entrypoint.sh

# Dedicated unprivileged identity for the QR browser worker (see
# quark_qr_login.py): the browser never runs as the app's root user.
RUN groupadd -g 1500 freezer-qr && useradd -u 1500 -g freezer-qr -M -s /usr/sbin/nologin freezer-qr
RUN mkdir -p /app/data && \
    chmod +x /entrypoint.sh

EXPOSE 8362

VOLUME ["/app/data"]

ENTRYPOINT ["/entrypoint.sh"]
