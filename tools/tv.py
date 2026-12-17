#!/usr/bin/env python3
"""ADB over Wi-Fi without the adb binary, which macOS's Local Network block stops reaching the TV.

Adapted from tv-home's tools/tv.py (MIT, Copyright (c) 2026 Mihir Gupta).

    tv.py --probe                       model, Android version, display and memory
    tv.py 'pm list packages'            one shell command
    tv.py --batch < cmds.txt            one command per line, same connection
    tv.py --install app.apk             push and install, keeping the app's data
    tv.py --logcat [filter...]          stream logcat until Ctrl-C (default: this app + crashes)
    tv.py --shot out.png                screenshot from the TV
    tv.py --key right right ok          send remote keys (up down left right ok back home menu play)

TV_HOST (or tools/.tv_host) names the TV; TV_ADB_KEY points at an already-authorised key.
"""
import base64
import hashlib
import os
import sys

from adb_shell.adb_device import AdbDeviceTcp
from adb_shell.auth.keygen import keygen
from adb_shell.auth.sign_pythonrsa import PythonRSASigner

HERE = os.path.dirname(os.path.abspath(__file__))
# A tv-home checkout beside this one has already paired with the TV; reuse its key and address
# rather than asking the TV to allow debugging a second time.
TV_HOME = os.path.join(HERE, "..", "..", "tv-home", "tools")


def first_existing(*paths):
    return next((p for p in paths if os.path.exists(p)), paths[0])


HOST_FILE = first_existing(os.path.join(HERE, ".tv_host"), os.path.join(TV_HOME, ".tv_host"))
HOST = os.environ.get("TV_HOST") or (open(HOST_FILE).read().strip() if os.path.exists(HOST_FILE) else "")
if not HOST:
    sys.exit("Don't know the TV's IP. Run `just find-tv`, or set TV_HOST=192.168.x.y")
PORT = int(os.environ.get("TV_PORT", "5555"))
KEY = os.environ.get("TV_ADB_KEY") or first_existing(
    os.path.join(HERE, "adbkey", "adbkey"), os.path.join(TV_HOME, "adbkey", "adbkey"))
PACKAGE = "tv.homemedia.client"

KEYS = {"up": 19, "down": 20, "left": 21, "right": 22, "ok": 23, "back": 4, "home": 3,
        "menu": 82, "play": 85, "rew": 89, "ff": 90}


def signer():
    os.makedirs(os.path.dirname(KEY), exist_ok=True)
    if not os.path.exists(KEY):
        print("New ADB key: accept 'Allow USB debugging?' on the TV.", file=sys.stderr)
        keygen(KEY)
    return PythonRSASigner(open(KEY + ".pub").read(), open(KEY).read())


def connect():
    dev = AdbDeviceTcp(HOST, PORT, default_transport_timeout_s=120.0)
    dev.connect(rsa_keys=[signer()], auth_timeout_s=120)
    return dev


def push_b64(dev, local, remote, chunk=48_000):
    """Base64 through the shell, checked by md5: adb-shell's sync push stalls on some TVs."""
    data = open(local, "rb").read()
    enc = base64.b64encode(data).decode()
    tmp = remote + ".b64"
    dev.shell(f"rm -f {tmp} {remote}")
    for i in range(0, len(enc), chunk):
        dev.shell(f"echo -n '{enc[i:i + chunk]}' >> {tmp}")
    dev.shell(f"base64 -d {tmp} > {remote} && rm -f {tmp}")
    remote_md5 = dev.shell(f"md5sum {remote}").split()[0]
    if remote_md5 != hashlib.md5(data).hexdigest():
        sys.exit(f"md5 mismatch after upload of {local}")
    print(f"pushed {local} ({len(data)} bytes)")


def logcat(dev, filters):
    # Without a filter: our tag, our crashes, and the media stack that decides what will play.
    spec = " ".join(filters) or "HomeMedia:V AndroidRuntime:E MediaPlayerService:W NuPlayer:W *:S"
    dev.shell("logcat -c")
    try:
        for line in dev.streaming_shell(f"logcat -v time {spec}", read_timeout_s=None):
            sys.stdout.write(line)
            sys.stdout.flush()
    except KeyboardInterrupt:
        pass


def main():
    a = sys.argv[1:]
    dev = connect()
    if not a or a == ["--probe"]:
        for p in ("ro.product.manufacturer", "ro.product.model", "ro.board.platform",
                  "ro.build.version.release", "ro.build.version.sdk", "ro.product.cpu.abilist"):
            print(f"{p} = {dev.shell(f'getprop {p}').strip()}")
        print(dev.shell("wm size; wm density; grep -E 'MemTotal|MemAvailable' /proc/meminfo").rstrip())
        print("hdmi modes: " + " ".join(dev.shell("cat /sys/class/amhdmitx/amhdmitx0/disp_cap 2>/dev/null").split()))
    elif a[0] == "--batch":
        for line in sys.stdin:
            line = line.strip()
            if line and not line.startswith("#"):
                print(f"$ {line}\n{dev.shell(line, read_timeout_s=120).rstrip()}")
    elif a[0] == "--install":
        push_b64(dev, a[1], "/data/local/tmp/app.apk")
        print(dev.shell("pm install -r /data/local/tmp/app.apk; rm -f /data/local/tmp/app.apk").rstrip())
    elif a[0] == "--logcat":
        logcat(dev, a[1:])
    elif a[0] == "--pull":
        dev.pull(a[1], a[2])
    elif a[0] == "--shot":
        dev.shell("screencap -p /sdcard/_shot.png")
        dev.pull("/sdcard/_shot.png", a[1])
        dev.shell("rm /sdcard/_shot.png")
        print(f"saved {a[1]}")
    elif a[0] == "--key":
        for k in a[1:]:
            dev.shell(f"input keyevent {KEYS.get(k, k)}")
    else:
        print(dev.shell(" ".join(a), read_timeout_s=120).rstrip())
    dev.close()


if __name__ == "__main__":
    main()
