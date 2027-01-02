"""Bind the tested Windows installer to the exact source revision."""
import hashlib
import json
import os
import re
import subprocess
from pathlib import Path

gradle = Path("apps/spatial/app/build.gradle.kts").read_text(encoding="utf-8")
version, = re.findall(r'^\s*versionName\s*=\s*"(\d+\.\d+\.\d+)"\s*$', gradle, re.M)
tested = Path(os.environ["RUNNER_TEMP"], "windows-checks", "versions.txt")
if tested.read_text(encoding="utf-8-sig").splitlines() != [version, version]:
    raise SystemExit(f"PC and installed driver must both be {version}")
commit = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
if commit != os.environ["GITHUB_SHA"]:
    raise SystemExit("Checkout differs from the workflow commit")
build = Path("apps/desktop/build")
setup, = build.rglob("overlap-vr-setup-*-amd64.exe")
if setup.name != f"overlap-vr-setup-{version}-amd64.exe":
    raise SystemExit(f"Unexpected installer name: {setup.name}")
with setup.open("rb") as stream:
    digest = hashlib.file_digest(stream, "sha256").hexdigest()
record = dict(commit=commit, version=version, installer=setup.name, sha256=digest)
(build / "release.json").write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")
print(f"{setup.name} {commit} {digest}")
