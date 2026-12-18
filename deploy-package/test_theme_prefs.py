#!/usr/bin/env python3
"""Unit tests for per-account theme persistence (no network).

Run inside the container: docker exec freezer python /app/test_theme_prefs.py
"""
import json
import pathlib
import tempfile

import freezer_app as fa

ok = 0
fail = 0


def check(name, cond, detail=""):
    global ok, fail
    if cond:
        ok += 1
        print("[PASS] %s%s" % (name, ("   " + str(detail)) if detail else ""))
    else:
        fail += 1
        print("[FAIL] %s%s" % (name, ("   " + str(detail)) if detail else ""))


print("=== 1. theme validation ===")
S = fa.UserPreferenceStore
check("accepts notion-light", S.normalize_theme("notion-light") == "notion-light")
check("accepts glass-dark", S.normalize_theme("glass-dark") == "glass-dark")
check("rejects unknown", S.normalize_theme("neon-pink") == "")
check("rejects empty", S.normalize_theme("") == "")
check("rejects None", S.normalize_theme(None) == "")
check("strips whitespace", S.normalize_theme("  glass-light  ") == "glass-light")
check("four themes only", sorted(S.THEMES) == ["glass-dark", "glass-light", "notion-dark", "notion-light"])

print("\n=== 2. persistence round-trip ===")
with tempfile.TemporaryDirectory() as td:
    p = pathlib.Path(td) / "user_preferences.json"
    store = S(p, recent_limit=10)

    # unset account defaults
    check("unset theme is empty", store.snapshot_for_user("alice").get("theme") == "")

    # set + read back
    r = store.set_theme("alice", "glass-dark")
    check("set_theme ok", r.get("ok") is True, r)
    check("set_theme echoes", r.get("theme") == "glass-dark")
    check("snapshot returns it", store.snapshot_for_user("alice").get("theme") == "glass-dark")

    # reload from disk = survives restart / new browser
    store2 = S(p, recent_limit=10)
    check("survives reload", store2.snapshot_for_user("alice").get("theme") == "glass-dark")

    # invalid value must not clobber
    r2 = store2.set_theme("alice", "neon-pink")
    check("invalid rejected", r2.get("ok") is False)
    check("invalid did not clobber", store2.snapshot_for_user("alice").get("theme") == "glass-dark")

    # unknown user rejected
    check("unknown user rejected", store.set_theme("", "notion-dark").get("ok") is False)

    # per-user isolation
    store.set_theme("bob", "notion-light")
    check("alice keeps her own theme", store.snapshot_for_user("alice").get("theme") == "glass-dark")
    check("bob has his own theme", store.snapshot_for_user("bob").get("theme") == "notion-light")

    # touching recent boxes must NOT wipe the theme
    store.touch_recent_box("alice", "box_x")
    check("recent-box update preserves theme",
          store.snapshot_for_user("alice").get("theme") == "glass-dark")

    # and the reverse: setting theme must preserve recent boxes
    store.touch_recent_box("alice", "box_y")
    store.set_theme("alice", "glass-light")
    snap = store.snapshot_for_user("alice")
    check("theme update preserves recent boxes", "box_y" in snap.get("recentBoxIds", []), snap.get("recentBoxIds"))
    check("latest theme applied", snap.get("theme") == "glass-light")

    # legacy file without a theme key must still load
    legacy = {"schema": "freezer-user-preferences-v1", "users": {"carol": {"recentBoxIds": ["b1"]}}}
    p.write_text(json.dumps(legacy), "utf-8")
    store3 = S(p, recent_limit=10)
    snap3 = store3.snapshot_for_user("carol")
    check("legacy file loads", snap3.get("recentBoxIds") == ["b1"], snap3)
    check("legacy file gives empty theme", snap3.get("theme") == "")

print("\n================ SUMMARY ================")
print("%d passed, %d failed" % (ok, fail))
raise SystemExit(1 if fail else 0)
