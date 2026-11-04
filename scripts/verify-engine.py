"""Verify that the bundled engine still matches the pinned upstream files."""
import hashlib
import json
from pathlib import Path
import sys

root = Path(sys.argv[1])
pin = json.loads((root / "UPSTREAM.json").read_text())
assert pin["revision"] == "a2df74f1c44a7f9c0aafbf8541cf473002780946"
actual = {str(p.relative_to(root)) for p in root.rglob("*") if p.is_file()}
assert actual == set(pin["files"]) | {"UPSTREAM.json"}, "Unexpected upstream source files"
for name, expected in pin["files"].items():
    assert hashlib.sha256((root / name).read_bytes()).hexdigest() == expected, name
print("Pinned Vikey source verified: " + pin["revision"])
