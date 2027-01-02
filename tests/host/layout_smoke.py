"""Exercise only the isolated windowcheck apps on a disposable Android 15 emulator."""
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET

APP = "io.github.gys0821.wgni.preview.windowcheck"
RELAY = APP + ".helper"
OUTPUT = Path("screenshots")


def adb(*args):
    try:
        return subprocess.check_output(["adb", *map(str, args)], timeout=45)
    except subprocess.CalledProcessError as error:
        print(error.output.decode(errors="replace")[-1500:])
        raise


def shell(*args):
    return adb("shell", *args).decode().strip()


def capture(name):
    image = adb("exec-out", "screencap", "-p")
    assert image.startswith(b"\x89PNG")
    (OUTPUT / f"{name}.png").write_bytes(image)


def screen(name, *ids, save=True):
    for _ in range(4):
        time.sleep(0.6)
        if "dumped" not in shell("uiautomator", "dump", "/sdcard/window.xml"):
            continue
        tree = ET.fromstring(adb("exec-out", "cat", "/sdcard/window.xml"))
        items = {node.get("resource-id", "").split("/")[-1]:
                 tuple(map(int, re.findall(r"\d+", node.get("bounds", ""))))
                 for node in tree.iter("node") if node.get("package") in (APP, RELAY)}
        if all(i in items for i in ids):
            if save:
                capture(name)
            print(name, {i: items[i] for i in ids}, flush=True)
            return items
    capture(name + "-failure")
    raise AssertionError(f"Missing views on {name}: {ids}")


def tap(items, name):
    left, top, right, bottom = items[name]
    shell("input", "tap", (left + right) // 2, (top + bottom) // 2)


def resize(width, height, font="1.0"):
    shell("settings", "put", "system", "font_scale", font)
    shell("wm", "size", f"{width}x{height}")
    time.sleep(1)


def launch(package):
    activity = "MainActivity" if package == APP else "helper.StatusActivity"
    print(shell("am", "start", "-W", "-n", f"{package}/io.github.gys0821.wgni.{activity}"))


def phone_layout(name, save=True):
    actions = ("open_log", "open_diagnostics", "settings")
    views = screen(name, "toggle", "provider", *actions, save=save)
    assert views["toggle"][1] >= views["provider"][3]
    previous = 0
    for action in actions:
        left, top, right, bottom = views[action]
        # At 200 dpi a 48 dp target spans 60 px. Check visible bounds, including clipping.
        assert min(right - left, bottom - top) >= 60 and left >= previous, views
        previous = right
    return views


def main():
    if shell("getprop", "ro.kernel.qemu") != "1":
        raise SystemExit("Use a disposable emulator.")
    OUTPUT.mkdir(exist_ok=True)
    for animation in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        shell("settings", "put", "global", animation, "0")
    for package in (APP, RELAY):
        shell("cmd", "locale", "set-app-locales", package, "--locales", "ko-KR")
    shell("wm", "density", 200)
    resize(500, 1020)
    launch(APP)
    phone = phone_layout("cold-start", save=False)
    tap(phone, "edit")
    screen("phone-code", "fixed_input", "fixed_count")
    shell("input", "keyevent", "BACK")
    tap(screen("return-from-code", "open_log", save=False), "open_log")
    tap(screen("phone-log", "back"), "back")
    tap(screen("return-from-log", "open_diagnostics", save=False), "open_diagnostics")
    tap(screen("phone-diagnostics", "back", "live_state"), "back")
    returned = phone_layout("phone")
    assert returned["toggle"] == phone["toggle"]
    resize(1500, 1000)
    tablet = screen("tablet", "toggle", "provider", "timer_enabled", "timer_setup_toggle", "settings")
    assert tablet["toggle"][2] < tablet["provider"][0]
    tap(tablet, "timer_enabled")
    timer = screen("tablet-timer", "timer_enabled", "quick_30", "toggle")
    assert timer["toggle"] == tablet["toggle"]
    tap(timer, "timer_enabled")
    tablet = screen("closed-timer", "timer_setup_toggle", "toggle", save=False)
    tap(tablet, "timer_setup_toggle")
    opened = screen("tablet-relay-controls", "timer_pin", "toggle", "settings")
    assert opened["toggle"] == tablet["toggle"]
    tap(opened, "settings")
    settings = screen("tablet-settings", "app_route_settings", "open_language")
    assert settings["app_route_settings"][2] < settings["open_language"][0]
    tap(settings, "app_route_settings")
    vpn = screen("tablet-vpn", "vpn_mode", "vpn_receiver_tab")
    assert vpn["vpn_mode"][2] < vpn["vpn_receiver_tab"][0]
    tap(vpn, "vpn_receiver_tab")
    tap(screen("tablet-receiver", "app_routes_edit"), "app_routes_edit")
    picker = screen("tablet-picker", "app_route_search", "app_route_list")
    assert picker["app_route_search"][2] < picker["app_route_list"][0]
    shell("am", "force-stop", APP)
    shell("cmd", "uimode", "night", "yes")
    resize(1000, 1360)
    launch(APP)
    portrait = screen("tablet-portrait", "toggle", "provider")
    assert portrait["toggle"][2] < portrait["provider"][0]
    resize(1000, 1360, "1.4")
    large = screen("large-text", "toggle", "provider")
    assert large["toggle"][1] >= large["provider"][3]
    resize(680, 850)
    split = screen("compact", "toggle", "provider")
    assert split["toggle"][1] >= split["provider"][3]
    resize(450, 970)
    phone_dark = screen("phone-dark", "receiver", "toggle")
    tap(phone_dark, "receiver")
    screen("phone-receiver", "receiver_auto_switch", "toggle")
    shell("am", "force-stop", APP)
    launch(RELAY)
    screen("phone-relay", "open")
    resize(1500, 1000)
    launch(RELAY)
    relay = screen("tablet-relay", "open", "log_empty")
    assert relay["open"][2] < relay["log_empty"][0]

    shell("cmd", "uimode", "night", "no")
    for locale in ("en-US", "zh-CN"):
        shell("cmd", "locale", "set-app-locales", APP, "--locales", locale)
        resize(400, 900, "1.2")
        launch(APP)
        phone_layout("narrow-" + locale)
        shell("am", "force-stop", APP)


if __name__ == "__main__":
    main()
