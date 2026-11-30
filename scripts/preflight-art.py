#!/usr/bin/env python3
"""Fast source-level gate for ART VPN before any expensive Android build."""
from pathlib import Path
import py_compile
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]

def require(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit(f"PRE-FLIGHT FAILED: {message}")

home = (ROOT / "upstream-overlay/ArtHomeScreen.kt").read_text(encoding="utf-8")
updater = (ROOT / "upstream-overlay/ArtReleaseUpdater.kt").read_text(encoding="utf-8")
manager = (ROOT / "upstream-overlay/ArtAutoProfileManager.kt").read_text(encoding="utf-8")
worker_path = ROOT / "upstream-overlay/ArtAutoProfileWorker.kt"
old_release_worker = ROOT / "upstream-overlay/ArtReleaseCheckWorker.kt"
build_script = (ROOT / "scripts/build-official-art.sh").read_text(encoding="utf-8")
engine_script = (ROOT / "scripts/build-libbox-art.sh").read_text(encoding="utf-8")
workflow = (ROOT / ".github/workflows/android.yml").read_text(encoding="utf-8")

# UI: the manual check button must compile and be the only in-app update check.
require(home.count("import androidx.compose.foundation.layout.padding") == 1,
        "Compose padding import is missing or duplicated")
require(home.count("// Small manual update check in the top-right corner.") == 1,
        "Manual update button marker is missing or duplicated")
button = home.split("// Small manual update check in the top-right corner.", 1)[1]
button = button.split("availableUpdate?.let", 1)[0]
require(".clickable(enabled = !updateCheckInProgress)" in button,
        "Manual update button is not wired to click handling")
require("ArtReleaseUpdater.findAvailableUpdate(context)" in button,
        "Manual update button does not call the release checker")
require(home.count("ArtReleaseUpdater.findAvailableUpdate(context)") == 1,
        "Found a second automatic or duplicate APK update check")
require("ArtReleaseUpdater.notifyIfAvailable(" not in home,
        "Home screen still invokes background update notifications")

# APK update polling: remove the old worker and cancel already-enqueued work.
require(not old_release_worker.exists(),
        "Obsolete ArtReleaseCheckWorker source still exists")
require("ArtReleaseCheckWorker" not in build_script,
        "Build script still copies/schedules the obsolete release worker")
require('cancelUniqueWork("art-release-check")' in build_script,
        "Existing scheduled APK update work is not cancelled on upgrade")
require("PeriodicWorkRequestBuilder" not in updater and "WorkManager" not in updater,
        "Release updater implementation unexpectedly schedules background work")

# Server-list refresh is intentionally separate and must remain enabled.
require(worker_path.is_file(), "Server-list refresh worker is missing")
require('(dest / "ArtAutoProfileWorker.kt").write_bytes' in build_script,
        "Build script no longer packages the server-list worker")
require(re.search(
    r'PeriodicWorkRequestBuilder<\s*io\.nekohasekai\.sfa\.artvpn\.ArtAutoProfileWorker\s*>'
    r'\(1,\s*java\.util\.concurrent\.TimeUnit\.HOURS\)', build_script),
    "Hourly server-list refresh is missing")
require('enqueueUniquePeriodicWork(\n                        "art-auto-profile-refresh"' in build_script,
        "Unique server-list refresh schedule is missing")
require("APP_OPEN_REFRESH_INTERVAL_MS = 10L * 60 * 1000" in manager,
        "App-open server-list refresh throttling is missing")
require("REFRESH_INTERVAL = 60L * 60 * 1000" in manager,
        "Server profile refresh interval is missing")
require("Schedule automatic server-list refresh hourly" in build_script,
        "Server-list refresh documentation does not match the one-hour schedule")

# Telemetry: only consented, allow-listed, pseudonymous diagnostics are shipped.
test_script = (ROOT / "scripts/test-android-vpn.py").read_text(encoding="utf-8")
telemetry = (ROOT / "upstream-overlay/ArtTelemetry.kt").read_text(encoding="utf-8")
require("ART_TELEMETRY_ENDPOINT" in build_script and "ART_SUPABASE_ANON_KEY" in build_script,
        "Build script does not inject the telemetry endpoint and public key")
require('(dest / "ArtTelemetry.kt").write_bytes' in build_script,
        "Telemetry helper is not packaged into the official Android client")
require("ART_TELEMETRY_ENDPOINT" in workflow and "ART_SUPABASE_ANON_KEY" in workflow,
        "Android workflow does not pass optional telemetry settings")
require("fun report(" in telemetry and "getConsent(" in telemetry and "setConsent(" in telemetry,
        "Telemetry helper is missing consent gating or event reporting")
require("android_id" not in telemetry.lower() and "build.model" not in telemetry.lower(),
        "Telemetry must not collect persistent hardware identifiers or device model")
require("ArtTelemetry.report" in home and "Диагностика" in home,
        "Home screen does not expose optional diagnostics consent/settings")
require((ROOT / "admin/index.html").is_file() and (ROOT / "admin/app.js").is_file(),
        "Admin dashboard frontend is missing")
require((ROOT / "supabase/functions/art-telemetry/index.ts").is_file(),
        "Telemetry ingestion function is missing")
require((ROOT / "supabase/migrations/202611300001_art_telemetry.sql").is_file(),
        "Telemetry database migration is missing")
sql = (ROOT / "supabase/migrations/202611300001_art_telemetry.sql").read_text(encoding="utf-8")
require("is_art_admin" in sql and "enable row level security" in sql.lower(),
        "Admin-only row-level security is missing")
require("Не отправлять" in test_script and "Анонимная диагностика ART VPN" in test_script,
        "Android emulator test does not explicitly decline telemetry consent")

# Update download must remain constrained to official HTTPS releases and verified APKs.
require('RELEASES_API = "https://api.github.com/repos/graf1tyy/art_whitewpn/releases' in updater,
        "Release lookup endpoint changed unexpectedly")
require('asset.optString("name") != "ART-VPN-arm64.apk"' in updater,
        "Updater does not select the official arm64 APK asset")
require('parsedUrl.protocol != "https"' in updater and 'parsedUrl.host != "github.com"' in updater,
        "Updater no longer restricts downloads to HTTPS GitHub releases")
require("sha256Pattern" in updater and 'MessageDigest.getInstance("SHA-256")' in updater,
        "SHA-256 validation is missing")
require("require(actualDigest == release.sha256)" in updater,
        "Downloaded APK digest is not compared with the release digest")
require("require(signaturesMatch(installed, archive))" in updater,
        "Downloaded APK signing certificate is not compared with the installed app")

# Startup speed: no serial TCP sweep of every feed server; native URLTest remains authoritative.
require("prefilterTcpReachable" not in manager and "isTcpReachable" not in manager,
        "Serial TCP prefilter still delays the initial server pool")
require("tcpReachableLinks" not in manager,
        "A stale diagnostic reference to the removed TCP prefilter remains")
require("val selectedLinks = rotatedLinks.take(MAX_NODES)" in manager,
        "Fast rotating candidate selection is missing")
require('put("strategy", "prefer_ipv4")' in manager,
        "IPv4-preferred DNS strategy is missing")
require("private suspend fun verifyArtTunnel(): Boolean = withContext(Dispatchers.IO)" in home,
        "Tunnel verifier is not using the bounded fast path")
require("connection.connectTimeout = 3_500" in home and "connection.readTimeout = 3_500" in home,
        "Tunnel verifier request timeouts are not bounded")
require("coroutineScope" not in home.split("private suspend fun verifyArtTunnel()", 1)[1].split("/** Reads the live selection", 1)[0],
        "Tunnel verifier still waits for parallel blocking probes")
test_script = (ROOT / "scripts/test-android-vpn.py").read_text(encoding="utf-8")
require("profile_ready_seconds > 20" in test_script and "connect_tapped_at + 35" in test_script,
        "Android emulator latency guard is missing")
require("verified HTTPS connection established in" in test_script,
        "Android emulator does not report real connection latency")

# Build safety: tests and signer checks must precede publication.
require("go test -v -timeout 3m ./protocol/group ./common/urltest" in engine_script,
        "Native URLTest regression tests are missing")
require(re.search(r'EXPECTED_CERT\s*=\s*"d41e21980316fd9c563c7399c40e3bf02e5df56b1572162818b19805f6e5dd1c"', workflow),
        "Build 237 signing-certificate guard is missing")
signer_step = workflow.find("name: Verify APK keeps the Build 237 signing certificate")
android_test_step = workflow.find("name: Verify Android VPNService, TUN routing and HTTPS on emulator")
release_step = workflow.find("name: Publish ART VPN release")
require(-1 not in (signer_step, android_test_step, release_step) and signer_step < android_test_step < release_step,
        "Release publication is not ordered after signer and Android tunnel verification")

# Catch malformed shell/Python scripts before launching Gradle or gomobile.
for shell_script in (ROOT / "scripts/build-official-art.sh", ROOT / "scripts/build-libbox-art.sh"):
    subprocess.run(["bash", "-n", str(shell_script)], check=True)
for python_script in sorted((ROOT / "scripts").glob("*.py")):
    py_compile.compile(str(python_script), cfile=f"/tmp/{python_script.stem}.pyc", doraise=True)

print("PASS: ART manual update button, Compose imports and opt-in telemetry controls")
print("PASS: startup pool skips the serial TCP sweep and uses native VLESS/TLS/HTTPS validation")
print("PASS: IPv4-preferred DNS and bounded first-success tunnel verifier")
print("PASS: Android emulator enforces profile and verified-connection latency limits")
print("PASS: periodic APK update worker removed and prior scheduled APK check cancelled")
print("PASS: hourly server-list refresh remains enabled")
print("PASS: HTTPS, SHA-256, APK-signature checks and consent-gated telemetry source are present")
print("PASS: native regression tests, release signer and Android tunnel gates are ordered")
print("PASS: shell and Python scripts compile")
print("PRE-FLIGHT PASSED — safe to begin the Android build.")
