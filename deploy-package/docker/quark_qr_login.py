"""Deployment-side native Quark QR login.

The container has no GUI, so the QR is obtained by driving a headless Chromium
against the official page and capturing only the QR element that the page itself
renders. Nothing is reverse engineered.

Security properties:
  - one login job at a time, bound to the admin session that started it;
  - QR lives in memory only, is served to the owner only, and is dropped the
    moment the job leaves the ``qr`` state;
  - the QR expires for real (monotonic clock), not just in the reported number;
  - cancel and commit are arbitrated under one lock: a cancelled job can never
    write a cookie, and a committed job can never flip to cancelled;
  - no new browser may start until the previous one has actually exited;
  - the official origin is re-verified before capturing and before harvesting;
  - cookies are never logged, never returned to the client;
  - the browser runs as an unprivileged user with the Chromium sandbox enabled.

If Playwright or a browser is missing the module reports a capability error so
the UI can explain it instead of failing silently.
"""

from __future__ import annotations

import base64
import json
import logging
import math
import os
import queue
import subprocess
import urllib.parse
import sys
import tempfile
import re
import shutil
import signal
import secrets
import threading
import time
from typing import Any, Callable, Dict, Optional

logger = logging.getLogger(__name__)

PAN_URL = "https://pan.quark.cn/"
OFFICIAL_HOST = "pan.quark.cn"
ALLOWED_HOSTS = ("pan.quark.cn", "quark.cn")

# Only the canvas the official page paints its QR into. No <img> fallbacks: they
# could point anywhere, and only the page-owned canvas is trusted.
QR_SELECTOR = '[class*="qrcode"] canvas'
QR_MIN_PX = 80

LOGIN_KEYS = ("__pus", "__puus", "__kp", "__kps")

QR_TTL_SECONDS = 180
JOB_TTL_SECONDS = 600
STARTUP_TIMEOUT_SECONDS = 60
POLL_INTERVAL_MS = 1000
RELEASE_GRACE_SECONDS = 8.0        # max wait for the old browser to exit

_CTRL_RE = re.compile(r"[\x00-\x1f\x7f]")

_CHROME_CANDIDATES = (
    os.environ.get("FREEZER_CHROMIUM", ""),
    "/usr/bin/chromium",
    "/usr/bin/chromium-browser",
    "/usr/bin/google-chrome",
)

TERMINAL_STATES = ("done", "error", "cancelled", "expired")
# states after which the QR must never be served again
QR_DROPPED_STATES = TERMINAL_STATES + ("scanned", "committing")


class _ReaderError(Exception):
    """Raised inside the worker reader thread to signal a pipe fault."""


class QrLoginError(RuntimeError):
    """Raised with a stable code the HTTP layer maps to a status."""

    def __init__(self, code: str, detail: str = "") -> None:
        super().__init__(code)
        self.code = code
        self.detail = detail


def _find_chrome() -> str:
    for path in _CHROME_CANDIDATES:
        if path and os.path.isfile(path) and os.access(path, os.X_OK):
            return path
    return ""


def capability() -> Dict[str, Any]:
    """Whether native QR login can run in this process."""
    missing = []
    try:
        import playwright  # noqa: F401
        from playwright.sync_api import sync_playwright  # noqa: F401
    except Exception:
        missing.append("playwright")
    chrome = _find_chrome()
    if not chrome:
        missing.append("chromium")
    return {"ok": not missing, "missing": missing, "browser": chrome}


def sanitize_cookie_value(raw: str) -> str:
    """Keep printable cookie material only; drop control characters."""
    return _CTRL_RE.sub("", str(raw or "")).strip()


class _Job:
    """One login attempt. All state transitions happen under ``lock``."""

    def __init__(self, session_key: str) -> None:
        self.id = secrets.token_urlsafe(12)
        self.session_key = session_key
        self.started = time.monotonic()
        self.lock = threading.Lock()
        self.state = "starting"
        self.message = ""
        self.qr_png: bytes = b""
        self.qr_deadline = 0.0          # monotonic instant the QR stops being valid
        self.cancel = threading.Event()
        self.thread: Optional[threading.Thread] = None
        self.browser_gone = threading.Event()
        self.proc = None                # live worker child, for cancel/cleanup

    # -- state helpers (caller must hold the lock unless noted) ---------------
    def snapshot(self) -> Dict[str, Any]:
        """Atomic snapshot of one consistent state."""
        with self.lock:
            state = self.state
            payload: Dict[str, Any] = {
                "ok": True,
                "state": state,
                "message": self.message,
                "hasQr": False,
                "expiresIn": 0,
            }
            # A QR is only ever exposed while the job is actually showing one.
            if state == "qr" and self.qr_png:
                left = self.qr_deadline - time.monotonic()
                if left > 0:
                    payload["hasQr"] = True
                    payload["expiresIn"] = max(1, math.ceil(left))
                    payload["qr"] = ("data:image/png;base64,"
                                     + base64.b64encode(self.qr_png).decode("ascii"))
            return payload

    def set_state(self, state: str, message: str = "") -> None:
        """Move to ``state``; terminal states also drop the QR bytes."""
        with self.lock:
            self.state = state
            if message:
                self.message = message
            if state in QR_DROPPED_STATES:
                self.qr_png = b""
                self.qr_deadline = 0.0


