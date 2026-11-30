#!/usr/bin/env python3
"""Install ART in an Android emulator and prove that real HTTPS returns 204 through Android VPN/TUN."""
from __future__ import annotations

import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "com.artvpn.app"
ACTIVITY = "com.artvpn.app/io.nekohasekai.sfa.compose.MainActivity"
STATUS_TEXT = "Подключено · интернет проверен"
CONNECT_DESC = "Connect VPN"
VPN_DIALOG_BUTTONS = {"OK", "Allow", "Start", "Разрешить", "ОК"}


def adb(*args: str, timeout: int = 30, check: bool = True) -> str:
    result = subprocess.run(
        ["adb", *args],
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        timeout=timeout,
    )
    if check and result.returncode:
        raise RuntimeError(f"adb {' '.join(args)} failed:\n{result.stdout[-5000:]}")
    return result.stdout


def ui_tree() -> ET.Element | None:
    adb("shell", "uiautomator", "dump", "/sdcard/art-window.xml", timeout=15, check=False)
    raw = adb("exec-out", "cat", "/sdcard/art-window.xml", timeout=10, check=False)
    try:
        return ET.fromstring(raw)
    except ET.ParseError:
        return None


def bounds_center(value: str) -> tuple[int, int] | None:
    try:
        left_top, right_bottom = value.strip("[]").split("][")
        left, top = (int(x) for x in left_top.split(","))
        right, bottom = (int(x) for x in right_bottom.split(","))
        return (left + right) // 2, (top + bottom) // 2
    except (ValueError, TypeError):
        return None


def tap_node(root: ET.Element, predicate) -> bool:
    for node in root.iter():
        if predicate(node.attrib):
            center = bounds_center(node.attrib.get("bounds", ""))
            if center is None:
                continue
            adb("shell", "input", "tap", str(center[0]), str(center[1]))
            return True
    return False


def wait_for(predicate, timeout: float, description: str) -> ET.Element:
    deadline = time.monotonic() + timeout
    last_root = None
    while time.monotonic() < deadline:
        last_root = ui_tree()
        if last_root is not None and predicate(last_root):
            return last_root
        # The Google Pixel system image can show an unrelated launcher ANR
        # under load. Choose "Wait" and keep observing; an ART VPN ANR is not
        # ignored and will still fail the test.
        if last_root is not None and contains_text(last_root, "Pixel Launcher isn't responding"):
            if tap_node(
                last_root,
                lambda a: a.get("text", "").strip().lower() == "wait"
                and a.get("clickable") == "true",
            ):
                time.sleep(2)
                continue
        time.sleep(1)
    last_ui = ET.tostring(last_root, encoding="unicode") if last_root is not None else "unavailable"
    raise TimeoutError(f"Timed out waiting for {description}; last UI: {last_ui}")


def contains_text(root: ET.Element, text: str) -> bool:
    return any(text in n.attrib.get("text", "") or text in n.attrib.get("content-desc", "") for n in root.iter())


def accept_vpn_consent() -> bool:
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        root = ui_tree()
        if root is None:
            time.sleep(1)
            continue
        if tap_node(root, lambda a: a.get("resource-id") == "android:id/button1" and a.get("clickable") == "true"):
            return True
        if tap_node(root, lambda a: a.get("text", "") in VPN_DIALOG_BUTTONS and a.get("clickable") == "true"):
            return True
        time.sleep(1)
    return False


