#!/usr/bin/env python3
"""
Headless web server for the mobile/iPhone build.

Serves one static HTML entry and the same local inventory API routes used by
the desktop build, without creating a native window.
"""

from __future__ import annotations

import argparse
import logging
import pathlib
import socket
import threading
from typing import Iterable

from freezer_app import UiStaticService, default_server_config_path, load_server_config, resolve_html_path


def collect_host_urls(host: str, port: int) -> list[str]:
    urls: list[str] = []
    bind_host = str(host or "0.0.0.0").strip()
    if bind_host in ("0.0.0.0", "::", ""):
        urls.append(f"http://127.0.0.1:{port}")
        with threading.Lock():
            try:
                hostname = socket.gethostname()
                for row in socket.getaddrinfo(hostname, None, family=socket.AF_INET, type=socket.SOCK_STREAM):
                    ip = str(row[4][0] or "").strip()
                    if ip and not ip.startswith("127.") and f"http://{ip}:{port}" not in urls:
                        urls.append(f"http://{ip}:{port}")
            except OSError:
                pass
    else:
        urls.append(f"http://{bind_host}:{port}")
    return urls


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Freezer mobile/iPhone web server")
    parser.add_argument("--html", default="mobile-ios/freezer-ios.html", help="HTML entry file")
    parser.add_argument("--host", default=None, help="Bind host (default from server config or 0.0.0.0)")
    parser.add_argument("--port", type=int, default=None, help="Bind port (default from server config or 8362)")
    parser.add_argument("--server-config", default=str(default_server_config_path()), help="Server config JSON path")
    parser.add_argument("--log-level", default="INFO", help="Logging level")
    return parser


def main() -> int:
    args = build_parser().parse_args()
    logging.basicConfig(
        level=getattr(logging, str(args.log_level).upper(), logging.INFO),
        format="[%(asctime)s] %(levelname)s %(message)s",
    )
    config_path = pathlib.Path(args.server_config).expanduser()
    server_config = load_server_config(config_path)
    html_path = resolve_html_path(args.html)
    bind_host = str(args.host or server_config.get("listenHost") or "0.0.0.0").strip() or "0.0.0.0"
    bind_port = int(args.port or server_config.get("listenPort") or 8362)
    ui = UiStaticService(
        html_path=html_path,
        host=bind_host,
        port=bind_port,
        server_config_path=config_path,
    )
    try:
        ui.start()
        entry_name = html_path.name
        for url in collect_host_urls(args.host, ui.port):
            logging.info("Freezer mobile web ready: %s/", url.rstrip("/"))
            logging.info("Direct entry: %s/%s", url.rstrip("/"), entry_name)
        logging.info("Press Ctrl+C to stop.")
        threading.Event().wait()
    except KeyboardInterrupt:
        logging.info("Stopping Freezer mobile web server...")
    finally:
        ui.stop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
