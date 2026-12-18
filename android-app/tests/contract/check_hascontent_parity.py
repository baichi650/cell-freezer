"""Differential check: mirror Kotlin ``VialFields.hasContent`` against the server.

Run it after changing either side of the emptiness rule::

    python android-app/tests/contract/check_hascontent_parity.py

Exit 0 means the client's store-vs-clear decision matches deploy-package on every
(type, field) combination tested. It is a plain script, not a pytest case, because
it commits ~108 cells and would slow the main contract suite down.

For a matrix of (type, field) records, ask the real deploy-package server whether
the cell survives a commit (= has content) and compare with the client rule that
`VialFields.hasContent` implements. Any mismatch is a client/server divergence on
the store-vs-clear decision.
"""
import sys

sys.path.insert(0, r"android-app/tests/contract")
from test_server_contract import Server, _call, _json  # noqa: E402

ANTIBODY_KEYS = {
    "antibodyManufacturer", "antibodyCatalogNumber", "antibodySpecies",
}
PLASMID_KEYS = {"endotoxinFree", "concentration"}
ATTACHMENT_TYPES = {"plasmid", "antibody"}

CANONICAL = {
    "antibodyManufacturer": [
        "antibodyManufacturer", "manufacturer", "company", "companyName",
    ],
    "antibodyCatalogNumber": [
        "antibodyCatalogNumber", "catalogNumber", "catalogNo", "catNo", "sku",
    ],
    "antibodySpecies": [
        "antibodySpecies", "species", "antibodySource", "source",
        "antibodyStorageTemp", "storageTemp",
    ],
}
PLAIN = [
    "name", "p", "date", "sequence", "endotoxinFree", "concentration",
    "plasmidName", "strainName", "remark",
]


def not_applicable(type_name):
    if type_name == "plasmid":
        return set(ANTIBODY_KEYS)
    if type_name == "antibody":
        return set(PLASMID_KEYS)
    return set(PLASMID_KEYS) | set(ANTIBODY_KEYS)


def client_has_content(record):
    """Mirror of Kotlin VialFields.hasContent."""
    type_name = str(record.get("type") or "cell").strip().lower() or "cell"
    dropped = not_applicable(type_name)
    for target, aliases in CANONICAL.items():
        if target in dropped:
            continue
        if any(str(record.get(k) or "").strip() for k in aliases):
            return True
    for key in PLAIN:
        if key in dropped:
            continue
        if str(record.get(key) or "").strip():
            return True
    if type_name not in ATTACHMENT_TYPES:
        return False
    return bool(record.get("attachments"))


FIELDS = [
    "name", "p", "date", "sequence", "concentration", "endotoxinFree",
    "plasmidName", "strainName", "remark", "manufacturer", "catalogNumber",
    "company", "sku", "species", "source", "host", "clonality", "application",
]
TYPES = ["cell", "virus", "primer", "plasmid", "bacteria", "antibody"]

mismatches = []
checked = 0
with Server() as srv:
    alice = srv.seed()
    index = 0
    for type_name in TYPES:
        for field in FIELDS:
            index += 1
            pos = f"{index // 12 + 1}-{index % 12 + 1}"
            record = {"type": type_name, field: "V"}
            expected_client = client_has_content(record)

            rev, h = srv.box_meta("box_pub", alice)
            _call(
                f"{srv.base}/api/cells/clear", alice,
                {
                    "boxId": "box_pub", "pos": pos,
                    "expectedBoxRev": rev, "expectedContentHash": h,
                    "includeFullBox": False,
                },
            )
            rev, h = srv.box_meta("box_pub", alice)
            _call(
                f"{srv.base}/api/cells/commit", alice,
                {
                    "boxId": "box_pub", "pos": pos,
                    "expectedBoxRev": rev, "expectedContentHash": h,
                    "includeFullBox": False, "record": record,
                },
            )
            _, detail, _ = _call(f"{srv.base}/api/boxes/box_pub", alice)
            server_kept = _json(detail)["box"]["vials"].get(pos) is not None

            checked += 1
            if server_kept != expected_client:
                mismatches.append((type_name, field, expected_client, server_kept))

print(f"checked {checked} (type, field) combinations")
if mismatches:
    print(f"MISMATCHES: {len(mismatches)}")
    for t, f, client, server in mismatches:
        print(f"  type={t:9} field={f:22} client={client} server={server}")
    sys.exit(1)
print("OK: client hasContent matches the server on every combination")