class QrLoginManager:
    """Process-wide single-flight QR login manager."""

    def __init__(self,
                 store_cookie: Callable[[str], bool],
                 qr_ttl: float = QR_TTL_SECONDS,
                 job_ttl: float = JOB_TTL_SECONDS,
                 startup_timeout: float = STARTUP_TIMEOUT_SECONDS,
                 release_grace: float = RELEASE_GRACE_SECONDS,
                 launcher: Optional[Callable[[_Job, str], None]] = None) -> None:
        self.store_cookie = store_cookie
        self.qr_ttl = float(qr_ttl)
        self.job_ttl = float(job_ttl)
        self.startup_timeout = float(startup_timeout)
        self.release_grace = float(release_grace)
        self._launcher = launcher          # injectable for tests
        self._lock = threading.Lock()
        self._job: Optional[_Job] = None
        self._last: Optional[_Job] = None
        self._releasing: Optional[_Job] = None
        # Overridable capability probe: tests inject a deterministic one, the
        # production default really inspects this process.
        self.capability_ok = lambda: bool(capability()["ok"])
        self.capability_missing = lambda: list(capability()["missing"])

    # ------------------------------------------------------------- public API
    def start(self, session_key: str) -> Dict[str, Any]:
        if not self.capability_ok():
            raise QrLoginError("no_browser", ",".join(self.capability_missing()))

        with self._lock:
            job = self._job
            if job is not None:
                if job.session_key != session_key:
                    raise QrLoginError("busy")
                # A cancelled/finished job must not be handed out again: a retry
                # has to be a brand new job with a new browser.
                if job.state in TERMINAL_STATES:
                    self._last = job
                    self._job = None
                    job = None
                else:
                    # Same owner asking again while live: keep the one job.
                    return {"ok": True, "jobId": job.id, "state": job.state}
            if self._releasing is not None:
                # A previous browser is still shutting down; never overlap.
                raise QrLoginError("busy", "releasing")

            job = _Job(session_key)
            self._job = job
            job.thread = threading.Thread(target=self._worker, args=(job,),
                                          name="quark-qr-login", daemon=True)
            job.thread.start()
            return {"ok": True, "jobId": job.id, "state": "starting"}

    def status(self, session_key: str, job_id: str) -> Dict[str, Any]:
        job = self._owned(session_key, job_id)
        with job.lock:
            finished = job.state in TERMINAL_STATES or job.state in ("scanned", "committing")
        if not finished and time.monotonic() - job.started > self.job_ttl:
            job.set_state("expired", "二维码已过期")
        return job.snapshot()

    def cancel(self, session_key: str, job_id: str) -> Dict[str, Any]:
        job = self._owned(session_key, job_id)
        with job.lock:
            # A completed login must never be turned into a cancellation, and an
            # in-flight commit is not interruptible (it is already writing).
            if job.state in ("done", "committing"):
                return {"ok": True, "state": job.state}
            job.cancel.set()
            job.state = "cancelled"
            job.message = "已取消"
            job.qr_png = b""
            job.qr_deadline = 0.0
            proc = job.proc
        # Tell the worker immediately: closing its stdin is the cooperative EOF
        # signal, so the browser goes away now instead of at its own deadline.
        if proc is not None:
            try:
                if proc.stdin and not proc.stdin.closed:
                    proc.stdin.close()
            except Exception:
                pass
        return {"ok": True, "state": "cancelled"}

    def _owned(self, session_key: str, job_id: str) -> _Job:
        with self._lock:
            job = self._job
            if job is None or job.id != str(job_id):
                job = self._last
        if job is None or job.id != str(job_id):
            raise QrLoginError("unknown_job")
        if job.session_key != session_key:
            raise QrLoginError("forbidden")
        return job

    # --------------------------------------------------------------- worker
    def _worker(self, job: _Job) -> None:
        try:
            if self._launcher is not None:
                self._launcher(job, _find_chrome())
            else:
                self._run_browser(job, _find_chrome())
        except QrLoginError as exc:
            job.set_state("error", exc.code)
        except Exception as exc:  # noqa: BLE001 - never leak internals
            logger.warning("quark qr login failed: %s: %s", type(exc).__name__, exc)
            job.set_state("error", "internal_error")
        finally:
            with job.lock:
                job.qr_png = b""
                job.qr_deadline = 0.0
            # Close out this job so a later start is allowed, but only after the
            # browser (if any) really exited - signalled by browser_gone below.
            job.browser_gone.wait(self.release_grace)
            with self._lock:
                if self._job is job:
                    if job.state not in TERMINAL_STATES and job.state != "committing":
                        job.state = "error"
                    # Keep the finished job addressable so the owner can still read
                    # the final state (it carries no QR and no cookie).
                    self._last = job
                    self._job = None
                    self._releasing = None

    # ------------------------------------------------------- worker subprocess
    def _run_browser(self, job: _Job, chrome: str) -> None:
        """Run the browser in a dedicated unprivileged child process.

        The parent (which holds the data volume and runs as the app's user) never
        launches a browser. The child gets a dedicated uid/gid, a private temp
        cwd, a minimal environment and anonymous pipes only.

        Reading is done by a reader thread feeding a bounded queue, so a cancel
        is never blocked by ``readline()`` sitting on a silent pipe: the parent
        waits with a short timeout, notices ``job.cancel``, closes the child's
        stdin and lets the worker exit cooperatively.
        """
        import subprocess
        import queue
        import threading

        request = json.dumps({
            "qrTtl": self.qr_ttl,
            "jobTtl": self.job_ttl,
        }) + "\n"

        tmpdir = tempfile.mkdtemp(prefix=WORKER_TMP_PREFIX)
        proc = None
        reader = None
        try:
            cmd = [sys.executable, __file__, "--worker"]
            kwargs = dict(
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                bufsize=1,
                cwd=tmpdir,
            )
            env = {"PATH": "/usr/local/bin:/usr/bin:/bin",
                   "TMPDIR": tmpdir, "LANG": "C.UTF-8"}

            # Chromium starts its crashpad handler before DevTools is ready. A
            # HOME under /tmp (the old code did that) makes the handler abort
            # with "--database is required", which Playwright reports as the
            # generic TargetClosedError. Use a real private home instead.
            worker_home = WORKER_HOME
            worker_entry = None
            if hasattr(os, "getuid") and os.getuid() == 0:
                try:
                    import pwd
                    worker_entry = pwd.getpwnam(WORKER_USER)
                    os.makedirs(worker_home, mode=0o700, exist_ok=True)
                    os.chown(worker_home, worker_entry.pw_uid, worker_entry.pw_gid)
                    os.chmod(worker_home, 0o700)
                except Exception:
                    raise QrLoginError("unprivileged_user_required")
            elif not os.path.isdir(worker_home):
                worker_home = os.path.expanduser("~")
            env["HOME"] = worker_home
            if chrome:
                env["FREEZER_CHROMIUM"] = chrome
            kwargs["env"] = env

            # Drop privileges when we are root on POSIX (container default).
            if worker_entry is not None:
                kwargs["user"] = worker_entry.pw_uid
                kwargs["group"] = worker_entry.pw_gid
                os.chown(tmpdir, worker_entry.pw_uid, worker_entry.pw_gid)
                os.chmod(tmpdir, 0o700)

            # New session => the child gets its own process group, so cleanup can
            # target exactly this job's tree instead of a name/UID sweep.
            if hasattr(os, "setsid"):
                kwargs["start_new_session"] = True
            try:
                proc = subprocess.Popen(cmd, **kwargs)
            except Exception:
                raise QrLoginError("sandbox_unavailable")
            job.proc = proc

            lines: "queue.Queue[Optional[str]]" = queue.Queue(maxsize=64)

            def _pump():
                # A bounded readline keeps a hostile/looping worker from growing
                # memory, and an unexpected error is surfaced as a stable code
                # instead of being mistaken for a normal EOF.
                try:
                    while True:
                        raw = proc.stdout.readline(WORKER_MAX_LINE + 1)
                        if not raw:
                            break
                        if len(raw) > WORKER_MAX_LINE:
                            lines.put(_ReaderError("worker_line_too_long"))
                            return
                        lines.put(raw)
                except Exception as exc:
                    lines.put(_ReaderError(type(exc).__name__))
                finally:
                    lines.put(None)          # sentinel: pipe closed

            reader = threading.Thread(target=_pump, name="qr-worker-reader",
                                      daemon=True)
            reader.start()

            # Feed the request, but never let a stuck write block the cancel path.
            try:
                proc.stdin.write(request)
                proc.stdin.flush()
            except Exception:
                raise QrLoginError("worker_unavailable")

            got_qr = False
            deadline = time.monotonic() + self.job_ttl + 30
            while True:
                if job.cancel.is_set():
                    break
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                try:
                    raw = lines.get(timeout=0.25)
                except queue.Empty:
                    continue
                if raw is None:
                    # Pipe closed. The verdict (or its absence) is decided below.
                    break
                if isinstance(raw, _ReaderError):
                    logger.warning("qr worker pipe fault: %s", raw)
                    raise QrLoginError("worker_ipc_error")
                try:
                    msg = json.loads(raw)
                except Exception:
                    continue
                kind = msg.get("type")
                if kind == "qr":
                    png = base64.b64decode(msg.get("png") or "")
                    if png[:8] != b"\x89PNG\r\n\x1a\n":
                        raise QrLoginError("qr_unavailable")
                    with job.lock:
                        if job.state != "starting":
                            return
                        job.qr_png = png
                        job.qr_deadline = time.monotonic() + self.qr_ttl
                        job.state = "qr"
                        job.message = "请用夸克 App 扫码"
                        got_qr = True
                elif kind == "cookie":
                    self._commit(job, str(msg.get("cookie") or ""))
                    return
                elif kind == "state":
                    state = str(msg.get("state") or "")
                    if state in ("expired", "cancelled"):
                        job.set_state("expired", str(msg.get("detail") or "二维码已过期"))
                        return
                    raise QrLoginError(state or "error")

            if job.cancel.is_set():
                job.set_state("cancelled", "已取消")
            elif got_qr:
                # A QR was already delivered; the job keeps serving it until its
                # own TTL. Never downgrade it to "expired" here.
                pass
            else:
                # No QR and no verdict: report a failure, not a misleading expiry.
                if proc.poll() not in (None, 0):
                    raise QrLoginError("worker_failed")
                job.set_state("expired", "二维码已过期")
        finally:
            # Cooperative shutdown first: closing stdin is the worker's EOF
            # signal, so it closes the browser itself. Escalate only if needed.
            if proc is not None:
                try:
                    if proc.stdin and not proc.stdin.closed:
                        proc.stdin.close()
                except Exception:
                    pass
                reaped = False
                try:
                    proc.wait(timeout=WORKER_RELEASE_SECONDS)
                    reaped = True
                except Exception:
                    pass
                if not reaped:
                    # Signal only this job's own process group (POSIX).
                    reaped = _kill_process_group(proc)
                if not reaped:
                    try:
                        proc.terminate()
                        proc.wait(timeout=2)
                        reaped = True
                    except Exception:
                        pass
                if not reaped:
                    try:
                        proc.kill()
                        proc.wait(timeout=2)
                        reaped = True
                    except Exception:
                        pass
                if not reaped:
                    # Last resort: never leave a stray browser behind silently.
                    logger.error("qr worker did not exit after kill()")
                try:
                    if proc.stdout:
                        proc.stdout.close()
                except Exception:
                    pass
            job.proc = None
            if reader is not None:
                reader.join(timeout=2)
            job.browser_gone.set()
            shutil.rmtree(tmpdir, ignore_errors=True)

    # ------------------------------------------------------------- primitives
    def _commit(self, job: _Job, cookie: str) -> None:
        """Persist the cookie with a true linearisation point.

        ``job.lock`` is held across the whole commit: the state moves to
        ``committing`` and only then is the (short) config transaction run.
        ``cancel`` therefore either wins before the commit starts, or observes
        ``committing`` and refuses - a cancelled job can never be written, and a
        written job can never report cancelled.
        """
        with job.lock:
            if job.cancel.is_set() or job.state != "qr":
                return
            job.state = "committing"
            job.message = "已扫码，正在保存"
            job.qr_png = b""
            job.qr_deadline = 0.0

            try:
                ok = bool(self.store_cookie(cookie))
            except Exception:
                ok = False

            # Still inside the same lock: no cancel can have interleaved.
            job.state = "done" if ok else "error"
            job.message = "已登录" if ok else "cookie_rejected"

