#!/usr/bin/env python3
"""Fast source-level gate before the expensive Android build."""
from pathlib import Path
import py_compile
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]


def read(path: str) -> str:
    return (ROOT / path).read_text(encoding="utf-8")


def require(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit(f"PRE-FLIGHT FAILED: {message}")


build = read("scripts/build-official-art.sh")
workflow = read(".github/workflows/android.yml")
updater = read("upstream-overlay/ArtReleaseUpdater.kt")

for source in sorted((ROOT / "upstream-overlay").glob("*.kt")):
    require(f'(dest / "{source.name}").write_bytes' in build or f'upstream-overlay/{source.name}' in build,
            f"{source.name} is not copied into the Android build")

# Updates stay limited to verified official releases.
require('parsedUrl.host != "github.com"' in updater, "updater may download from a foreign host")
require("require(actualDigest == release.sha256)" in updater, "APK digest is not verified")
require("require(signaturesMatch(installed, archive))" in updater, "APK signer is not verified")

# A release is published only after the signer and the real tunnel were checked.
require(re.search(r'EXPECTED_CERT\s*=\s*"d41e21980316fd9c563c7399c40e3bf02e5df56b1572162818b19805f6e5dd1c"', workflow),
        "signing-certificate guard is missing")
steps = [workflow.find(name) for name in (
    "name: Verify APK keeps the Build 237 signing certificate",
    "name: Verify Android VPNService, TUN routing and HTTPS on emulator",
    "name: Publish ART VPN release",
)]
require(-1 not in steps and steps == sorted(steps), "release gates are out of order")

for script in (ROOT / "scripts").glob("*.sh"):
    subprocess.run(["bash", "-n", str(script)], check=True)
for script in (ROOT / "scripts").glob("*.py"):
    py_compile.compile(str(script), cfile=f"/tmp/{script.stem}.pyc", doraise=True)

subprocess.run(
    [
        sys.executable,
        "-m",
        "unittest",
        "discover",
        "-s",
        str(ROOT / "tests"),
        "-p",
        "test_*.py",
    ],
    cwd=ROOT,
    check=True,
)

print("PRE-FLIGHT PASSED")
