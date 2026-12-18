import importlib.util
import json
from functools import partial
from http.client import HTTPConnection
from http.server import ThreadingHTTPServer
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import threading
import unittest


ROOT = Path(__file__).resolve().parents[1] / "deploy-package"
BACKENDS = ("docker/freezer_app.py", "freezer_app.py")


def load_backend(relative):
    path = ROOT / relative
    name = "freezer_session_" + relative.replace("/", "_").replace(".", "_")
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    sys.path.insert(0, str(path.parent))
    try:
        spec.loader.exec_module(module)
    finally:
        sys.path.pop(0)
    return module


class HttpSessionTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.backends = {relative: load_backend(relative) for relative in BACKENDS}

    def fixture(self, module):
        root = Path(self.enterContext(TemporaryDirectory()))
        users, sessions = root / "users.json", root / "auth_sessions.json"
        users.write_text(json.dumps({"users": [
            {"username": "qa", "role": "admin", "password": "fixture-only-test"},
        ]}), encoding="utf-8")
        store = module.MiniProgramAuthStore(users, sessions)
        return root, users, sessions, store

    def start(self, module, root, store):
        handler = partial(module.QuietStaticHandler, directory=str(root), mini_auth_store=store)
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server.server_port

    def request(self, port, route, payload=None, *, cookie="", bearer="", origin=None, browser=True):
        headers = {"Content-Type": "application/json"}
        if browser:
            headers["X-Freezer-Web-Session"] = "1"
            headers["Origin"] = origin or f"http://127.0.0.1:{port}"
        if cookie:
            headers["Cookie"] = cookie
        if bearer:
            headers["Authorization"] = "Bearer " + bearer
        connection = HTTPConnection("127.0.0.1", port, timeout=4)
        try:
            connection.request("POST", f"/api/auth/{route}", json.dumps(payload or {}), headers)
            response = connection.getresponse()
            return response.status, response.getheader("Set-Cookie"), json.load(response)
        finally:
            connection.close()

    def test_remember_resume_revoke_and_legacy_bearer(self):
        for name, module in self.backends.items():
            with self.subTest(backend=name):
                root, users, sessions, store = self.fixture(module)
                port = self.start(module, root, store)
                login = {"username": "qa", "password": "fixture-only-test", "rememberBrowserSession": True}
                status, header, access = self.request(port, "login", login)
                self.assertEqual(status, 200)
                self.assertTrue(access["browserSessionRemembered"])
                self.assertIn("; Path=/;", header)
                self.assertIn("HttpOnly; Secure; SameSite=Strict", header)
                cookie = header.split(";", 1)[0]
                cookie_secret = cookie.split("=", 1)[1]
                self.assertNotIn(cookie_secret, sessions.read_text(encoding="utf-8"))
                self.assertNotIn(cookie_secret, json.dumps(access))
                self.assertIsNone(store.get_session(cookie_secret))

                reloaded = module.MiniProgramAuthStore(users, sessions)
                other_port = self.start(module, root, reloaded)
                resume = {"resumeBrowserSession": True}
                status, _, _ = self.request(other_port, "login", resume, cookie=cookie,
                                             origin="https://unrelated.example.org")
                self.assertEqual(status, 401)
                status, _, next_access = self.request(other_port, "login", resume, cookie=cookie)
                self.assertEqual(status, 200)
                self.assertNotEqual(next_access["token"], access["token"])
                status, header, _ = self.request(other_port, "logout", cookie=cookie, bearer=next_access["token"])
                self.assertEqual(status, 200)
                self.assertIn("Max-Age=0", header)
                self.assertIsNone(reloaded.get_session(next_access["token"]))
                self.assertIsNone(reloaded.get_session(access["token"]))
                self.assertEqual(self.request(other_port, "login", resume, cookie=cookie)[0], 401)

                status, header, legacy = self.request(other_port, "login", login, browser=False)
                self.assertEqual(status, 200)
                self.assertIsNone(header)
                self.assertIsNotNone(reloaded.get_session(legacy["token"]))
                self.assertEqual(self.request(other_port, "logout", bearer=legacy["token"], browser=False)[0], 200)

    def test_password_change_revokes_saved_and_active_sessions(self):
        for name, module in self.backends.items():
            with self.subTest(backend=name):
                root, users, sessions, store = self.fixture(module)
                port = self.start(module, root, store)
                status, header, access = self.request(port, "login", {
                    "username": "qa", "password": "fixture-only-test", "rememberBrowserSession": True,
                })
                self.assertEqual(status, 200)
                cookie = header.split(";", 1)[0]
                status, _, _ = self.request(port, "password", {"oldPassword": "wrong", "newPassword": "fixture-new-test"},
                                             cookie=cookie, bearer=access["token"])
                self.assertEqual(status, 400)
                status, header, _ = self.request(port, "password", {"oldPassword": "fixture-only-test", "newPassword": "fixture-new-test"},
                                                  cookie=cookie, bearer=access["token"])
                self.assertEqual(status, 200)
                self.assertIn("Max-Age=0", header)
                self.assertEqual(self.request(port, "login", {"resumeBrowserSession": True}, cookie=cookie)[0], 401)
                self.assertIsNone(store.get_session(access["token"]))
                saved = module.MiniProgramAuthStore(users, sessions)
                self.assertIsNone(saved.get_session(access["token"]))

    def test_explicit_remembered_password_relogin_and_forget(self):
        for name, module in self.backends.items():
            with self.subTest(backend=name):
                root, users, sessions, store = self.fixture(module)
                port = self.start(module, root, store)
                login = {"username": "qa", "password": "fixture-only-test", "rememberBrowserSession": True}
                resume = {"resumeBrowserSession": True, "rememberedUsername": "qa"}
                _, header, _ = self.request(port, "login", login)
                auto_cookie = header.split(";", 1)[0]
                self.assertEqual(self.request(port, "login", resume, cookie=auto_cookie)[0], 401)

                status, header, initial = self.request(port, "login", {**login, "rememberPassword": True}, cookie=auto_cookie)
                self.assertEqual(status, 200)
                self.assertTrue(initial["passwordRemembered"])
                cookie = header.split(";", 1)[0]
                self.assertNotIn(login["password"], sessions.read_text(encoding="utf-8"))
                self.assertEqual(self.request(port, "login", {**resume, "rememberedUsername": "other"}, cookie=cookie)[0], 401)

                status, header, info = self.request(port, "logout", {"keepRememberedPassword": True},
                                                    cookie=cookie, bearer=initial["token"])
                self.assertEqual(status, 200)
                self.assertTrue(info["rememberedPasswordKept"])
                self.assertIsNone(header)
                self.assertIsNone(store.get_session(initial["token"]))
                reloaded = module.MiniProgramAuthStore(users, sessions)
                port = self.start(module, root, reloaded)
                status, _, resumed = self.request(port, "login", resume, cookie=cookie)
                self.assertEqual(status, 200)
                self.assertTrue(resumed["passwordRemembered"])
                self.assertEqual(resumed["session"]["username"], "qa")

                status, header, info = self.request(port, "logout", cookie=cookie)
                self.assertEqual(status, 200)
                self.assertFalse(info["rememberedPasswordKept"])
                self.assertIn("Max-Age=0", header)
                self.assertIsNone(reloaded.get_session(resumed["token"]))
                self.assertEqual(self.request(port, "login", resume, cookie=cookie)[0], 401)


if __name__ == "__main__":
    unittest.main()