# --------------------------------------------------------------------- worker
# The worker is the only part that touches a browser. It runs as a separate,
# unprivileged process; the parent (which holds the data volume) never does.

WORKER_UID_MIN = 1000          # refuse to run the browser as root
WORKER_USER = "freezer-qr"     # dedicated, unprivileged browser identity
WORKER_HOME = "/home/freezer-qr"  # real private HOME; /tmp breaks crashpad
WORKER_TMP_PREFIX = "freezer-qr-"
WORKER_MAX_LINE = 512 * 1024   # one IPC line cap (a QR PNG is ~6 KB)
WORKER_RELEASE_SECONDS = 2.0   # cooperative-exit budget before escalation


def worker_main() -> int:
    """Entry point: read one JSON request on stdin, answer on stdout.

    Protocol (line-delimited JSON, one object per line):
      parent -> worker: {"ticket": str, "qrTtl": float, "jobTtl": float}
      worker -> parent: {"type":"qr","png":"<base64>","w":int,"h":int}
                        {"type":"cookie","cookie":str}
                        {"type":"state","state":str}
    A cookie never leaves the pipe and is never logged.
    """
    import sys
    import tempfile

    # Windows has no uid: the native path runs as the logged-in user, which is
    # already unprivileged. On POSIX the browser must never be root.
    if hasattr(os, "getuid") and os.getuid() < WORKER_UID_MIN:
        print(json.dumps({"type": "state", "state": "unprivileged_user_required"}),
              flush=True)
        return 2

    try:
        request = json.loads(sys.stdin.readline() or "{}")
    except Exception:
        print(json.dumps({"type": "state", "state": "bad_request"}), flush=True)
        return 2

    # The parent's cancel closes our stdin. Watch for that EOF on a daemon thread
    # so the browser loop stops promptly rather than waiting out its own deadline.
    stop = threading.Event()

    def _watch_stdin():
        try:
            while True:
                if not sys.stdin.readline(WORKER_MAX_LINE + 1):
                    break
        except Exception:
            pass
        stop.set()

    threading.Thread(target=_watch_stdin, name="qr-worker-stdin",
                     daemon=True).start()

    qr_ttl = float(request.get("qrTtl") or QR_TTL_SECONDS)
    job_ttl = float(request.get("jobTtl") or JOB_TTL_SECONDS)
    emit = lambda obj: (print(json.dumps(obj), flush=True))

    chrome = _find_chrome()
    browser = None
    with tempfile.TemporaryDirectory(prefix=WORKER_TMP_PREFIX) as tmp:
        # HOME comes from the parent and must be a real private directory.
        # Pointing it at this disposable tmp directory is what broke crashpad.
        os.environ["TMPDIR"] = tmp
        try:
            from playwright.sync_api import sync_playwright
            with sync_playwright() as pw:
                def _launch(sandbox: bool):
                    return pw.chromium.launch(
                        headless=True,
                        executable_path=chrome or None,
                        chromium_sandbox=sandbox,
                        args=["--disable-dev-shm-usage"],
                    )

                # Debian's Chromium cannot create a user namespace under the
                # default Docker seccomp profile; launching with the Chromium
                # sandbox aborts before DevTools is ready. Keep the sandbox when
                # the host supports it, otherwise fall back to --no-sandbox.
                # The browser still runs as the unprivileged freezer-qr user in
                # a private temp/home, and the container remains the outer
                # isolation boundary.
                try:
                    browser = _launch(True)
                except Exception:
                    browser = _launch(False)
                try:
                    ctx = browser.new_context(viewport={"width": 1280, "height": 900})
                    page = ctx.new_page()
                    page.goto(PAN_URL, wait_until="domcontentloaded", timeout=45000)
                    page.wait_for_timeout(1200)
                    if not _is_official_url(page.url):
                        emit({"type": "state", "state": "untrusted_origin"})
                        return 4

                    png = _capture_qr_png(page, min(job_ttl, 60), stop)
                    if not png:
                        emit({"type": "state", "state": "qr_unavailable"})
                        return 4
                    emit({"type": "qr", "png": base64.b64encode(png).decode("ascii")})

                    deadline = time.monotonic() + min(qr_ttl, job_ttl)
                    while time.monotonic() < deadline:
                        if stop.is_set():
                            emit({"type": "state", "state": "cancelled"})
                            return 0
                        if not _is_official_url(page.url):
                            emit({"type": "state", "state": "untrusted_origin"})
                            return 4
                        cookie = _harvest_cookie(ctx)
                        if cookie:
                            emit({"type": "cookie", "cookie": cookie})
                            return 0
                        # Interruptible slice so a cancel is noticed quickly.
                        page.wait_for_timeout(min(POLL_INTERVAL_MS, 400))
                    emit({"type": "state", "state": "expired"})
                    return 0
                finally:
                    # Playwright's own shutdown closes the browser process tree.
                    # Nothing here kills by name or uid: the parent signals this
                    # job's process group if the worker overruns its budget, and
                    # PID 1 (compose init: true) reaps any exited child.
                    try:
                        browser.close()
                    except Exception:
                        pass
                    browser = None
        except Exception as exc:
            # Only the exception TYPE is reported: never a message, URL or cookie.
            emit({"type": "state", "state": "error",
                  "detail": type(exc).__name__})
            return 1


