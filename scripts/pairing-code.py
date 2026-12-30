#!/usr/bin/env python3
"""Reads the six-digit Wireless-debugging pairing code off the emulator.

The Settings screens are driven with `adb` from the host, where adb can tap and dump reliably; from
inside an app's instrumentation process the same steps are flaky, and the screens are not what the
pairing test is about. The code is printed on stdout; every failure path prints the screen it was
looking at, so a CI log explains itself instead of needing another run to find out.

Strategies are tried in order, because the Settings layout differs between API levels: the
developer-options deep link, then Settings → System → Developer options, then a scroll of whichever
list is on screen.
"""
import re
import subprocess
import sys
import time

ADB = "adb"
DUMP = "/sdcard/pairing-ui.xml"


def sh(*args: str) -> str:
    result = subprocess.run([ADB, *args], capture_output=True, text=True)

    return result.stdout


def screen() -> str:
    sh("shell", "uiautomator", "dump", "--compressed", DUMP)

    return sh("shell", "cat", DUMP)


def texts(xml: str) -> list[str]:
    return [t for t in re.findall(r'text="([^"]+)"', xml) if t.strip()]


def show(step: str, xml: str) -> None:
    visible = texts(xml)
    print(f"[{step}] {len(visible)} texts: " + " | ".join(visible[:24]), file=sys.stderr)


def focused() -> str:
    out = sh("shell", "dumpsys", "window", "windows")
    match = re.search(r"mCurrentFocus=Window\{[^}]*\s([\w./]+)\}", out)

    return match.group(1) if match else "?"


def center(xml: str, fragment: str) -> tuple[int, int] | None:
    match = re.search(
        r'text="[^"]*' + re.escape(fragment) + r'[^"]*"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
        xml,
    )
    if match is None:
        return None
    x1, y1, x2, y2 = (int(match.group(i)) for i in range(1, 5))

    return (x1 + x2) // 2, (y1 + y2) // 2


def tap(xml: str, fragment: str) -> bool:
    point = center(xml, fragment)
    if point is None:
        return False
    sh("shell", "input", "tap", str(point[0]), str(point[1]))

    return True


def scroll(xml: str) -> None:
    # Prefer the list itself; the coordinates are a fallback for a screen without the id.
    match = re.search(
        r'resource-id="android:id/list"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml
    )
    if match:
        x1, y1, x2, y2 = (int(match.group(i)) for i in range(1, 5))
        x = (x1 + x2) // 2
        sh("shell", "input", "swipe", str(x), str(y2 - 80), str(x), str(y1 + 80), "300")
    else:
        sh("shell", "input", "swipe", "540", "1600", "540", "900", "300")


def open_developer_options() -> str:
    """Gets to the developer-options list, whatever this build calls the path to it."""
    sh("shell", "settings", "put", "global", "development_settings_enabled", "1")

    for attempt in (
        ["shell", "am", "start", "-a", "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"],
        [
            "shell",
            "am",
            "start",
            "-n",
            "com.android.settings/.Settings$DevelopmentSettingsDashboardActivity",
        ],
        ["shell", "am", "start", "-a", "android.settings.SETTINGS"],
    ):
        sh(*attempt)
        time.sleep(4)
        xml = screen()
        if "Wireless debugging" in xml or "Developer options" in xml:
            return xml
        # Settings → System → Developer options, when the deep link is not honoured.
        if "System" in texts(xml) and tap(xml, "System"):
            time.sleep(3)
            xml = screen()
            if tap(xml, "Developer options"):
                time.sleep(3)

                return screen()
        print(f"after {' '.join(attempt)}: focus={focused()}", file=sys.stderr)
        show("landing", xml)

    return screen()


def main() -> int:
    xml = open_developer_options()

    for _ in range(10):
        if "Wireless debugging" in xml:
            break
        scroll(xml)
        time.sleep(1)
        xml = screen()
    show("developer options", xml)
    if not tap(xml, "Wireless debugging"):
        print("developer options never showed 'Wireless debugging'", file=sys.stderr)

        return 2
    time.sleep(3)

    xml = screen()
    show("wireless debugging", xml)
    switch = re.search(
        r'resource-id="android:id/switch_widget"[^>]*checked="(\w+)"', xml
    ) or re.search(r'checked="(\w+)"[^>]*resource-id="android:id/switch_widget"', xml)
    if switch is not None and switch.group(1) == "false":
        widget = re.search(
            r'resource-id="android:id/switch_widget"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
            xml,
        )
        if widget is not None:
            x1, y1, x2, y2 = (int(widget.group(i)) for i in range(1, 5))
            sh("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
        time.sleep(4)
        show("after the switch", screen())

    for _ in range(6):
        xml = screen()
        if tap(xml, "Pair device with pairing code"):
            break
        scroll(xml)
        time.sleep(1)
    else:
        print("wireless debugging never offered 'Pair device with pairing code'", file=sys.stderr)

        return 3
    time.sleep(4)

    for _ in range(12):
        xml = screen()
        digits = re.findall(r'text="(\d{6})"', xml)
        if digits:
            print(digits[0])

            return 0
        time.sleep(1)
    show("pairing dialog", xml)
    print("the pairing dialog showed no six-digit code", file=sys.stderr)

    return 4


if __name__ == "__main__":
    sys.exit(main())
