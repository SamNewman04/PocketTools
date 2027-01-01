"""Drives the app on an emulator the way a person would. Used by GitHub Actions."""
import base64, re, subprocess, sys, time
import xml.etree.ElementTree as ET
PKG = "com.samnewman04.hero16"
EXACT = ("Allow", "Recording", "OK")
def adb(*a, raw=False):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=90)
    return r.stdout if raw else (r.stdout + r.stderr).decode(errors="replace")
def sh(c): return adb("shell", c)
def nodes():
    for _ in range(8):
        sh("rm -f /sdcard/u.xml; uiautomator dump /sdcard/u.xml")
        t = sh("cat /sdcard/u.xml"); i = t.find("<?xml")
        try: return list(ET.fromstring(t[i:].strip()).iter("node"))
        except Exception: time.sleep(2)
    return []
def texts(): return [n.get("text") for n in nodes() if n.get("text")]
def find(t, secs=60):
    end = time.time() + secs
    while time.time() < end:
        all_ = nodes()
        for n in all_:
            if t.lower() == (n.get("text") or "").lower(): return n
        for n in all_:
            if t not in EXACT and t.lower() in (n.get("text") or "").lower(): return n
        time.sleep(1)
def tap(t, secs=60, need=True):
    n = find(t, secs)
    if n is None:
        if need: fail(f"couldn't find '{t}' on screen: {texts()}")
        return False
    a = list(map(int, re.findall(r"\d+", n.get("bounds"))))
    sh(f"input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}"); time.sleep(2); return True
def see(t, secs=60):
    if find(t, secs) is None: fail(f"expected '{t}', saw {texts()}")
    print("PASS sees:", t, flush=True)
def shot(name):
    from PIL import Image; import io
    im = Image.open(io.BytesIO(adb("exec-out", "screencap", "-p", raw=True))).convert("RGB")
    im.thumbnail((300, 640)); b = io.BytesIO(); im.save(b, "JPEG", quality=60)
    print(f"SHOT {name} {base64.b64encode(b.getvalue()).decode()}", flush=True)
def files(n): return sh(f"run-as {PKG} cat files/{n}.log")
def fail(m):
    print("FAIL", m); shot("fail"); print(files("events")[-3000:]); print(sh("logcat -d -b crash")[-3000:]); sys.exit(1)
def pin(): time.sleep(8); sh("input text 1234"); sh("input keyevent 66"); time.sleep(4)
def launch(): sh(f"am start -n {PKG}/.MainActivity"); time.sleep(4)

api = int(sh("getprop ro.build.version.sdk")); print("API", api)
sh("settings put global window_animation_scale 0"); sh("svc power stayon true"); sh("wm dismiss-keyguard")
print(adb("install", "-r", sys.argv[1]))
launch(); see("Add a screen lock first"); shot("1-nolock")
print(sh("locksettings set-pin 1234"))
sh(f"am force-stop {PKG}"); sh(f"pm grant {PKG} android.permission.READ_LOGS"); sh(f"appops set {PKG} GET_USAGE_STATS allow")
launch(); see("Not recording")
tap("Start recording")
if api >= 33: tap("Allow")
pin()
if api >= 33:
    see("device logs"); shot("2-logs-consent"); tap("one-time")
see("Recording"); time.sleep(3); see("Full system log: recording"); shot("3-recording")
sh("am start -a android.settings.SETTINGS"); time.sleep(4)
sh("dumpsys battery set level 42"); time.sleep(2)
sh("cmd statusbar expand-notifications"); time.sleep(3)
see("The system is being logged"); shot("4-notification")
n = find("The system is being logged"); y = int(re.findall(r"\d+", n.get("bounds"))[1]) + 10
sh(f"input swipe 200 {y} 1000 {y} 150"); time.sleep(4)
see("The system is being logged"); print("PASS notification survives a swipe")
for attempt in range(3):
    time.sleep(5); tap("The system is being logged")
    if find("The logger is running", 15) is not None: break
    print("notification tap", attempt + 1, "did not open the app; trying again")
    sh("cmd statusbar collapse"); time.sleep(2); sh("cmd statusbar expand-notifications")
see("The logger is running"); see("Anything you do in the system is being logged for statistics"); shot("5-dialog")
tap("OK"); time.sleep(16)
# Stopping without the passcode must not work.
tap("Stop recording"); time.sleep(3); sh("input keyevent 4"); time.sleep(1); sh("input keyevent 4"); time.sleep(2); launch()
if "RecorderService" not in sh(f"dumpsys activity services {PKG}"): fail("stopped without the passcode")
print("PASS still recording after backing out of the passcode")
ev = files("events"); sy = files("system")
for want in ("RECORDER", "42%", "SNAPSHOT", "using Settings", "recording the full system log"):
    if want not in ev: fail("event log is missing " + want)
    print("PASS logged:", want)
n = len(sy.splitlines()); others = len({l.split()[2] for l in sy.splitlines() if len(l.split()) > 5})
print("system log lines", n, "from", others, "processes")
if others < 5: fail("system log only covers this app")
if find("Stop recording", 5) is None: launch()
tap("Stop recording"); pin(); see("Not recording")
if "stopped with the passcode" not in files("events"): fail("stop wasn't logged")
if "RecorderService" in sh(f"dumpsys activity services {PKG}") and "isForeground=true" in sh(f"dumpsys activity services {PKG}"): fail("service still running")
print("EVENTS\n" + files("events")); print("ALL PASS")