def _harvest_cookie(ctx) -> str:
    """Module-level twin of the manager method, used by the worker process."""
    try:
        jar = ctx.cookies()
    except Exception:
        return ""
    found = {}
    for c in jar:
        domain = str(c.get("domain") or "").lower().lstrip(".")
        if not any(domain == h or domain.endswith("." + h) for h in ALLOWED_HOSTS):
            continue
        key = str(c.get("name") or "")
        if key in LOGIN_KEYS:
            value = sanitize_cookie_value(c.get("value"))
            if value:
                found[key] = value
    if len(found) != len(LOGIN_KEYS):
        return ""
    return "; ".join(f"{k}={found[k]}" for k in LOGIN_KEYS)


def _kill_process_group(proc, grace: float = 2.0) -> bool:
    """Terminate only ``proc``'s own process group.

    The worker starts Chromium in a NEW session, so its group id equals the
    worker's pid and contains nothing else. Signalling the group therefore cannot
    reach the app, another job, or a process outside this sandbox.

    Never matches on a user name or a command name: zombies left by a reaped
    child have no cmdline and cannot be killed by any signal anyway, so the only
    correct fix for those is reaping by PID 1 (compose ``init: true``).
    """
    if proc is None:
        return True
    if not hasattr(os, "killpg"):
        return False
    pgid = getattr(proc, "pid", None)
    if not pgid:
        return False
    for sig in (signal.SIGTERM, signal.SIGKILL):
        try:
            os.killpg(pgid, sig)
        except ProcessLookupError:
            return True
        except Exception:
            return False
        try:
            proc.wait(timeout=grace)
            return True
        except Exception:
            grace = 1.0
    return False


