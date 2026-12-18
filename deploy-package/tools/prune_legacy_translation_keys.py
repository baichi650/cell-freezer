"""Drop catalog keys that only the removed "翻译文本" paste tool used.

The legacy tool shipped 17 keys (translateText, translationService, …) plus the
DOM bindings for its modal. Nothing references them now, so they are dead
weight in both catalogs.

This edits the file textually (line by line) instead of round-tripping through
json.dumps, so the surrounding formatting, key order and CRLF line endings of
messages.js are preserved exactly.

Usage: python deploy-package/tools/prune_legacy_translation_keys.py
"""

from __future__ import annotations

import io
import json
import re

PATH = "deploy-package/docker/i18n/messages.js"

DEAD_KEYS = {
    "translateText", "translationService", "translationApiKey", "translationSource",
    "translationTarget", "translationResult", "translationRun", "translationRunning",
    "translationEndpointInvalid", "translationTextRequired", "translationServiceUnavailable",
    "translationOnlyOnSubmit", "translationChinese", "translationEnglish", "translationCopy",
    "translationCopied", "translationCopyFailed",
}

DEAD_BINDING_IDS = {
    "text-translation-title", "text-translation-url", "text-translation-key",
    "text-translation-source", "text-translation-target", "text-translation-result",
    "text-translation-status", "text-translation-run",
}

KEY_LINE = re.compile(r'^(\s*)"([^"]+)":\s')


def main() -> int:
    with io.open(PATH, encoding="utf-8", newline="") as fh:
        lines = fh.read().splitlines(keepends=True)

    out: list[str] = []
    removed_keys = 0
    i = 0
    while i < len(lines):
        line = lines[i]
        newline = "\r\n" if line.endswith("\r\n") else "\n"
        body = line.rstrip("\r\n")
        match = KEY_LINE.match(body)
        if match and match.group(2) in DEAD_KEYS:
            # Single-line string entry (key: "value",). Skip it wholesale; a
            # multi-line entry is not expected for these simple labels.
            i += 1
            removed_keys += 1
            continue
        if match and match.group(2) in DEAD_BINDING_IDS:
            # Binding entry is a multi-line array: key, then "text", "key", ].
            i += 1
            depth = body.count("[") - body.count("]")
            while i < len(lines) and depth > 0:
                nxt = lines[i].rstrip("\r\n")
                depth += nxt.count("[") - nxt.count("]")
                i += 1
            # The array's closing line ends with "]," — allow the caller to keep
            # the trailing comma structure valid by trimming a dangling comma.
            if out and out[-1].rstrip("\r\n").endswith(","):
                stripped = out[-1].rstrip("\r\n")
                # previous entry already carries its comma; nothing to do
                _ = stripped
            continue
        out.append(line)
        i += 1

    text = "".join(out)
    # Remove a trailing comma before a closing brace if pruning emptied a tail.
    text = re.sub(r",(\r?\n\s*)\}", r"\1}", text)
    text = re.sub(r",(\r?\n\s*)\]", r"\1]", text)

    with io.open(PATH, "w", encoding="utf-8", newline="") as fh:
        fh.write(text)
    print("removed %d catalog key lines (%d unique keys)" % (removed_keys, len(DEAD_KEYS)))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