def main() -> int:
    apk = Path(sys.argv[1]).resolve()
    if not apk.is_file():
        raise FileNotFoundError(apk)

    adb("wait-for-device", timeout=120)
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        if adb("shell", "getprop", "sys.boot_completed").strip() == "1":
            break
        time.sleep(2)
    else:
        raise TimeoutError("Android emulator did not finish booting")

    adb("logcat", "-c", check=False)
    capture_path = Path("/tmp/art-vpn-android-logcat.txt")
    capture_file = capture_path.open("w", encoding="utf-8")
    capture_process = subprocess.Popen(
        ["adb", "logcat", "-v", "time", "-s", "ART-BOOT:V", "ART-AUTO:V", "ART-VPN:V", "Application:V", "BoxService:V", "VPNService:V", "sing-box:V", "ART-TELEMETRY:V", "AndroidRuntime:E"],
        text=True,
        stdout=capture_file,
        stderr=subprocess.DEVNULL,
    )
    adb("install", "-r", str(apk), timeout=180)
    adb("shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS", check=False)
    adb("shell", "am", "force-stop", PACKAGE)
    app_started_at = time.monotonic()
    adb("shell", "am", "start", "-n", ACTIVITY, timeout=30)

    # Analytics is strictly opt-in; decline the prompt in CI so the test never
    # transmits diagnostics from the emulator.
    consent_deadline = time.monotonic() + 20
    while time.monotonic() < consent_deadline:
        consent_root = ui_tree()
        if consent_root is not None and contains_text(consent_root, "Анонимная диагностика ART VPN"):
            if not tap_node(consent_root, lambda a: a.get("text") == "Не отправлять" and a.get("clickable") == "true"):
                raise RuntimeError("Telemetry consent prompt appeared but could not be declined in CI")
            print("PASS: optional telemetry consent can be declined; CI sends no diagnostics", flush=True)
            time.sleep(1)
            break
        if consent_root is not None and contains_text(consent_root, "Connect VPN"):
            break
        time.sleep(1)

    def has_action(root: ET.Element, description: str) -> bool:
        # Compose can expose the accessible label on a child node while the
        # clickable/enabled state belongs to its parent. Require an enabled
        # clickable ancestor to avoid treating the disabled preparation button
        # as an available Connect action.
        for parent in root.iter():
            if parent.attrib.get("clickable") != "true" or parent.attrib.get("enabled") != "true":
                continue
            if any(child.attrib.get("content-desc") == description for child in parent.iter()):
                return True
        return False

    # First launch may need one explicit recovery search after network setup.
    # Exercise that built-in path automatically instead of timing out while
    # waiting only for the Connect label.
    connected_action = False
    connect_tapped_at = None
    for attempt in range(3):
        root = wait_for(
            lambda r: has_action(r, CONNECT_DESC) or has_action(r, "Retry server search"),
            210,
            "ART Auto profile: Connect or Retry server search action",
        )
        # Prefer the explicit retry action when it is available. A disabled
        # Connect label can remain visible while profile preparation is running.
        if has_action(root, "Retry server search"):
            print(f"ART Auto profile not ready; triggering in-app retry {attempt + 1}/3", flush=True)
            if not tap_node(root, lambda a: a.get("content-desc") == "Retry server search"):
                raise RuntimeError("Could not tap the accessible Retry server search action")
            continue
        if has_action(root, CONNECT_DESC) and tap_node(root, lambda a: a.get("content-desc") == CONNECT_DESC):
            connect_tapped_at = time.monotonic()
            connected_action = True
            break
        raise RuntimeError("Connect action was visible but could not be activated")

    if not connected_action or connect_tapped_at is None:
        raise RuntimeError("ART Auto did not prepare a connectable profile after three automatic search attempts")

    profile_ready_seconds = connect_tapped_at - app_started_at
    print(f"ART Auto profile preparation: {profile_ready_seconds:.1f}s", flush=True)
    if profile_ready_seconds > 20:
        raise TimeoutError(f"ART Auto profile preparation took {profile_ready_seconds:.1f}s; target is 20s or less")

    accept_vpn_consent()

    # A running VPN service is not enough: wait for verified HTTPS. If the
    # product surfaces its recovery action, exercise it instead of failing
    # while the user would still have a supported retry path.
    connected_deadline = connect_tapped_at + 35
    last_root = None
    while time.monotonic() < connected_deadline:
        last_root = ui_tree()
        if last_root is not None and contains_text(last_root, STATUS_TEXT):
            break
        if last_root is not None and has_action(last_root, "Retry server search"):
            print("Tunnel still has no verified HTTPS route; exercising in-app server recovery", flush=True)
            if not tap_node(last_root, lambda a: a.get("content-desc") == "Retry server search"):
                raise RuntimeError("Could not activate ART's server recovery action")
            time.sleep(2)
            continue
        time.sleep(1)
    else:
        last_ui = ET.tostring(last_root, encoding="unicode") if last_root is not None else "unavailable"
        raise TimeoutError(f"Timed out waiting for verified HTTPS through Android VPN/TUN; last UI: {last_ui}")

    connect_elapsed_seconds = time.monotonic() - connect_tapped_at
    print(f"PASS: verified HTTPS connection established in {connect_elapsed_seconds:.1f}s", flush=True)

    # The home screen must expose the actual selected urltest outbound,
    # not just the profile name or a guessed country.
    server_root = wait_for(
        lambda root: contains_text(root, "Сервер:")
        and not contains_text(root, "Определяем сервер…"),
        20,
        "actual selected VLESS server label on the home screen",
    )
    server_label = next(
        (
            node.attrib.get("text", "")
            for node in server_root.iter()
            if "Сервер:" in node.attrib.get("text", "")
        ),
        "unknown",
    )
    print(f"PASS: ART home screen displays the live selected server: {server_label}")

    # The previous smoke test stopped as soon as the UI briefly showed
    # Connected. Keep the tunnel under observation across multiple URLTest
    # intervals so short-lived false positives and service restarts fail CI.
    stability_seconds = 60
    stable_server_labels: set[str] = set()
    for elapsed in range(0, stability_seconds, 2):
        root = ui_tree()
        if root is None or not contains_text(root, STATUS_TEXT):
            last_ui = ET.tostring(root, encoding="unicode") if root is not None else "unavailable"
            raise RuntimeError(
                f"VPN lost verified HTTPS during {stability_seconds}s stability check at {elapsed}s; UI={last_ui}"
            )
        if not contains_text(root, "Сервер:") or contains_text(root, "Определяем сервер…"):
            last_ui = ET.tostring(root, encoding="unicode")
            raise RuntimeError(
                f"Live server label disappeared during stability check at {elapsed}s; UI={last_ui}"
            )
        label = next(
            (
                node.attrib.get("text", "")
                for node in root.iter()
                if "Сервер:" in node.attrib.get("text", "")
            ),
            "unknown",
        )
        stable_server_labels.add(label)
        if elapsed % 10 == 0:
            print(f"VPN stability {elapsed}/{stability_seconds}s: {label}", flush=True)
        time.sleep(2)

    connectivity = adb("shell", "dumpsys", "connectivity", timeout=30, check=False)
    # Android assigns the VpnService interface dynamically (tun0, tun1, ...).
    # Read its actual name from Permission Monitor, then require both UID
    # filtering and a policy-routing default route through that same interface.
    # This proves the OS route is attached to the VPN, not merely that a VPN
    # service or an unrelated TUN interface exists.
    interface_match = re.search(r"(?m)^\s*Interface:\s*(tun\d+)\s*$", connectivity)
    tun_interface = interface_match.group(1) if interface_match else None
    route_dump = adb("shell", "ip", "route", "show", "table", "all", timeout=15, check=False)
    tun_default_route_active = bool(
        tun_interface
        and re.search(
            rf"(?m)^\s*default dev {re.escape(tun_interface)}\s+table\s+\d+\b",
            route_dump,
        )
    )
    vpn_interface_active = (
        tun_interface is not None
        and "UIDs:" in connectivity
        and tun_default_route_active
    )
    if not vpn_interface_active:
        raise RuntimeError(
            "App displayed verified HTTPS, but Android's active TUN interface, UID filtering, "
            f"and matching policy route were not all found (interface={tun_interface!r})"
        )

    capture_process.terminate()
    capture_process.wait(timeout=10)
    capture_file.flush()
    capture_file.close()
    diagnostic_path = Path(__file__).resolve().parents[1] / "art-android-logcat.txt"
    diagnostic_path.write_text(capture_path.read_text(encoding="utf-8"), encoding="utf-8")
    print("PASS: ART VPN installed and launched on Android API 35")
    print(f"PASS: Android VPNService active interface {tun_interface}, UID filtering and policy route are active")
    print("PASS: ART's in-process HTTPS verifier received HTTP 204 through the tunnel")
    print(f"PASS: VPN stayed connected with a live server label for {stability_seconds}s")
    print(f"PASS: selected server labels observed during stability check: {sorted(stable_server_labels)}")
    print(f"Saved Android diagnostics: {diagnostic_path}")
    print("PASS: connection requires both app-level HTTPS and Android VPN evidence")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as error:
        print(f"ANDROID VPN TEST FAILED: {error}", file=sys.stderr)
        try:
            capture_process.terminate()
            capture_process.wait(timeout=10)
            capture_file.close()
        except (NameError, Exception):
            pass
        try:
            # Preserve the complete filtered live logcat in the workflow workspace.
            # The Actions job uploads this even when the VPN/TUN assertion fails.
            captured = Path("/tmp/art-vpn-android-logcat.txt").read_text(encoding="utf-8")
            diagnostic_path = Path(__file__).resolve().parents[1] / "art-android-logcat.txt"
            diagnostic_path.write_text(captured, encoding="utf-8")
            print(f"Saved complete ART Android diagnostics: {diagnostic_path}", file=sys.stderr)
            relevant = [
                line for line in captured.splitlines()
                if any(token in line.lower() for token in (
                    "art urltest", "urltest", "outbound ", "available:", "unavailable:",
                    "poststart", "tcp is not supported", "sing-box started",
                    "art-vpn", "art-auto"
                ))
            ]
            print("--- ART URLTest and routing diagnostics (last 500 matching lines) ---", file=sys.stderr)
            print("\\n".join(relevant[-500:]), file=sys.stderr)
        except Exception as capture_error:
            print(f"ART log capture unavailable: {capture_error}", file=sys.stderr)
        for label, args in (
            ("ART process", ("shell", "pidof", PACKAGE)),
            ("Foreground activity", ("shell", "dumpsys", "activity", "activities")),
            ("Window focus", ("shell", "dumpsys", "window", "windows")),
        ):
            try:
                print(f"--- {label} ---", file=sys.stderr)
                print(adb(*args, timeout=30, check=False)[-6000:], file=sys.stderr)
            except Exception as diagnostic_error:
                print(f"{label} unavailable: {diagnostic_error}", file=sys.stderr)
        try:
            print("--- ART bootstrap and profile logcat ---", file=sys.stderr)
            print(
                adb(
                    "logcat", "-d", "-v", "time",
                    "-s", "ART-BOOT:V", "ART-AUTO:V", "Application:V",
                    "BoxService:V", "ART-VPN:V", "VPNService:V", "AndroidRuntime:E",
                    timeout=30, check=False
                )[-30000:],
                file=sys.stderr,
            )
            print("--- network diagnostics ---", file=sys.stderr)
            print(adb("shell", "dumpsys", "connectivity", timeout=30, check=False)[-10000:], file=sys.stderr)
            print(adb("shell", "ip", "route", "show", "table", "all", timeout=15, check=False)[-5000:], file=sys.stderr)
            print("--- recent logcat ---", file=sys.stderr)
            print(adb("logcat", "-d", "-t", "500", "-v", "time", timeout=30, check=False)[-12000:], file=sys.stderr)
        except Exception:
            pass
        raise