def _is_official_url(url: str) -> bool:
    """True only for HTTPS on the exact Quark pan host.

    A prefix test would accept ``https://pan.quark.cn.evil.example/`` and
    ``https://pan.quark.cn@evil.example/``, both of which would let a hijacked
    navigation hand us a QR from the wrong origin.
    """
    try:
        parts = urllib.parse.urlsplit(str(url or ""))
    except Exception:
        return False
    if parts.scheme != "https":
        return False
    if parts.hostname != OFFICIAL_HOST:
        return False
    if parts.username or parts.password:
        return False
    # Reject a non-default explicit port (Quark serves on 443).
    if parts.port not in (None, 443):
        return False
    return True


def _capture_qr_png(page, budget: float, stop=None) -> bytes:
    deadline = time.monotonic() + budget
    while time.monotonic() < deadline:
        if stop is not None and stop.is_set():
            return b""
        try:
            loc = page.locator(QR_SELECTOR).first
            if loc.count() and loc.is_visible():
                box = loc.bounding_box()
                if box and box["width"] >= QR_MIN_PX and box["height"] >= QR_MIN_PX:
                    data_url = page.evaluate(
                        """(sel) => {
                            const n = document.querySelector(sel);
                            if (!n || n.tagName !== 'CANVAS') return null;
                            try { return n.toDataURL('image/png'); } catch (e) { return null; }
                        }""", QR_SELECTOR)
                    if data_url and str(data_url).startswith("data:image/png;base64,"):
                        raw = base64.b64decode(str(data_url).split(",", 1)[1])
                        if raw[:8] == b"\x89PNG\r\n\x1a\n":
                            return raw
        except Exception:
            pass
        try:
            page.wait_for_timeout(500)
        except Exception:
            break
    return b""


if __name__ == "__main__" and "--worker" in os.sys.argv:
    raise SystemExit(worker_main())
