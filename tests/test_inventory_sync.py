"""Isolated regression checks for the Docker web inventory write path."""
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from probe_concurrent_commits import DEPLOY, call, fa


class InventorySync(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        users = root / "users.json"
        users.write_text(json.dumps({"users": [{
            "username": "u", "displayName": "U", "role": "admin",
            "passwordSha256": fa.hashlib.sha256(b"p").hexdigest()
        }]}))
        config = root / "server_config.json"
        config.write_text(json.dumps({"dataRoot": str(root), "usersFile": str(users),
                                      "listenHost": "127.0.0.1", "listenPort": 0}))
        self.ui = fa.UiStaticService(html_path=DEPLOY / "freezer-web.html",
                                     host="127.0.0.1", port=0, server_config_path=config)
        self.ui.start()
        self.addCleanup(self.ui.stop)
        self.base = f"http://127.0.0.1:{self.ui.port}"
        self.token = call(self.base + "/api/auth/login", body={"username": "u", "password": "p"})[1]["token"]
        self.seed = {
            "folders": {"f": {"id": "f", "name": "F", "visibility": "public"}},
            "boxes": {"b": {"id": "b", "name": "B", "folderId": "f", "rows": 2, "cols": 2,
                            "visibility": "public", "vials": {}}}
        }
        self.api("state/save", self.seed)

    def api(self, route, body=None, status=200):
        code, data = call(self.base + "/api/" + route, self.token, body)
        self.assertEqual(code, status, data)
        return data

    def vials(self):
        return self.api("boxes/b")["box"]["vials"]

    def test_sample_receipts_and_atomic_log(self):
        meta = self.api("bootstrap")["boxMeta"]["b"]
        request = {
            "operationId": "sample-op-test", "boxId": "b", "pos": "1-1",
            "expectedBoxRev": meta["boxRev"], "expectedContentHash": meta["contentHash"],
            "record": {"name": "A", "type": "cell", "extra": "keep"},
            "cellChangeLogs": [{"boxId": "b", "pos": "1-1", "action": "store",
                                "at": "2026-12-14T02:01:00Z", "batchId": "test"}],
        }
        version = self.api("state/version")
        store = self.ui.storage_backend
        write = store.write_json

        def fail_log(path, payload):
            if path == "logs/cell_change_tail.json":
                return {"ok": False, "message": "log unavailable"}
            return write(path, payload)

        query = "state/version?operationId=sample-op-test"
        with patch.object(store, "write_json", fail_log):
            self.api("cells/commit", request, 502)
        self.assertEqual(self.api("state/version"), version)
        self.assertIsNone(self.api(query)["receipt"])
        self.assertEqual(self.vials(), {})
        receipt = self.api("cells/commit", request)
        self.assertEqual(self.api(query)["receipt"], receipt)
        self.assertEqual(self.api("cells/commit", request), receipt)
        self.assertEqual(self.api("state/version")["revision"], version["revision"] + 1)
        self.assertEqual(len(self.api("logs")["cellChangeLogs"]), 1)
        self.assertNotIn("extra", self.api("logs")["cellChangeLogs"][0]["after"])
        request["record"]["name"] = "changed"
        self.assertEqual(self.api("cells/commit", request, 409)["reason"], "operation_mismatch")
        self.assertEqual(self.vials()["1-1"]["name"], "A")
        self.assertEqual(self.vials()["1-1"]["extra"], "keep")
        # No cached receipt after restart: the old box revision still forbids replay.
        store.write_receipts.clear()
        self.assertEqual(self.api("cells/commit", request, 409)["reason"], "revision_mismatch")
        self.assertEqual(len(self.api("logs")["cellChangeLogs"]), 1)

    def test_inventory_round_trip(self):
        self.seed["boxes"]["b"]["vials"]["1-1"] = {"type": "cell", "name": "original"}
        self.api("state/save", self.seed)
        backup = self.api("admin/database/export")
        self.seed["boxes"]["b"]["vials"].clear()
        self.api("state/save", self.seed)
        self.api("admin/database/import", backup.get("backup", backup))
        self.token = call(self.base + "/api/auth/login", body={"username": "u", "password": "p"})[1]["token"]
        self.assertEqual(self.vials()["1-1"]["name"], "original")

    def test_write_failure_rollback(self):
        storage = self.ui.storage_backend
        write = storage.write_json
        version = self.api("state/version")
        self.seed["boxes"]["b"]["vials"]["1-1"] = {"type": "cell", "name": "trial"}
        self.seed.update(expectedManifestRevision=version["revision"], expectedIndexHash=version["indexHash"],
                         cellChangeLogs=[{"action": "store", "pos": "1-1", "boxId": "b"}])
        for filename in [fa.BOXES_INDEX_FILE, fa.MANIFEST_FILE, "logs/cell_change_tail.json"]:
            def fail(path, payload):
                if path == filename:
                    return {"ok": False, "message": "simulated storage failure"}
                return write(path, payload)

            with self.subTest(filename=filename), patch.object(storage, "write_json", fail):
                self.assertEqual(self.api("state/save", self.seed, 502)["reason"], "storage_error")
                self.assertEqual(self.api("state/version"), version)
                self.assertEqual(self.vials(), {})
                self.assertEqual(self.api("logs")["cellChangeLogs"], [])
        self.api("state/save", self.seed)
        self.assertEqual(self.vials()["1-1"]["name"], "trial")
        self.assertEqual(self.api("state/save", self.seed, 409)["reason"], "revision_mismatch")

    def test_web_save_clear_and_conflict(self):
        from playwright.sync_api import sync_playwright
        pw = sync_playwright().start()
        self.addCleanup(pw.stop)
        browser = pw.chromium.launch(channel=os.environ.get("FREEZER_TEST_BROWSER", "chrome"))
        self.addCleanup(browser.close)
        page = browser.new_page(service_workers="block")
        page.set_default_timeout(8000)
        errors, requests = [], []
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.on("request", lambda req: requests.append(req.url))

        def asset(route):
            # This checkout keeps some shared static assets only in the packaged client.
            path = route.request.url.split(self.base + "/")[1].split("?")[0]
            file = DEPLOY / "windows/dist/freezer-webview2/_internal" / path
            if file.is_file():
                route.fulfill(path=file)
            else:
                route.continue_()

        for subdir in ["i18n", "pwa"]:
            page.route(self.base + "/" + subdir + "/*", asset)
        page.goto(self.base + "/freezer-web.html")
        page.fill("#server-login-username", "u")
        page.fill("#server-login-password", "p")
        page.click("#btn-server-login")
        page.wait_for_function("serverConnectionState === 'ok' && !!db.boxes.b && !!serverAppliedVersion")
        page.wait_for_function("document.getElementById('server-login-modal-mask').classList.contains('hidden')")
        page.evaluate("""() => {
          openBoxInGrid('b', {syncFolder:true});
          window.notices = [];
          const toast = showToast;
          showToast = (...args) => { notices.push(args[0]); toast(...args); };
        }""")

        def edit(name, positions=("1-1",), wait=True):
            page.evaluate("""([name,positions]) => {
              selectedPositions = new Set(positions);
              updatePanel();
              if (name) {
                document.getElementById('cell-name').value = name;
                saveBatch();
              } else {
                openClearConfirmModal();
                submitClearBatchModal();
                if (notices.at(-1) === t('doneClear')) throw Error('premature clear success');
              }
            }""", [name, positions])
            if wait:
                page.wait_for_function("serverPendingSaveCount === 0 && !serverSaveInFlight")

        edit("first")
        self.assertEqual(self.vials()["1-1"]["name"], "first")
        edit("second")
        self.assertEqual(self.vials()["1-1"]["name"], "second")
        edit(None)
        self.assertEqual(self.vials(), {})
        self.assertTrue(page.evaluate("notices.includes(t('doneClear'))"))
        self.assertFalse(any("/api/changes?" in u for u in requests))
        self.assertEqual([r["action"] for r in self.api("logs")["cellChangeLogs"]], ["take", "store", "store"])

        # Hold an actual old bootstrap until the new write has completed.
        page.evaluate("stopServerRemoteRefreshWatcher()")
        probe = self.api("state/version")
        probe["revision"] += 1
        page.route("**/api/state/version", lambda route: route.fulfill(json=probe), times=1)
        snapshots = []
        page.route("**/api/bootstrap", lambda route: snapshots.append((route, route.fetch())), times=1)
        with page.expect_request("**/api/bootstrap"):
            page.evaluate("() => { window.poll = checkServerRemoteChanges('test'); }")
        edit("batch", ["1-1", "1-2"])
        self.assertFalse(page.evaluate("serverUnsynced"))
        route, previous = snapshots.pop()
        route.fulfill(response=previous)
        page.evaluate("window.poll")
        self.assertEqual(page.evaluate("Object.keys(db.boxes.b.vials).length"), 2)
        self.assertEqual(len(self.vials()), 2)
        edit(None, ["1-1", "1-2"])
        self.assertEqual(self.vials(), {})

        # Box metadata comes from login and each subsequent receipt.
        self.assertNotIn(self.base + "/api/state/save", requests)
        self.assertIn(self.base + "/api/cells/save-box", requests)
        edit("single")
        self.assertEqual(self.vials()["1-1"]["name"], "single")
        edit(None)
        self.assertEqual(self.vials(), {})
        for endpoint in ("commit", "clear"):
            self.assertIn(self.base + "/api/cells/" + endpoint, requests)

        edit("mixed", ["1-1", "1-2"])
        self.assertEqual(page.evaluate("sampleBoxMeta.get('b').contentHash"), self.api("boxes/b")["boxMeta"]["contentHash"])
        edit(None, ["1-1", "1-2"])

        # Hold B's response until C and D have also been submitted.
        held = []
        sent = []
        def delay_first(route):
            sent.append(route.request.post_data_json)
            if len(sent) == 1:
                held.append(route)
            else:
                route.continue_()
        page.route("**/api/cells/commit", delay_first)
        for name in ("B", "C", "D"):
            edit(name, wait=False)
        self.assertEqual(page.evaluate("sampleQueue.length"), 3)
        route = held.pop()
        route.fulfill(response=route.fetch())
        page.wait_for_function("serverPendingSaveCount === 0")
        page.unroute("**/api/cells/commit", delay_first)
        self.assertEqual([b["record"]["name"] for b in sent], ["B", "C", "D"])
        self.assertEqual(len({b["operationId"] for b in sent}), 3)
        self.assertEqual(self.vials()["1-1"]["name"], "D")
        logs = self.api("logs")["cellChangeLogs"]
        self.assertEqual([row["after"]["name"] for row in logs[:3]], ["D", "C", "B"])

        # The server committed, but the client never got the POST response.
        def drop_reply(route):
            self.assertEqual(route.fetch().status, 200)
            route.abort()
        page.route("**/api/cells/clear", drop_reply, times=1)
        previous_revision = self.api("state/version")["revision"]
        edit(None)
        self.assertEqual(self.vials(), {})
        self.assertEqual(self.api("state/version")["revision"], previous_revision + 1)
        self.assertEqual(len(self.api("logs")["cellChangeLogs"]), len(logs) + 1)
        self.assertTrue(any("state/version?operationId=" in url for url in requests))
        self.assertTrue(page.evaluate("!serverUnsynced && !sampleQueue.length"))

        # Lost before reaching storage. Reconnect retries the same queued job.
        page.route("**/api/cells/commit", lambda route: route.abort(), times=2)
        edit("reconnect")
        self.assertTrue(page.evaluate("serverUnsynced && sampleQueue.length === 1"))
        self.assertEqual(self.vials(), {})
        page.evaluate("handleServerOnlineRefresh()")
        self.assertEqual(self.vials()["1-1"]["name"], "reconnect")
        self.assertTrue(page.evaluate("!serverUnsynced && !sampleQueue.length"))

        edit("before")
        page.route("**/api/cells/clear", lambda route: route.fulfill(status=200, body="<html>proxy</html>"), times=2)
        page.evaluate("notices.length = 0")
        edit(None)
        self.assertTrue(page.evaluate("serverUnsynced && !notices.includes(t('doneClear'))"))
        self.assertEqual(self.vials()["1-1"]["name"], "before")
        page.evaluate("retryServerConnection()")
        self.assertEqual(self.vials(), {})

        # A structural save replaces the index. Verify that the next sample
        # still uses the new shard revision and keeps its immutable payload.
        self.assertTrue(page.evaluate("serverSaveState().then(r => r.ok)"))
        checkpoint = len(requests)
        edit("after-full-save")
        self.assertEqual(self.vials()["1-1"]["name"], "after-full-save")
        self.assertIn(self.base + "/api/cells/commit", requests[checkpoint:])
        self.assertNotIn(self.base + "/api/state/save", requests[checkpoint:])

        # An external commit after the last poll must survive a stale local edit.
        page.evaluate("stopServerRemoteRefreshWatcher()")
        self.seed["boxes"]["b"]["vials"]["1-1"] = {"type": "cell", "name": "remote"}
        self.api("state/save", self.seed)
        audit = self.api("logs")["cellChangeLogs"]
        edit("local")
        page.evaluate("checkServerRemoteChanges('test')")
        self.assertTrue(page.evaluate("serverUnsynced && db.boxes.b.vials['1-1'].name === 'local'"))
        self.assertEqual(self.vials()["1-1"]["name"], "remote")
        self.assertEqual(self.api("logs")["cellChangeLogs"], audit)
        self.assertEqual(errors, [])


if __name__ == "__main__":
    unittest.main()
