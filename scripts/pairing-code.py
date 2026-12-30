#!/usr/bin/env python3
"""Reads the six-digit Wireless-debugging pairing code off the emulator.

The Settings screens are driven with `adb` from the host, where adb can tap and dump reliably;
from inside an app's instrumentation process the same steps are flaky and the screens are not what
is under test. Prints the code on stdout and exits non-zero when a step could not be reached, so a
CI failure names the step.
"""
import re
import subprocess
import sys
import time

ADB = "adb"


def sh(*args: str) -> str:
    return subprocess.run([ADB, *args], capture_output=True, text=True).stdout


def screen() -> str:
    sh("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    return sh("shell", "cat", "/sdcard/ui.xml")


def tap_text(fragment: str, xml: str | None = None) -> bool:
    xml = xml or screen()
    pattern = re.compile(
        r'text="[^"]*' + re.escape(fragment) + r'[^"]*"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    )
    match = pattern.search(xml)
    if not match:
        return False
    x = (int(match.group(1)) + int(match.group(3))) // 2
    y = (int(match.group(2)) + int(match.group(4))) // 2
    sh("shell", "input", "tap", str(x), str(y))

    return True


def main() -> int:
    # Scroll the developer-options list until Wireless debugging is on screen.
    for _ in range(8):
        xml = screen()
        if "Wireless debugging" in xml:
            break
        sh("shell", "input", "swipe", "540", "1600", "540", "900", "200")
        time.sleep(1)
    if not tap_text("Wireless debugging"):
        print("developer options never showed 'Wireless debugging'", file=sys.stderr)

        return 2
    time.sleep(3)

    # The switch is a widget with no text; turn it on if it is off.
    xml = screen()
    switch = re.search(r'resource-id="android:id/switch_widget"[^>]*checked="(\w+)"', xml)
    if switch is None:
        switch = re.search(r'checked="(\w+)"[^>]*resource-id="android:id/switch_widget"', xml)
    if switch is not None and switch.group(1) == "false":
        on = re.search(
            r'resource-id="android:id/switch_widget"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
            xml,
        )
        if on is None:
            on = re.search(
                r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*resource-id="android:id/switch_widget"',
                xml,
            )
        if on is not None:
            sh(
                "shell",
                "input",
                "tap",
                str((int(on.group(1)) + int(on.group(3))) // 2),
                str((int(on.group(2)) + int(on.group(4))) // 2),
            )
        time.sleep(3)

    if not tap_text("Pair device with pairing code"):
        print("wireless debugging never offered 'Pair device with pairing code'", file=sys.stderr)

        return 3
    time.sleep(4)

    # The dialog shows the code as its own six-digit run of text.
    for _ in range(10):
        digits = re.findall(r'text="(\d{6})"', screen())
        if digits:
            print(digits[0])

            return 0
        time.sleep(1)

    print("the pairing dialog showed no six-digit code", file=sys.stderr)

    return 4


if __name__ == "__main__":
    sys.exit(main())
