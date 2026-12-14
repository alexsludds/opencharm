#!/usr/bin/env python3
"""Kip Hub: set up the opencharm watch, and come back any time to change its settings, logins, plugins and add-ons.

    curl -fsSL https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/setup_gui.py | python3 -

Opens a page in your browser where you pick a Wi-Fi network the watch can see and paste its password and
your Muse SDK token, then runs tools/setup.sh and shows its progress. The page is served only to this
computer, behind a one-time address. What you type is handed to setup.sh through a pipe and on to the
watch over USB: it is never saved, logged or sent anywhere else. Python standard library only.

After the first wired setup the hub also works over Wi-Fi: Kip gives it a key over USB, saved in
~/.opencharm/hub.json (readable only by you), and the hub then talks to Kip on port 8788 of the watch.

The page has an add-ons store: a card per add-on with Install or Uninstall and a gear that opens its settings
and sign-in. Each action runs on its own, straight away. Over the cable the hub reads the watch's apps and
accounts itself to show what's installed and signed in. Server addresses and usernames are remembered in
hub.json to prefill the sign-in; passwords never are. Uninstalling, the apps' own sign-ins, the Google account
and the full setup need the cable, and are marked.
"""
import base64, html, json, os, re, secrets, shutil, subprocess, sys, tempfile, threading, time, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

RAW = "https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/setup.sh"
CONFIG = os.path.expanduser("~/.opencharm/hub.json")
PORT = 8788
KEY = secrets.token_urlsafe(24)
FIELDS = ("wifi", "wifi_password", "token", "tplink_user", "tplink_password", "plugins", "addons", "jf_url", "jf_user", "jf_password",
          "abs_url", "abs_user", "abs_password", "pc_email", "pc_password")
# id, name, what it does, what is left to do by hand after setup. Ids match PluginHost in Plugins.kt.
PLUGINS = (
    ("signal", "Signal", "Message alerts, read aloud, dictated replies", "Install Signal on the watch and link it: on your phone, Signal > Settings > Linked devices."),
    ("whatsapp", "WhatsApp", "Message alerts, read aloud, dictated replies", "Open WhatsApp on the watch and link it: on your phone, WhatsApp > Settings > Linked devices."),
    ("twofa", "Codes", "Two-factor codes behind a PIN", "On the watch, swipe up > Plugins > Codes to set a PIN and import your codes."),
    ("lights", "Lights", "TP-Link Kasa plugs and bulbs", ""),
    ("listening", "Listening", "Podcasts, music and audiobooks", "Add your players under Add-ons, then sign in to each on the watch: swipe up on Kip > Listening. Pair earbuds there too."),
    ("timers", "Timers", "Timers and alarms", ""),
    ("picklebos", "Picklebos", "Court bookings and reminders", "Install Picklebos under Add-ons and sign in on the watch. Only booking alerts reach Kip; offers stay quiet."),
)
# The add-ons store. Ids match addons() in setup.sh and Addons.kt; "kip" is the key in Kip's status that says
# Kip itself is signed in to that service, "login" the setup method that signs it in (with no argument, out).
# fields: (key, label, kind, placeholder). Only urls and usernames are remembered on this Mac, never passwords.
ADDONS = (
    {"id": "jellify", "name": "Jellyfin", "kind": "Music", "app": "Jellify", "pkg": "com.cosmonautical.jellify",
     "what": "Your music library, streamed from your own Jellyfin server. Kip plays it itself; the Jellify app is there for browsing.",
     "source": "Jellify-Music/App on GitHub", "kip": "music", "login": "jellyfin",
     "fields": (("jf_url", "Server address", "url", "http://nas:8096"), ("jf_user", "Username", "text", ""), ("jf_password", "Password", "password", "")),
     "hint": "Use an address the watch can reach: your NAS's Tailscale name works at home and away."},
    {"id": "audiobookshelf", "name": "Audiobookshelf", "kind": "Audiobooks", "app": "Audiobookshelf", "pkg": "com.audiobookshelf.app",
     "what": "Audiobooks from your Audiobookshelf server, with your place kept in sync.",
     "source": "advplyr/audiobookshelf-app on GitHub", "kip": "books", "login": "audiobookshelf",
     "fields": (("abs_url", "Server address", "url", "http://nas:13378"), ("abs_user", "Username", "text", ""), ("abs_password", "Password", "password", "")),
     "hint": "Use an address the watch can reach: a Tailscale name works at home and away."},
    {"id": "pocketcasts", "name": "Pocket Casts", "kind": "Podcasts", "app": "Pocket Casts", "pkg": "au.com.shiftyjelly.pocketcasts",
     "what": "Podcasts, with your subscriptions and Up Next. It plays without an account; signing in brings your shows.",
     "source": "Automattic/pocket-casts-android on GitHub", "kip": "podcasts", "login": "pocketcasts",
     "fields": (("pc_email", "Email", "email", "you@example.com"), ("pc_password", "Password", "password", "")),
     "hint": "Email accounts only, not \"Sign in with Google\"."},
    # Play Store only: no fields, because the app signs in by itself (Continue with Google is one tap on the watch).
    {"id": "picklebos", "name": "Picklebos", "kind": "Pickleball", "app": "Picklebos", "pkg": "com.picklebos.app",
     "what": "Book and cancel courts at Picklebos, and get booking alerts and reminders from Kip without your phone.",
     "source": "Google Play (PodPlay)", "store": True, "fields": (),
     "hint": "Picklebos is only on Google Play, so the watch needs a Google account (Watch & setup). Then press Open on the watch "
             "and tap Continue with Google, or enter your email and the code Picklebos sends you."},
)
BY_ID = {a["id"]: a for a in ADDONS}
lock = threading.Lock()
run = {"state": "idle", "log": "", "label": "", "addon": None}


def adb(command, timeout=20):
    exe = shutil.which("adb") or "/opt/homebrew/bin/adb"
    try:
        return subprocess.run([exe, "shell", command], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=timeout).stdout
    except (OSError, subprocess.SubprocessError):
        return ""


def adb_present():
    exe = shutil.which("adb") or "/opt/homebrew/bin/adb"
    try:
        return subprocess.run([exe, "get-state"], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=5).stdout.strip() == "device"
    except (OSError, subprocess.SubprocessError):
        return False


def adb_stdin(command, timeout=30):
    """Runs a shell command on the watch, passed on stdin so its text never shows in this Mac's process list."""
    exe = shutil.which("adb") or "/opt/homebrew/bin/adb"
    try:
        return subprocess.run([exe, "shell"], input=command + "\n", capture_output=True, text=True, timeout=timeout).stdout
    except (OSError, subprocess.SubprocessError):
        return ""


def load_config():
    try:
        with open(CONFIG) as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def save_config(c):
    os.makedirs(os.path.dirname(CONFIG), mode=0o700, exist_ok=True)
    fd = os.open(CONFIG, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(c, f)


def b64(text):
    import base64
    return base64.b64encode(text.encode()).decode()


def provider(method, arg=None, timeout=30):
    line = "content call --uri content://dev.opencharm.setup --method %s" % method + (" --arg %s" % arg if arg else "")
    m = re.search(r"result=(.*)}\]", adb_stdin(line, timeout=timeout))
    return m.group(1) if m else ""


def remember_watch():
    """Wired: get Kip's hub key and the watch's Wi-Fi address, for when the cable is off."""
    key = provider("hubkey")
    if not re.fullmatch(r"[A-Za-z0-9_=-]{20,}", key or ""):
        return
    ip = re.search(r"inet (\d+\.\d+\.\d+\.\d+)", adb("ip -4 addr show wlan0"))
    c = load_config()
    c["key"] = key
    if ip:
        c["host"] = ip.group(1)
    save_config(c)


def wifi_call(method, arg=None, host=None, timeout=8):
    c = load_config()
    host = host or c.get("host")
    if not host or not c.get("key"):
        return ""
    req = urllib.request.Request("http://%s:%d/call/%s" % (host, PORT, method), data=(arg or "").encode(), method="POST",
                                 headers={"X-Kip-Key": c["key"]})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.read().decode()
    except Exception:
        return ""


def link():
    """("usb", None), ("wifi", host) or (None, None)."""
    if adb_present():
        return "usb", None
    c = load_config()
    if c.get("host") and wifi_call("status", timeout=3).startswith("ok"):
        return "wifi", c["host"]
    return None, None


def kip(method, arg=None, timeout=30):
    """A setup action on Kip, over USB if connected, otherwise over Wi-Fi."""
    how, _ = link()
    if how == "usb":
        return provider(method, arg, timeout)
    if how == "wifi":
        return wifi_call(method, arg, timeout=timeout)
    return "not connected"


def parse_kv(text):
    return dict(p.split("=", 1) for p in text.split()[1:] if "=" in p) if text.startswith("ok") else {}


def hub_status():
    how, host = link()
    if how == "usb":
        threading.Thread(target=remember_watch, daemon=True).start()
    st = parse_kv(kip("status")) if how else {}
    listen = parse_kv(kip("listening")) if how else {}
    if listen.get("last"):
        try: listen["last"] = base64.b64decode(listen["last"]).decode("utf-8", "replace")
        except Exception: listen["last"] = ""
    plugins = parse_plugins("result=" + kip("plugins")) if how and st else {}
    return {"link": how, "host": host, "status": st, "kip": bool(st), "addons": addon_states(how, st), "plugins": plugins,
            "listening": listen, "remembered": bool(load_config().get("key"))}


def addon_states(how, st):
    """What's on the watch and signed in, per add-on. Over the cable it looks at the watch itself, so it's right even
    for apps installed or signed in some other way; over Wi-Fi it asks Kip."""
    out = {"google": {"signed_in": None}}
    if not how:
        return out
    if how == "usb":
        pkgs = set(re.findall(r"package:(\S+)", adb("pm list packages")))
        accounts = adb("dumpsys account")
        have = {a["id"]: a["pkg"] in pkgs for a in ADDONS}
        out["google"]["signed_in"] = bool(re.search(r"Account \{name=[^}]*, type=com\.google\}", accounts))
    else:
        accounts = ""
        have = {k: v == "1" for k, v in (p.split("=") for p in kip("addons")[3:].split(",") if "=" in p)}
    remembered = load_config().get("accounts", {})
    for a in ADDONS:
        kip_in = st.get(a["kip"]) if a.get("kip") else None
        out[a["id"]] = {"app": bool(have.get(a["id"])), "signed_in": None if kip_in is None else kip_in == "true",
                        "account": remembered.get(a["id"], {})}
    # Pocket Casts keeps its account in Android's account list, so the cable can tell whether the app itself is signed in.
    if how == "usb" and out["pocketcasts"]["app"]:
        out["pocketcasts"]["app_signed_in"] = "type=au.com.shiftyjelly" in accounts
    return out


def remember_account(addon_id, values):
    """Keeps the server address and username (never the password) so the settings sheet can show and prefill them."""
    a = BY_ID[addon_id]
    keys = [f[0] for f in a["fields"] if f[2] != "password"]
    c = load_config()
    c.setdefault("accounts", {})[addon_id] = {("server" if k.endswith("url") else "user"): values.get(k, "").strip() for k in keys}
    save_config(c)


def forget_account(addon_id):
    c = load_config()
    if c.get("accounts", {}).pop(addon_id, None) is not None:
        save_config(c)


def podcasts():
    """Kip's podcast settings, shows and downloads, or {"error": why}."""
    how, _ = link()
    if not how:
        return {"error": "The watch isn't connected."}
    r = kip("podcasts")
    if not r.startswith("ok "):
        return {"error": {"not signed in": "Sign Kip in to Pocket Casts first, under Add-ons.", "unknown method": "Update Kip to change podcasts from here."}.get(r, "The watch didn't answer: " + (r or "no reply"))}
    try:
        return json.loads(base64.b64decode(r[3:]).decode("utf-8", "replace"))
    except ValueError:
        return {"error": "The watch sent something unexpected."}


def music(kept_only=False):
    """What Kip keeps from Jellyfin, and the playlists, albums and artists to pick from, or {"error": why}.
    kept_only skips the library, for polling while songs download."""
    how, _ = link()
    if not how:
        return {"error": "The watch isn't connected."}
    r = kip("music", "kept" if kept_only else None, timeout=90)  # a big library takes a while to list
    if not r.startswith("ok "):
        return {"error": {"not signed in": "Sign Kip in to Jellyfin first, under Add-ons.", "unknown method": "Update Kip to pick music from here."}.get(r, "The watch didn't answer: " + (r or "no reply"))}
    try:
        return json.loads(base64.b64decode(r[3:]).decode("utf-8", "replace"))
    except ValueError:
        return {"error": "The watch sent something unexpected."}


def start_job(label, values, addons_only=True, addon=None):
    """Runs setup.sh in the background (one at a time). False if one is already running."""
    with lock:
        if run["state"] == "running":
            return False
        run.update(state="running", log="", label=label, addon=addon)
    threading.Thread(target=run_setup, args=(values, addons_only), daemon=True).start()
    return True


def blank():
    return {k: "" for k in FIELDS}


def act(v):
    """One thing, done straight away: {"ok": bool, "msg": "...", "job": bool}."""
    what, aid = v.get("do", ""), v.get("id", "")
    how, _ = link()
    if not how:
        return {"ok": False, "msg": "The watch isn't connected. Put it on the cradle, or check that it's on Wi-Fi."}
    a = BY_ID.get(aid)
    if what == "install" and a and a.get("store"):
        if how == "usb" and not re.search(r"Account \{name=[^}]*, type=com\.google\}", adb("dumpsys account")):
            return {"ok": False, "msg": "%s comes from Google Play. Add a Google account to the watch first, under Watch & setup." % a["app"]}
        r = kip("open", "store:" + a["pkg"])
        return {"ok": r == "ok", "msg": "Tap Install on the watch" if r == "ok" else
                "Press the watch's button to bring Kip to the front, then try again." if "front" in r else "Update Kip to install %s: %s" % (a["app"], r)}
    if what == "install" and a:
        if how == "usb":  # this Mac downloads it, so the watch needn't be on Wi-Fi
            ok = start_job("Installing " + a["app"], {**blank(), "addons": aid}, addon=aid)
            return {"ok": ok, "job": ok, "msg": "Installing %s over the cable" % a["app"] if ok else "Something else is running. Try again when it finishes."}
        r = kip("addon", aid)
        return {"ok": r.startswith("ok"), "msg": "Kip is downloading %s from GitHub" % a["app"] if r.startswith("ok") else "Kip couldn't start: " + r}
    if what == "uninstall" and a:
        if how != "usb":
            return {"ok": False, "msg": "Removing an app needs the cable."}
        r = adb("pm uninstall " + a["pkg"], timeout=60)
        if a.get("login"):
            kip(a["login"])
        forget_account(aid)
        return {"ok": "Success" in r, "msg": "%s removed, and Kip signed out of %s" % (a["app"], a["name"]) if "Success" in r else "The watch didn't remove it: " + (r.strip() or "no answer")}
    if what == "signin" and a and a["fields"]:
        f = {k: str(v.get(k, "")).replace("\r", "").replace("\n", "") for k, _, _, _ in a["fields"]}
        first, pw = a["fields"][0][0], a["fields"][-1][0]
        if not f[first].strip() or not f[pw]:
            return {"ok": False, "msg": "Fill in %s and the password." % a["fields"][0][1].lower()}
        remember_account(aid, f)
        if how == "usb" and v.get("app_too") and addon_states(how, parse_kv(kip("status")))[aid]["app"]:
            # The app's own sign-in taps through its screens on the watch, so it runs as a job; it signs Kip in first.
            ok = start_job("Signing in to " + a["name"], {**blank(), **f, "addons": aid}, addon=aid)
            return {"ok": ok, "job": ok, "msg": "Signing Kip and %s in" % a["app"] if ok else "Something else is running. Try again when it finishes."}
        r = kip(a["login"], ":".join(b64(f[k].strip() if k != pw else f[k]) for k, _, _, _ in a["fields"]))
        return {"ok": r == "ok", "msg": "Kip is signed in to " + a["name"] if r == "ok" else "%s didn't sign in: %s" % (a["name"], r.replace("failed ", ""))}
    if what == "signout" and a and a.get("login"):
        r = kip(a["login"])
        forget_account(aid)
        return {"ok": r == "ok", "msg": "Kip signed out of " + a["name"] if r == "ok" else "Couldn't sign out: " + r}
    if what == "open" and a:
        r = kip("open", "app:" + a["pkg"])
        return {"ok": r == "ok", "msg": "Opened %s on the watch" % a["app"] if r == "ok" else "Press the watch's button to bring Kip to the front, then try again."}
    if what == "google":
        if how != "usb":
            return {"ok": False, "msg": "Adding a Google account needs the cable."}
        ok = start_job("Google account", {**blank(), "addons": "google"}, addon="google")
        return {"ok": ok, "job": ok, "msg": "Sign in on the watch now" if ok else "Something else is running."}
    if what == "podcastset":
        try:
            want = json.loads(v.get("set", "{}"))
        except ValueError:
            return {"ok": False, "msg": "Nothing to do."}
        r = kip("podcastset", b64(json.dumps(want)))
        return {"ok": r == "ok", "msg": ("Downloading now" if want.get("sync") else "") if r == "ok" else "The watch didn't take that: " + r}
    if what == "podcastdelete" and re.fullmatch(r"all|[A-Za-z0-9-]{8,64}", aid):
        r = kip("podcastdelete", aid)
        return {"ok": r == "ok", "msg": ("All downloads deleted" if aid == "all" else "Deleted from the watch") if r == "ok" else "Couldn't delete: " + r}
    if what == "musicset":
        try:
            want = json.loads(v.get("set", "{}"))
        except ValueError:
            return {"ok": False, "msg": "Nothing to do."}
        r = kip("musicset", b64(json.dumps(want)))
        return {"ok": r == "ok", "msg": "" if r == "ok" else "The watch didn't take that: " + r}
    if what == "plugin" and aid in {p[0] for p in PLUGINS}:
        r = kip("plugins", "%s=%s" % (aid, "1" if v.get("on") else "0"))
        return {"ok": r.startswith("ok"), "msg": "", "plugins": parse_plugins("result=" + r)}
    if what == "wifi" and v.get("wifi"):
        r = kip("wifi", b64(v["wifi"]) + ":" + b64(v.get("wifi_password", "")))
        return {"ok": r == "ok", "msg": "The watch is joining " + v["wifi"] if r == "ok" else "The watch refused: " + r}
    if what == "token" and v.get("token", "").strip():
        r = kip("token", b64(v["token"].strip()))
        return {"ok": r == "ok", "msg": "Muse token saved" if r == "ok" else "Not saved: " + r}
    if what == "tplink" and v.get("tplink_user"):
        r = kip("tplink", b64(v["tplink_user"]) + ":" + b64(v.get("tplink_password", "")))
        return {"ok": r == "ok", "msg": "TP-Link login saved" if r == "ok" else "Not saved: " + r}
    return {"ok": False, "msg": "Nothing to do."}


def parse_scan(text):
    """Networks from `dumpsys wifiscanner`, strongest first: [{"name", "secure", "supported"}]."""
    best = {}
    row = re.compile(r"^\s*(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\s+\d+\s+(-?\d+)\s+\S+\s(.*?)\s*((?:\[[^\[\]]*\])+)\s*$")
    for line in text.splitlines():
        m = row.match(line)
        if not m or not m.group(2).strip():
            continue
        rssi, name, flags = int(m.group(1)), m.group(2).strip(), m.group(3)
        if name not in best or rssi > best[name][0]:
            best[name] = (rssi, flags)
    return [{"name": n, "secure": "PSK" in f or "EAP" in f or "WEP" in f or "SAE" in f, "supported": "PSK" in f or f.strip("[]") == "ESS" or not re.search("EAP|WEP|SAE", f)}
            for n, (r, f) in sorted(best.items(), key=lambda kv: -kv[1][0])]


def parse_plugins(text):
    """{"signal": True, ...} from the watch, or {} when Kip isn't on it yet or is too old to say."""
    m = re.search(r"result=ok ([a-z0-9_]+=[01](?:,[a-z0-9_]+=[01])*)", text)
    return {k: v == "1" for k, v in (p.split("=") for p in m.group(1).split(","))} if m else {}


def installed_addons():
    """Add-on ids already on the watch, and "google" when it has a Google account."""
    pkgs = set(re.findall(r"package:(\S+)", adb("pm list packages")))
    have = {a["id"] for a in ADDONS if a["pkg"] in pkgs}
    if re.search(r"Account \{name=[^}]*, type=com\.google\}", adb("dumpsys account")):
        have.add("google")
    return sorted(have)


def networks():
    if not adb_present() or "1" not in adb("getprop sys.boot_completed"):
        return {"watch": False, "networks": [], "plugins": {}, "addons": [], "kip": False}
    plugins = parse_plugins(adb("content call --uri content://dev.opencharm.setup --method plugins"))
    addons = installed_addons()
    kip = "package:dev.opencharm.app" in adb("pm list packages dev.opencharm.app")
    adb("svc wifi enable; input keyevent 224")  # it only scans with the screen on
    found = []
    for _ in range(8):
        found = parse_scan(adb("dumpsys wifiscanner"))
        if found:
            break
        adb("input keyevent 224")
        time.sleep(2)
    return {"watch": True, "networks": found, "plugins": plugins, "addons": addons, "kip": kip}


def setup_script():
    here = os.path.dirname(os.path.abspath(__file__)) if "__file__" in globals() and os.path.exists(__file__) else ""
    local = os.path.join(here, "setup.sh")
    if here and os.path.exists(local):
        return local
    fd, path = tempfile.mkstemp(suffix=".sh")
    with os.fdopen(fd, "wb") as f, urllib.request.urlopen(RAW, timeout=30) as r:
        f.write(r.read())
    return path


def run_setup(values, addons_only=False):
    try:
        r, w = os.pipe()
        os.write(w, "".join(values[k] + "\n" for k in FIELDS).encode())
        os.close(w)
        values.clear()
        p = subprocess.Popen(["bash", setup_script()], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             env={**os.environ, "SETUP_FD": str(r), "ADDONS_ONLY": "1" if addons_only else ""}, pass_fds=(r,))
        os.close(r)
        while True:
            chunk = os.read(p.stdout.fileno(), 4096)
            if not chunk:
                break
            with lock:
                run["log"] += re.sub(r"\x1b\[[0-9;]*m", "", chunk.decode("utf-8", "replace"))
        ok = p.wait() == 0
    except Exception as e:
        ok = False
        with lock:
            run["log"] += "\nSetup couldn't run: %s\n" % type(e).__name__
    with lock:
        run["state"] = "done" if ok else "failed"


PAGE = r"""<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<title>Kip Hub</title><style>
:root{color-scheme:light dark;--bg:#f6f2ec;--side:#efe9e1;--card:#fff;--ink:#2a2520;--soft:#7a7066;--line:#e4dcd2;--go:#c4601f;--on:#fff;--ok:#2f9a55;--warn:#c98a12;--bad:#c9412f;--shadow:0 1px 2px rgba(60,40,20,.06),0 8px 24px rgba(60,40,20,.06)}
@media(prefers-color-scheme:dark){:root{--bg:#161310;--side:#1c1814;--card:#221e1a;--ink:#f3ece4;--soft:#a89d91;--line:#372f28;--go:#f09a55;--on:#1c120a;--ok:#5cc983;--warn:#e9b44c;--bad:#ff7a66;--shadow:0 1px 2px rgba(0,0,0,.3),0 8px 24px rgba(0,0,0,.25)}}
*{box-sizing:border-box}html,body{height:100%}body{margin:0;background:var(--bg);color:var(--ink);font:15px/1.5 -apple-system,system-ui,sans-serif;display:flex}
button{font:inherit;cursor:pointer;color:inherit}button:disabled{cursor:default;opacity:.45}:focus-visible{outline:2px solid var(--go);outline-offset:2px}
svg{flex:none}
aside{width:250px;flex:none;background:var(--side);border-right:1px solid var(--line);padding:22px 16px;display:flex;flex-direction:column;gap:18px;position:sticky;top:0;height:100vh}
.brand{display:flex;align-items:center;gap:10px;font-weight:700;font-size:18px;padding:0 6px}.brand img{width:34px;height:34px;border-radius:50%}
.watch{background:var(--card);border:1px solid var(--line);border-radius:18px;padding:16px;text-align:center;box-shadow:var(--shadow)}
.face{position:relative;width:118px;height:118px;margin:0 auto 10px}.face svg{position:absolute;inset:0}.face .mid{position:absolute;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center}
.face b{font-size:26px;font-weight:700;letter-spacing:-.5px}.face small{color:var(--soft);font-size:12px}
.pill{display:inline-flex;align-items:center;gap:6px;font-size:12.5px;font-weight:600;padding:3px 10px;border-radius:99px;background:var(--bg);border:1px solid var(--line)}
.pill i{width:8px;height:8px;border-radius:50%;background:#999}.pill.usb i,.pill.wifi i{background:var(--ok);box-shadow:0 0 0 3px color-mix(in srgb,var(--ok) 25%,transparent)}
.facts{color:var(--soft);font-size:12.5px;margin-top:8px;line-height:1.6}
nav{display:flex;flex-direction:column;gap:2px}nav button{display:flex;align-items:center;gap:10px;border:0;background:none;padding:9px 10px;border-radius:9px;text-align:left;font-weight:550}
nav button:hover{background:color-mix(in srgb,var(--ink) 6%,transparent)}nav button[aria-current=page]{background:var(--card);box-shadow:var(--shadow);color:var(--go)}
nav .n{margin-left:auto;font-size:12px;color:var(--soft);font-weight:600}
.foot{margin-top:auto;color:var(--soft);font-size:12px;padding:0 6px}
main{flex:1;min-width:0;padding:34px 40px 120px;max-width:1040px}
h1{font-size:28px;margin:0;letter-spacing:-.4px}h2{font-size:17px;margin:28px 0 10px}.lede{color:var(--soft);margin:4px 0 22px;max-width:640px}
.banner{display:flex;align-items:center;gap:12px;background:var(--card);border:1px solid var(--line);border-radius:14px;padding:12px 16px;margin-bottom:22px;box-shadow:var(--shadow)}
.banner .t{flex:1}.banner b{display:block}.banner span{color:var(--soft);font-size:13.5px}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(290px,1fr));gap:16px}
.card{background:var(--card);border:1px solid var(--line);border-radius:18px;padding:18px;box-shadow:var(--shadow);display:flex;flex-direction:column;gap:12px;position:relative;transition:transform .15s,box-shadow .15s}
.card:hover{transform:translateY(-2px)}.card.off .icon{filter:saturate(.35);opacity:.75}
.top{display:flex;gap:14px;align-items:flex-start}.icon{width:58px;height:58px;border-radius:16px;display:grid;place-items:center;color:#fff;box-shadow:inset 0 -2px 0 rgba(0,0,0,.12),0 6px 14px -6px var(--c1)}
.top .t{flex:1;min-width:0}.top b{font-size:17px;display:block}.top small{color:var(--soft);font-size:13px}
.gear{width:36px;height:36px;border-radius:10px;border:1px solid var(--line);background:none;display:grid;place-items:center;color:var(--soft)}.gear:hover{color:var(--go);border-color:var(--go)}.gear:hover svg{transform:rotate(60deg)}.gear svg{transition:transform .3s}
.what{color:var(--soft);font-size:13.5px;margin:0;flex:1}
.chips{display:flex;flex-wrap:wrap;gap:6px}.chip{display:inline-flex;align-items:center;gap:5px;font-size:12px;font-weight:600;padding:2px 9px;border-radius:99px;border:1px solid var(--line);color:var(--soft)}
.chip.ok{color:var(--ok);border-color:color-mix(in srgb,var(--ok) 40%,transparent);background:color-mix(in srgb,var(--ok) 9%,transparent)}
.chip.warn{color:var(--warn);border-color:color-mix(in srgb,var(--warn) 45%,transparent);background:color-mix(in srgb,var(--warn) 9%,transparent);cursor:pointer}
.row{display:flex;gap:8px;align-items:center}
.btn{white-space:nowrap;border:0;border-radius:10px;padding:9px 16px;font-weight:650;background:var(--go);color:var(--on)}.btn.ghost{background:none;border:1px solid var(--line);color:var(--ink)}.btn.danger{background:none;border:1px solid var(--line);color:var(--bad)}
.btn.danger:hover:not(:disabled){border-color:var(--bad)}.btn.wide{width:100%}.btn.link{background:none;color:var(--go);padding:9px 4px}
.busy{position:absolute;left:0;right:0;bottom:0;height:3px;border-radius:0 0 18px 18px;overflow:hidden}.busy::after{content:"";position:absolute;inset:0;width:40%;background:var(--go);animation:slide 1.2s ease-in-out infinite}
@keyframes slide{from{transform:translateX(-100%)}to{transform:translateX(260%)}}
.spin{width:14px;height:14px;border:2px solid currentColor;border-right-color:transparent;border-radius:50%;animation:r .8s linear infinite;display:inline-block}@keyframes r{to{transform:rotate(1turn)}}
.need{font-size:12px;color:var(--soft)}
.switch{position:relative;width:44px;height:26px;flex:none}.switch input{opacity:0;position:absolute;inset:0;margin:0;cursor:pointer;z-index:1}.switch span{position:absolute;inset:0;border-radius:99px;background:var(--line);transition:.2s}
.switch span::after{content:"";position:absolute;top:3px;left:3px;width:20px;height:20px;border-radius:50%;background:#fff;box-shadow:0 1px 3px rgba(0,0,0,.25);transition:.2s}.switch input:checked+span{background:var(--ok)}.switch input:checked+span::after{transform:translateX(18px)}
.switch input:disabled+span{opacity:.5}
.panel{background:var(--card);border:1px solid var(--line);border-radius:18px;padding:20px 22px;box-shadow:var(--shadow);margin-bottom:16px}
label{display:block;font-weight:600;margin:14px 0 6px;font-size:14px}label:first-child{margin-top:0}.hint{display:block;color:var(--soft);font-size:12.5px;margin-top:6px}
input,select{width:100%;font:inherit;padding:10px 12px;border:1px solid var(--line);border-radius:10px;background:var(--bg);color:var(--ink)}input:disabled,select:disabled{opacity:.55}
.pw{position:relative}.pw input{padding-right:64px}.pw button{position:absolute;right:4px;top:4px;bottom:4px;border:0;border-radius:7px;background:none;color:var(--go);font-size:13px;font-weight:600;padding:0 10px}
.two{display:grid;grid-template-columns:1fr 1fr;gap:16px}@media(max-width:900px){.two{grid-template-columns:1fr}}
table{width:100%;border-collapse:collapse}td{padding:9px 0;border-bottom:1px solid var(--line)}td+td{text-align:right;color:var(--soft)}tr:last-child td{border:0}
dialog{border:0;padding:0;border-radius:22px;width:min(480px,94vw);background:var(--card);color:var(--ink);box-shadow:0 30px 80px rgba(0,0,0,.35)}
dialog::backdrop{background:rgba(20,14,8,.45);backdrop-filter:blur(3px)}dialog[open]{animation:pop .18s ease-out}@keyframes pop{from{transform:translateY(10px) scale(.98);opacity:0}}
.dh{display:flex;gap:14px;align-items:center;padding:22px 22px 0}.dh .icon{width:52px;height:52px;border-radius:14px}.dh b{font-size:19px;display:block}.dh small{color:var(--soft)}.x{margin-left:auto;border:0;background:none;font-size:22px;color:var(--soft);width:36px;height:36px;border-radius:9px}
.db{padding:6px 22px 22px}.db h3{font-size:13px;text-transform:uppercase;letter-spacing:.06em;color:var(--soft);margin:20px 0 8px}
.state{display:flex;gap:10px;align-items:center;padding:11px 13px;border-radius:12px;background:var(--bg);font-size:14px}.state .d{width:10px;height:10px;border-radius:50%;background:var(--line);flex:none}.state.ok .d{background:var(--ok)}.state.warn .d{background:var(--warn)}
.check{display:flex;gap:9px;align-items:flex-start;font-weight:500;font-size:13.5px;margin:12px 0 0}.check input{width:16px;height:16px;margin:2px 0 0;accent-color:var(--go);flex:none}
.meta{font-size:12.5px;color:var(--soft);display:grid;grid-template-columns:auto 1fr;gap:4px 14px}.meta span:nth-child(odd){font-weight:600}
#dock{position:fixed;right:22px;bottom:22px;width:min(420px,calc(100vw - 44px));display:flex;flex-direction:column;gap:10px;z-index:5}
.toast{background:var(--ink);color:var(--bg);padding:11px 15px;border-radius:12px;box-shadow:0 10px 30px rgba(0,0,0,.25);font-size:14px;animation:pop .2s}.toast.bad{background:var(--bad);color:#fff}
#job{background:var(--card);border:1px solid var(--line);border-radius:16px;box-shadow:0 16px 40px rgba(0,0,0,.2);overflow:hidden}
#job header{display:flex;gap:10px;align-items:center;padding:12px 14px;cursor:pointer}#job header b{flex:1}#job pre{margin:0;max-height:220px;overflow:auto;white-space:pre-wrap;overflow-wrap:anywhere;font:12px/1.55 ui-monospace,Menlo,monospace;padding:0 14px 14px;color:var(--soft)}
#job.small pre{display:none}#job .say{padding:0 14px 12px;font-weight:600;color:var(--go)}
.empty{color:var(--soft);text-align:center;padding:40px}
.prow{display:flex;gap:14px;align-items:center;padding:11px 0;border-bottom:1px solid var(--line)}.prow:last-child{border:0}.prow .t{flex:1;min-width:0}.prow b{display:block;font-weight:600}.prow small{color:var(--soft);font-size:12.5px;display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.plist{padding:4px 18px}.art{width:44px;height:44px;border-radius:10px;object-fit:cover;background:var(--line);flex:none}select.mini{width:auto;padding:6px 10px;font-size:13.5px}
.trash{border:0;background:none;color:var(--soft);width:34px;height:34px;border-radius:8px;display:grid;place-items:center}.trash:hover{color:var(--bad);background:color-mix(in srgb,var(--bad) 10%,transparent)}
.tabs{display:inline-flex;background:color-mix(in srgb,var(--ink) 7%,transparent);border-radius:10px;padding:3px}.tabs button{border:0;background:none;padding:6px 14px;border-radius:8px;font-weight:600;font-size:14px;color:var(--soft)}.tabs button[aria-pressed=true]{background:var(--card);color:var(--ink);box-shadow:var(--shadow)}
.covers{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:14px}.cov{position:relative;border:0;background:none;padding:0;text-align:left;border-radius:14px}.cov .im{aspect-ratio:1;border-radius:14px;background:linear-gradient(135deg,#8a4dff,#2c9cff);overflow:hidden;display:grid;place-items:center;color:#fff;box-shadow:var(--shadow);transition:transform .15s}
.cov .im img{width:100%;height:100%;object-fit:cover}.cov:hover .im{transform:translateY(-2px)}.cov b{display:block;font-size:13.5px;margin-top:7px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.cov small{display:block;color:var(--soft);font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.cov .tick{position:absolute;top:8px;right:8px;width:28px;height:28px;border-radius:50%;background:rgba(0,0,0,.45);border:2px solid #fff;display:grid;place-items:center;color:#fff;font-weight:800;font-size:15px}.cov.on .tick{background:var(--ok);border-color:var(--ok)}.cov.on .im{outline:3px solid var(--ok);outline-offset:2px}
.bar{height:5px;border-radius:9px;background:var(--line);margin-top:8px;overflow:hidden}.bar i{display:block;height:100%;background:var(--ok);width:0;transition:width .4s}
[hidden]{display:none!important}
</style>
<aside><div class="brand"><img id="kipimg" src="kip.png" alt="" onerror="this.remove()">Kip Hub</div>
<div class="watch" aria-live="polite"><div class="face"><svg viewBox="0 0 120 120"><circle cx="60" cy="60" r="52" fill="none" stroke="var(--line)" stroke-width="8"/><circle id="ring" cx="60" cy="60" r="52" fill="none" stroke="var(--ok)" stroke-width="8" stroke-linecap="round" stroke-dasharray="0 327" transform="rotate(-90 60 60)"/></svg>
<div class="mid"><b id="batt">–</b><small id="battl">battery</small></div></div>
<span class="pill" id="pill"><i></i><span id="lname">Looking…</span></span><div class="facts" id="facts"></div></div>
<nav aria-label="Sections">
<button data-p="addons"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="7" height="7" rx="2"/><rect x="14" y="3" width="7" height="7" rx="2"/><rect x="3" y="14" width="7" height="7" rx="2"/><path d="M17.5 14v7M14 17.5h7"/></svg>Add-ons<span class="n" id="n_addons"></span></button>
<button data-p="plugins"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9 2v6M15 2v6M6 8h12v4a6 6 0 0 1-12 0zM12 18v4"/></svg>Plugins<span class="n" id="n_plugins"></span></button>
<button data-p="music"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>Music<span class="n" id="n_music"></span></button>
<button data-p="podcasts"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="11" r="2"/><path d="M8.6 14.4a5 5 0 1 1 6.8 0M5.8 17.2a9 9 0 1 1 12.4 0M12 13v8"/></svg>Podcasts<span class="n" id="n_pods"></span></button>
<button data-p="listening"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 18v-6a9 9 0 0 1 18 0v6"/><path d="M21 19a2 2 0 0 1-2 2h-1v-6h3zM3 19a2 2 0 0 0 2 2h1v-6H3z"/></svg>Listening</button>
<button data-p="watch"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="6"/><path d="M9 6.5 9.5 2h5l.5 4.5M9 17.5 9.5 22h5l.5-4.5M12 10v2l1 1"/></svg>Watch &amp; setup</button>
</nav><div class="foot">Passwords go straight to the watch and are never saved on this Mac. Kip keeps only each service's token.</div></aside>
<main>
<section id="p_addons" hidden><h1>Add-ons</h1><p class="lede">Apps and accounts for your watch. Install one, then use its gear to sign in: Kip signs in for you, so you never type on the watch.</p>
<div class="banner" id="scan"><svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="var(--go)" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 2v6M8 8h8v5a4 4 0 0 1-8 0zM12 17v5"/></svg><div class="t"><b id="scant">Looking for the watch…</b><span id="scans"></span></div><button class="btn ghost" id="rescan">Check again</button></div>
<div class="grid" id="addons"></div></section>
<section id="p_plugins" hidden><h1>Plugins</h1><p class="lede">What Kip does on the watch. Switches take effect right away, over the cable or Wi-Fi.</p><div class="grid" id="plugins"></div></section>
<section id="p_music" hidden><h1>Music</h1><p class="lede">Pick the playlists, albums and artists Kip keeps on the watch, so they play with no connection. Playlists stay in step as you change them in Jellyfin.</p>
<div id="mu_err" class="banner" hidden><div class="t"><b>Music isn't available</b><span id="mu_errt"></span></div><button class="btn ghost" id="mu_retry">Try again</button></div>
<div id="mu_body" hidden><div class="panel"><div class="prow"><div class="t"><b>Only on Wi-Fi</b><small>Keeps downloads off the watch's mobile data</small></div><label class="switch"><input type="checkbox" id="mu_wifi" aria-label="Only on Wi-Fi"><span></span></label></div>
<div class="prow"><div class="t"><b id="mu_last">Not checked yet</b><small id="mu_lastw"></small><div class="bar" id="mu_bar" hidden><i></i></div></div><button class="btn" id="mu_sync">Download now</button></div></div>
<h2 id="mu_keph">On the watch</h2><div class="panel plist" id="mu_kept"></div>
<div class="row" style="margin:26px 0 12px;gap:6px"><div class="tabs" id="mu_tabs"><button data-t="playlists" aria-pressed="true">Playlists</button><button data-t="albums">Albums</button><button data-t="artists">Artists</button></div><span style="flex:1"></span><input id="mu_q" placeholder="Find" style="max-width:260px"></div>
<div class="covers" id="mu_grid"></div><div class="row" style="margin-top:20px"><span style="flex:1"></span><button class="btn danger" id="mu_delall">Remove all music from the watch</button></div></div>
<p class="empty" id="mu_wait">Asking the watch for your library…</p></section>
<section id="p_podcasts" hidden><h1>Podcasts</h1><p class="lede">Which shows Kip downloads to the watch, how many episodes of each, and what's on it now. Changes save as you make them.</p>
<div id="pod_err" class="banner" hidden><div class="t"><b>Podcasts aren't available</b><span id="pod_errt"></span></div><button class="btn ghost" id="pod_retry">Try again</button></div>
<div id="pod_body" hidden><div class="panel"><div class="prow"><div class="t"><b>Only on Wi-Fi</b><small>Keeps downloads off the watch's mobile data</small></div><label class="switch"><input type="checkbox" id="pod_wifi" aria-label="Only on Wi-Fi"><span></span></label></div>
<div class="prow"><div class="t"><b>Up Next</b><small>Also download the first 5 episodes in your Up Next</small></div><label class="switch"><input type="checkbox" id="pod_upnext" aria-label="Up Next"><span></span></label></div>
<div class="prow"><div class="t"><b>Episodes per show</b><small>The newest unplayed ones. A show can have its own number below</small></div><select id="pod_keep" class="mini"></select></div>
<div class="prow"><div class="t"><b id="pod_last">Not checked yet</b><small id="pod_lastw"></small></div><button class="btn" id="pod_sync">Download now</button></div></div>
<h2 id="pod_showsh">Your shows</h2><div class="row" style="margin-bottom:12px"><input id="pod_q" placeholder="Find a show" style="max-width:320px"><span style="flex:1"></span><button class="btn link" id="pod_alloff">Turn all off</button></div>
<div class="panel plist" id="pod_shows"></div>
<h2 id="pod_eph">On the watch</h2><div class="panel plist" id="pod_eps"></div><div class="row"><span style="flex:1"></span><button class="btn danger" id="pod_delall">Delete all downloads</button></div></div>
<p class="empty" id="pod_wait">Asking the watch…</p></section>
<section id="p_listening" hidden><h1>Listening</h1><p class="lede">What Kip has synced from your add-ons, and what's downloaded on the watch.</p>
<div class="panel"><table id="sync"></table></div><div class="panel"><table id="dl"></table></div></section>
<section id="p_watch" hidden><h1>Watch &amp; setup</h1><p class="lede">Wi-Fi, your Muse token and the first-time setup. Each part saves on its own.</p>
<div class="two"><div class="panel"><b>Wi-Fi</b><label for="wifi">Network</label><select id="wifi"><option value="">Looking for networks…</option></select>
<button type="button" class="btn link" id="again">Look again</button><div id="other" hidden><label for="name">Network name</label><input id="name" autocapitalize="off" spellcheck="false"></div>
<label for="wifi_password">Password</label><input id="wifi_password" type="password" autocomplete="off"><div class="row" style="margin-top:14px"><button class="btn" id="joinwifi">Join</button></div></div>
<div class="panel"><b>Muse</b><label for="token">Muse SDK token</label><input id="token" type="password" autocomplete="off"><span class="hint">From gadgets.muse.ai, under SDK tokens.</span>
<div class="row" style="margin-top:14px"><button class="btn" id="savetoken">Save token</button></div></div>
<div class="panel"><b>Google account</b> <span class="need">· needs the cable</span><p class="what" style="margin:6px 0 12px">For Play Store apps. None of the add-ons need it, and Google's sign-in page may not load on the watch.</p>
<div class="state" id="gstate"><i class="d"></i><span>Not checked</span></div><div class="row" style="margin-top:12px"><button class="btn ghost" id="google">Sign in on the watch</button></div></div>
<div class="panel"><b>Full setup</b> <span class="need">· needs the cable</span><p class="what" style="margin:6px 0 12px">For a new or reset watch: installs Kip, makes it the device owner, joins the Wi-Fi above, saves the token and pairs Muse.</p>
<button class="btn" id="full">Run full setup</button></div></div></section>
</main>
<dialog id="sheet"><div class="dh"><div class="icon" id="s_icon"></div><div><b id="s_name"></b><small id="s_kind"></small></div><button class="x" id="s_x" aria-label="Close">×</button></div>
<div class="db"><div class="state" id="s_state"><i class="d"></i><span></span></div>
<h3>Sign in</h3><form id="s_form" autocomplete="off"></form>
<button class="btn ghost wide" id="s_pods" style="margin-top:14px" hidden>Shows and downloads →</button><h3>About</h3><p class="what" id="s_what"></p><div class="meta" id="s_meta" style="margin-top:10px"></div>
<div class="row" style="margin-top:16px"><button class="btn ghost" id="s_open">Open on the watch</button><span style="flex:1"></span><button class="btn link" id="s_out">Sign Kip out</button></div></div></dialog>
<dialog id="ask"><div class="db" style="padding-top:22px"><b id="a_t" style="font-size:18px"></b><p class="what" id="a_b" style="margin:8px 0 18px"></p><div class="row" style="justify-content:flex-end"><button class="btn ghost" id="a_no">Cancel</button><button class="btn" id="a_yes"></button></div></div></dialog>
<div id="dock"><div id="job" hidden><header><span class="spin" id="jspin"></span><b id="jt"></b><span class="need" id="jtoggle">Details</span></header><div class="say" id="jsay" hidden></div><pre id="jlog"></pre></div></div>
<script>
const $=i=>document.getElementById(i),K="__KEY__",P=__PLUGINS__,A=__ADDONS__;
const api=(p,o)=>fetch("/"+K+"/"+p,o).then(r=>r.json()),post=(p,b)=>api(p,{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(b)});
const el=(t,a={},...kids)=>{const e=document.createElement(t);for(const[k,v]of Object.entries(a))k==="class"?e.className=v:k.startsWith("on")?e[k]=v:e.setAttribute(k,v);e.append(...kids.filter(x=>x!=null));return e};
const svg=s=>{const t=document.createElement("template");t.innerHTML=s.trim();return t.content.firstChild};
const I=d=>'<svg width="28" height="28" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">'+d+'</svg>';
const ICON={jellify:I('<path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/>'),
 audiobookshelf:I('<path d="M2 4h6a4 4 0 0 1 4 4v13a3 3 0 0 0-3-3H2zM22 4h-6a4 4 0 0 0-4 4v13a3 3 0 0 1 3-3h7z"/>'),
 pocketcasts:I('<circle cx="12" cy="11" r="2"/><path d="M8.6 14.4a5 5 0 1 1 6.8 0M5.8 17.2a9 9 0 1 1 12.4 0M12 13v8"/>'),
 signal:I('<path d="M21 12a8 8 0 0 1-11.8 7L4 20l1.1-4.6A8 8 0 1 1 21 12z"/>'),whatsapp:I('<path d="M21 11.5a8.4 8.4 0 0 1-12.3 7.5L3 21l2-5.6A8.4 8.4 0 1 1 21 11.5z"/><path d="M9 9.5c.5 2.5 2.5 4.5 5 5"/>'),
 twofa:I('<rect x="4" y="11" width="16" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/>'),lights:I('<path d="M9 18h6M10 22h4M12 2a7 7 0 0 0-4 12.7V17h8v-2.3A7 7 0 0 0 12 2z"/>'),
 listening:I('<path d="M3 18v-6a9 9 0 0 1 18 0v6"/><path d="M21 19a2 2 0 0 1-2 2h-1v-6h3zM3 19a2 2 0 0 0 2 2h1v-6H3z"/>'),timers:I('<circle cx="12" cy="13" r="8"/><path d="M12 9v4l2 2M9 2h6"/>'),
 picklebos:I('<rect x="5" y="2" width="10" height="12" rx="5"/><path d="M10 14v4l-2 4"/><circle cx="18" cy="18" r="2.5"/>')};
const TINT={jellify:["#8a4dff","#2c9cff"],audiobookshelf:["#ff7a3d","#f5b240"],pocketcasts:["#f43e37","#ff6b8a"],signal:["#3a76f0","#5b95ff"],whatsapp:["#1fae5b","#3fd17f"],twofa:["#5c6470","#8b95a3"],lights:["#f0a020","#ffd04d"],listening:["#e0479e","#ff7ab8"],timers:["#1b9aaa","#40c4d0"],picklebos:["#7fb800","#c6e83a"]};
const GEAR='<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></svg>';
const tile=(id,big)=>{const[c1,c2]=TINT[id]||["#888","#aaa"],d=el("div",{class:"icon",style:`background:linear-gradient(135deg,${c1},${c2});--c1:${c1}`});d.append(svg(ICON[id]));return d};
let H={link:null,addons:{},plugins:{},status:{},listening:{}},pending={},job=null,openId=null,page=null;
function toast(msg,bad){if(!msg)return;const t=el("div",{class:"toast"+(bad?" bad":"")},msg);$("dock").prepend(t);setTimeout(()=>t.remove(),bad?7000:4000)}
function ask(title,body,yes){return new Promise(res=>{$("a_t").textContent=title;$("a_b").textContent=body;$("a_yes").textContent=yes;const d=$("ask");
 $("a_yes").onclick=()=>{d.close();res(true)};$("a_no").onclick=()=>{d.close();res(false)};d.onclose=()=>res(false);d.showModal()})}
async function act(b){let r;try{r=await post("act",b)}catch(e){r={ok:false,msg:"The hub was closed. Open Kip Hub again."}}
 if(r.job)watchJob();else toast(r.msg,!r.ok);return r}
// --- pages
function go(p){page=p;for(const s of document.querySelectorAll("main>section"))s.hidden=s.id!=="p_"+p;for(const b of document.querySelectorAll("nav button"))b.toggleAttribute("aria-current",b.dataset.p===p),b.dataset.p===p&&b.setAttribute("aria-current","page");
 if(p==="watch"&&!looked)look();if(p==="podcasts")loadPods();if(p==="music")loadMusic();history.replaceState(null,"","#"+p)}
for(const b of document.querySelectorAll("nav button"))b.onclick=()=>go(b.dataset.p);
// --- add-on cards
function addonView(a){const s=H.addons[a.id]||{},usb=H.link==="usb",busy=pending[a.id]||(job&&job.addon===a.id&&job.state==="running");
 const chips=[];if(!H.link)chips.push(el("span",{class:"chip"},"Watch not connected"));
 else{chips.push(s.app?el("span",{class:"chip ok"},"✓ On the watch"):el("span",{class:"chip"},"Not installed"));
  if(s.signed_in===true)chips.push(el("span",{class:"chip ok"},"✓ Signed in"+(s.account&&s.account.user?" as "+s.account.user:"")));
  else if(s.signed_in===false&&s.app)chips.push(el("span",{class:"chip warn",onclick:()=>sheet(a.id)},"Sign in needed"));
  if(s.app_signed_in===false)chips.push(el("span",{class:"chip warn",onclick:()=>sheet(a.id)},"App not signed in"))}
 const main=busy?el("button",{class:"btn ghost",disabled:""},el("span",{class:"spin"})," ",pending[a.id]||(job&&job.label?job.label.split(" ")[0]+"…":"Working…"))
  :s.app?el("button",{class:"btn danger",onclick:()=>uninstall(a)},"Uninstall"):el("button",{class:"btn",onclick:()=>install(a)},"Install");
 if(!H.link||(s.app&&!usb&&!busy))main.disabled=true;
 const need=s.app&&H.link&&!usb?el("span",{class:"need"},"Uninstall needs the cable"):null;
 const gear=el("button",{class:"gear","aria-label":a.name+" settings",title:"Settings and sign-in",onclick:()=>sheet(a.id)});gear.append(svg(GEAR));
 const c=el("article",{class:"card"+(s.app||s.signed_in?"":" off")},el("div",{class:"top"},tile(a.id),el("div",{class:"t"},el("b",{},a.name),el("small",{},a.kind+" · "+a.app+" app"+(a.store?" · Google Play":""))),gear),
  el("p",{class:"what"},a.what),el("div",{class:"chips"},...chips),el("div",{class:"row"},main,need));
 if(busy)c.append(el("div",{class:"busy"}));return c}
function renderAddons(){$("addons").replaceChildren(...A.map(addonView));
 const on=A.filter(a=>(H.addons[a.id]||{}).app).length,inn=A.filter(a=>(H.addons[a.id]||{}).signed_in).length;$("n_addons").textContent=H.link?on+"/"+A.length:"";
 $("scant").textContent=H.link==="usb"?"Checked over the cable":H.link==="wifi"?"Checked over Wi-Fi":"Watch not found";
 $("scans").textContent=H.link?`${on} of ${A.length} installed, ${inn} signed in. `+(H.link==="usb"?"The hub looked at the watch's apps and accounts itself.":"Plug in the cable to uninstall, or to sign the apps themselves in."):(H.remembered?"Is the watch on and on Wi-Fi? Or put it on the cradle.":"Put the watch on the cradle and plug it straight into this Mac.");
 if(openId)fillState(openId)}
async function install(a){pending[a.id]="Installing…";renderAddons();const r=await act({do:"install",id:a.id});
 if(!r.ok){delete pending[a.id];renderAddons();return}
 if(r.job){delete pending[a.id];renderAddons();return}
 const t0=Date.now();(function wait(){if((H.addons[a.id]||{}).app||Date.now()-t0>240000){delete pending[a.id];renderAddons();if(!(H.addons[a.id]||{}).app)toast(a.app+" didn't arrive. Is the watch on Wi-Fi?",true);else{toast(a.app+" is on the watch. Now sign in.");sheet(a.id)}return}setTimeout(wait,3000)})()}
async function uninstall(a){if(!await ask("Uninstall "+a.app+"?",`Removes the ${a.app} app from the watch and signs Kip out of ${a.name}. Downloads stay until Kip cleans them up. You can install it again any time.`,"Uninstall"))return;
 pending[a.id]="Removing…";renderAddons();await act({do:"uninstall",id:a.id});delete pending[a.id];refresh()}
// --- settings sheet
function sheet(id){const a=A.find(x=>x.id===id);openId=id;$("s_icon").replaceWith(Object.assign(tile(id),{id:"s_icon"}));$("s_name").textContent=a.name;$("s_kind").textContent=a.kind+" · "+a.app+" app";
 $("s_what").textContent=a.what;const s=H.addons[id]||{},acct=s.account||{};
 const f=$("s_form");f.replaceChildren();for(const[k,label,kind,ph]of a.fields){const i=el("input",{id:"f_"+k,name:k,type:kind==="password"?"password":kind==="email"?"email":"text",placeholder:ph,autocomplete:"off",autocapitalize:"off",spellcheck:"false"});
  i.value=k.endsWith("url")?acct.server||"":kind!=="password"?acct.user||"":"";f.append(el("label",{for:"f_"+k},label),kind==="password"?pw(i,label):i)}
 f.append(el("span",{class:"hint"},a.hint));
 if(!a.fields.length){f.onsubmit=e=>e.preventDefault();$("s_meta").replaceChildren(el("span",{},"Comes from"),el("span",{},a.source),el("span",{},"On the watch as"),el("span",{},a.pkg));
  $("s_open").onclick=()=>act({do:"open",id});$("s_pods").hidden=true;$("s_out").hidden=true;fillState(id);$("sheet").showModal();return}
 const both=el("label",{class:"check"},el("input",{type:"checkbox",id:"f_app",checked:""}),el("span",{},`Also sign the ${a.app} app in on the watch. Needs the cable; the hub taps through its screens for you.`));f.append(both);
 const sub=el("button",{class:"btn wide",type:"submit",id:"f_go",style:"margin-top:16px"},"Sign in");f.append(sub);
 f.onsubmit=async e=>{e.preventDefault();const b={do:"signin",id,app_too:$("f_app").checked&&!$("f_app").disabled};for(const[k]of a.fields)b[k]=$("f_"+k).value;
  sub.disabled=true;sub.replaceChildren(el("span",{class:"spin"})," Signing in…");const r=await act(b);sub.disabled=false;sub.textContent="Sign in";
  for(const[k,,kind]of a.fields)if(kind==="password")$("f_"+k).value="";if(r.ok){refresh();if(!r.job)setTimeout(()=>$("sheet").close(),600)}};
 $("s_meta").replaceChildren(el("span",{},"Comes from"),el("span",{},a.source),el("span",{},"On the watch as"),el("span",{},a.pkg));
 $("s_open").onclick=()=>act({do:"open",id});$("s_pods").hidden=id!=="pocketcasts";$("s_pods").onclick=()=>{$("sheet").close();go("podcasts")};$("s_out").onclick=async()=>{if(await ask("Sign Kip out of "+a.name+"?","Kip forgets its token for "+a.name+". The "+a.app+" app keeps its own sign-in.","Sign out")){await act({do:"signout",id});refresh()}};
 fillState(id);$("sheet").showModal()}
function fillState(id){const a=A.find(x=>x.id===id),s=H.addons[id]||{},st=$("s_state"),usb=H.link==="usb",acct=s.account||{};
 let cls="",txt;if(!H.link)txt="The watch isn't connected, so sign-in is off for now.";else if(s.signed_in){cls="ok";txt="Kip is signed in"+(acct.server?" to "+acct.server:"")+(acct.user?" as "+acct.user:"")+"."}
 else if(s.signed_in===false){cls="warn";txt="Kip isn't signed in to "+a.name+" yet."}else if(!a.fields.length)txt=s.app?a.app+" signs in on the watch: press Open on the watch.":"Install "+a.app+" first.";else txt="Update Kip to see whether it's signed in.";
 if(s.app_signed_in===true)txt+=" The app is signed in too.";else if(s.app_signed_in===false)txt+=" The app isn't signed in.";
 st.className="state "+cls;st.querySelector("span").textContent=txt;$("s_out").hidden=!s.signed_in;$("s_open").disabled=!H.link||!s.app;
 const app=$("f_app");if(app){app.disabled=!usb||!s.app;app.parentElement.style.opacity=app.disabled?.55:1;if(app.disabled)app.checked=false}
 for(const i of $("s_form").querySelectorAll("input:not([type=checkbox]),button"))i.disabled=!H.link||(job&&job.state==="running")}
$("s_x").onclick=()=>$("sheet").close();$("sheet").onclose=()=>{openId=null;for(const i of $("s_form").querySelectorAll("input[type=password]"))i.value=""};
$("sheet").onclick=e=>{if(e.target===$("sheet"))$("sheet").close()};
function pw(i,name){const w=el("div",{class:"pw"}),b=el("button",{type:"button"});const set=s=>{i.type=s?"text":"password";b.textContent=s?"Hide":"Show";b.setAttribute("aria-label",(s?"Hide ":"Show ")+name)};
 b.onclick=()=>set(i.type==="password");set(false);w.append(i,b);return w}
// --- plugins
function renderPlugins(){const on=P.filter(p=>H.plugins[p[0]]).length;$("n_plugins").textContent=Object.keys(H.plugins).length?on+"/"+P.length:"";
 $("plugins").replaceChildren(...P.map(([id,name,what,todo])=>{const known=id in H.plugins,inp=el("input",{type:"checkbox","aria-label":name});inp.checked=!!H.plugins[id];inp.disabled=!known;
  inp.onchange=async()=>{const r=await act({do:"plugin",id,on:inp.checked});if(r.plugins)H.plugins=r.plugins;else inp.checked=!inp.checked;renderPlugins()};
  const top=el("div",{class:"top"},tile(id),el("div",{class:"t"},el("b",{},name),el("small",{},what)),el("label",{class:"switch",style:"margin:0"},inp,el("span")));
  const c=el("article",{class:"card"+(H.plugins[id]?"":" off")},top);if(todo&&H.plugins[id])c.append(el("p",{class:"what"},todo));
  if(id==="lights"){const g=el("button",{class:"btn ghost",onclick:tplink},"TP-Link login…");c.append(el("div",{class:"row"},g,el("span",{class:"need"},"Only for lights away from home")))}
  return c}))}
async function tplink(){const d=$("sheet");openId=null;$("s_icon").replaceWith(Object.assign(tile("lights"),{id:"s_icon"}));$("s_name").textContent="Lights";$("s_kind").textContent="TP-Link Kasa and Tapo";
 $("s_state").className="state";$("s_state").querySelector("span").textContent="On home Wi-Fi the lights work without this.";
 const f=$("s_form"),u=el("input",{id:"tu",type:"email",autocomplete:"off",autocapitalize:"off",spellcheck:"false"}),p=el("input",{id:"tp",type:"password",autocomplete:"off"});
 f.replaceChildren(el("label",{for:"tu"},"TP-Link ID email"),u,el("label",{for:"tp"},"Password"),pw(p,"Password"),el("span",{class:"hint"},"The email and password you use in the Kasa or Tapo app. To see which email, open Kasa and tap Me."),el("button",{class:"btn wide",type:"submit",style:"margin-top:16px"},"Save login"));
 f.onsubmit=async e=>{e.preventDefault();const r=await act({do:"tplink",tplink_user:u.value.trim(),tplink_password:p.value});p.value="";if(r.ok)d.close()};
 $("s_what").textContent="Lets Kip control your plugs and bulbs through TP-Link's cloud when you're away from home.";$("s_meta").replaceChildren();$("s_open").hidden=true;$("s_pods").hidden=true;$("s_out").hidden=true;d.showModal();d.addEventListener("close",()=>$("s_open").hidden=false,{once:true})}
// --- listening
function ago(ms){ms=+ms;if(ms<0)return"not signed in";if(!ms)return"never";const m=Math.round((Date.now()-ms)/60000);return m<1?"just now":m<60?m+" min ago":m<1440?Math.round(m/60)+" h ago":Math.round(m/1440)+" days ago"}
function renderListening(){const l=H.listening||{},t=$("sync"),d=$("dl");if(!("music" in l)){t.replaceChildren(el("tr",{},el("td",{class:"empty"},H.link?"Update Kip to see this.":"Connect the watch to see this.")));d.replaceChildren();return}
 t.replaceChildren(...[["music","Jellyfin music"],["books","Audiobookshelf"],["podcasts","Pocket Casts"]].map(([k,n])=>el("tr",{},el("td",{},n),el("td",{},+l[k]<0?"not signed in":"synced "+ago(l[k])))));
 const rows=[["Episodes on the watch",(l.episodes||0)+" ("+(l.mb||0)+" MB)"],["Auto-download",(+l.auto?l.auto+" shows":"off")+(l.upnext==="true"?" + Up Next":"")],["Keeps",(l.keep||2)+" per show"+(l.wifionly==="true"?", Wi-Fi only":"")],["Last checked",ago(l.checked)]];
 if(l.last)rows.push(["Last played",l.last+" ("+ago(l.lastat)+")"]);d.replaceChildren(...rows.map(([a,b])=>el("tr",{},el("td",{},a),el("td",{},b))))}
// --- watch page
let looked=false;
async function look(){looked=true;const s=$("wifi");s.replaceChildren(new Option("Looking for networks…",""));$("again").disabled=true;let r={watch:false,networks:[]};try{r=await api("networks")}catch(e){}$("again").disabled=false;
 s.replaceChildren(new Option(r.watch?"Choose a network":"Needs the cable to list networks",""));for(const n of r.networks){const o=new Option(n.name+(n.supported?(n.secure?"":" (open)"):" (needs a username, join on the watch)"),n.name);o.disabled=!n.supported;s.add(o)}
 s.add(new Option("Other network…","\u0000"));pickNet()}
function pickNet(){$("other").hidden=$("wifi").value!=="\u0000"}$("wifi").onchange=pickNet;$("again").onclick=look;
const netName=()=>$("wifi").value==="\u0000"?$("name").value:$("wifi").value;
$("joinwifi").onclick=async()=>{if(!netName())return toast("Choose a network first.",true);await act({do:"wifi",wifi:netName(),wifi_password:$("wifi_password").value});$("wifi_password").value=""};
$("savetoken").onclick=async()=>{const r=await act({do:"token",token:$("token").value});if(r.ok)$("token").value=""};
$("google").onclick=()=>act({do:"google"});
$("full").onclick=async()=>{const w=netName();if(!w&&!await ask("No Wi-Fi network chosen","The watch won't join Wi-Fi during setup. You can join one later here.","Continue"))return;
 const b={wifi:w,wifi_password:$("wifi_password").value,token:$("token").value,plugins:P.map(([id])=>id+"=1").join(","),addons:""};
 try{await post("start",b)}catch(e){return toast("The hub was closed. Open Kip Hub again.",true)}$("wifi_password").value=$("token").value="";watchJob()};
for(const i of ["wifi_password","token"]){const x=$(i);const w=pw(x.cloneNode(),x.previousElementSibling.textContent);x.replaceWith(w)}
// --- background jobs (setup.sh)
let jobOpen=false;$("job").querySelector("header").onclick=()=>{jobOpen=!jobOpen;$("job").classList.toggle("small",!jobOpen);$("jtoggle").textContent=jobOpen?"Hide":"Details"};
async function watchJob(){let r;try{r=await api("progress")}catch(e){return}job=r;const j=$("job");if(r.state==="idle"){j.hidden=true;return}j.hidden=false;j.classList.toggle("small",!jobOpen);
 $("jt").textContent=r.state==="running"?(r.label||"Working")+"…":r.state==="done"?(r.label||"Setup")+": finished":(r.label||"Setup")+": stopped";$("jspin").hidden=r.state!=="running";$("jlog").textContent=r.log.trim();$("jlog").scrollTop=1e9;
 let say="";if(r.state==="running"){if(/Waiting for the Muse app/.test(r.log))say="Now add the watch in the Muse app";
  if(/Sign in to your Google account on the watch now/.test(r.log)&&!/Signed in to Google/.test(r.log.split("Sign in to your Google")[1]||""))say="Now sign in to Google on the watch"}
 else if(r.state==="failed"){say="The last lines say why.";jobOpen=true;j.classList.remove("small")}
 else{const warn=(r.log.match(/^\s*! .*$/m)||[""])[0].replace(/^\s*! /,"");say=warn}
 $("jsay").hidden=!say;$("jsay").textContent=say;renderAddons();
 if(r.state==="running")setTimeout(watchJob,1000);else{refresh();setTimeout(()=>{if(job&&job.state!=="running"&&!jobOpen)j.hidden=true},15000)}}
// --- music
let MU=null,muTab="playlists";
const NOTE='<svg width="34" height="34" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>';
async function loadMusic(keptOnly){if(keptOnly&&!MU)keptOnly=false;$("mu_wait").hidden=!!MU;let r;try{r=await api(keptOnly?"music?kept=1":"music")}catch(e){r={error:"The hub was closed. Open Kip Hub again."}}
 $("mu_wait").hidden=true;if(keptOnly&&r.error)return;$("mu_err").hidden=!r.error;$("mu_errt").textContent=r.error||"";$("mu_body").hidden=!!r.error;if(r.error){MU=null;return}
 MU=keptOnly?{...MU,...r,playlists:MU.playlists,albums:MU.albums,artists:MU.artists,libraryKnown:MU.libraryKnown}:r;renderMusic();if(r.running)setTimeout(()=>{if(page==="music")loadMusic(true)},4000)}
$("mu_retry").onclick=()=>loadMusic();
async function muSet(o){const r=await post("act",{do:"musicset",set:JSON.stringify(o)}).catch(()=>({ok:false,msg:"The hub was closed."}));if(!r.ok)toast(r.msg,true);return r.ok}
const kind=id=>id.split(":")[0];
function cover(e,big){const d=el("div",{class:"im"});if(e.image){const i=el("img",{src:e.image,alt:"",loading:"lazy"});i.onerror=()=>{i.remove();d.append(svg(NOTE))};d.append(i)}else d.append(svg(NOTE));return d}
async function keep(e,on){const was=MU.kept.find(k=>k.id===e.id);if(on&&!was)MU.kept.push({...e,songs:0});if(!on)MU.kept=MU.kept.filter(k=>k.id!==e.id);renderMusic();
 if(!await muSet({auto:{[e.id]:{on,title:e.title,sub:e.sub,image:e.image}},sync:true})){loadMusic();return}
 toast(on?e.title+" is downloading to the watch":e.title+" is coming off the watch");MU.running=true;renderMusic();setTimeout(()=>loadMusic(true),3000)}
function renderMusic(){const m=MU;if(!m)return;$("mu_wifi").checked=m.wifiOnly;
 $("mu_last").textContent=m.running?(m.of?"Downloading "+m.done+" of "+m.of+" songs":"Checking your music…"):m.last||"Not checked yet";
 $("mu_lastw").textContent=m.songs+" songs, "+m.mb+" MB on the watch"+(m.lastAt?" · last checked "+ago(m.lastAt):"");
 $("mu_bar").hidden=!(m.running&&m.of);$("mu_bar").firstChild.style.width=(m.of?100*m.done/m.of:0)+"%";$("mu_sync").disabled=m.running;$("mu_delall").disabled=!m.songs&&!m.kept.length;
 $("n_music").textContent=m.kept.length?String(m.kept.length):"";$("mu_keph").textContent="On the watch · "+m.kept.length+(m.kept.length===1?" collection":" collections");
 const name={playlist:"Playlist",album:"Album",artist:"Artist"};
 $("mu_kept").replaceChildren(...(m.kept.length?m.kept.map(k=>{const im=el("img",{class:"art",src:k.image||"",alt:""});im.onerror=()=>im.style.visibility="hidden";
  return el("div",{class:"prow"},im,el("div",{class:"t"},el("b",{},k.title),el("small",{},[name[kind(k.id)]||"",k.sub,k.songs?k.songs+" songs downloaded":"waiting to download"].filter(Boolean).join(" · "))),
   sw(true,"Keep "+k.title,i=>keep(k,i.checked)))}):[el("p",{class:"empty"},"Nothing yet. Pick some below.")]));
 for(const b of $("mu_tabs").children)b.setAttribute("aria-pressed",b.dataset.t===muTab);
 const on=new Set(m.kept.map(k=>k.id)),q=$("mu_q").value.trim().toLowerCase(),list=(m[muTab]||[]).filter(e=>!q||(e.title+" "+e.sub).toLowerCase().includes(q));
 $("mu_grid").replaceChildren(...(list.length?list.slice(0,600).map(e=>{const c=el("button",{class:"cov"+(on.has(e.id)?" on":""),"aria-pressed":on.has(e.id),title:on.has(e.id)?"On the watch. Click to remove":"Click to keep on the watch"},
  cover(e),el("span",{class:"tick"},on.has(e.id)?"✓":"+"),el("b",{},e.title),el("small",{},e.sub||" "));c.onclick=()=>keep(e,!on.has(e.id));return c})
  :[el("p",{class:"empty"},q?"Nothing matches.":m.libraryKnown?"None in your library.":"Jellyfin didn't answer, so your library can't be listed. Try again in a moment.")]))}
for(const b of $("mu_tabs").children)b.onclick=()=>{muTab=b.dataset.t;renderMusic()};$("mu_q").oninput=renderMusic;
$("mu_wifi").onchange=async e=>{if(await muSet({wifiOnly:e.target.checked}))MU.wifiOnly=e.target.checked;else e.target.checked=!e.target.checked};
$("mu_sync").onclick=async()=>{if(await muSet({sync:true})){toast("Checking your music");MU.running=true;renderMusic();setTimeout(()=>loadMusic(true),3000)}};
$("mu_delall").onclick=async()=>{if(!await ask("Remove all music from the watch?","Deletes every downloaded song and turns off every playlist, album and artist. Nothing changes in Jellyfin.","Remove all"))return;if(await muSet({deleteAll:true}))loadMusic(true)};
// --- podcasts
let POD=null,podBusy=false;const KEEPS=[1,2,3,5,10];
async function loadPods(){$("pod_wait").hidden=!!POD;let r;try{r=await api("podcasts")}catch(e){r={error:"The hub was closed. Open Kip Hub again."}}
 $("pod_wait").hidden=true;$("pod_err").hidden=!r.error;$("pod_errt").textContent=r.error||"";$("pod_body").hidden=!!r.error;if(r.error){POD=null;return}POD=r;renderPods()}
$("pod_retry").onclick=loadPods;
async function podSet(o,quiet){const r=await post("act",{do:"podcastset",set:JSON.stringify(o)}).catch(()=>({ok:false,msg:"The hub was closed."}));if(!r.ok||!quiet)toast(r.msg,!r.ok);return r.ok}
const TRASH='<svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 6h18M8 6V4h8v2M6 6l1 14h10l1-14"/></svg>';
function sw(on,label,fn){const i=el("input",{type:"checkbox","aria-label":label});i.checked=on;i.onchange=()=>fn(i);return el("label",{class:"switch"},i,el("span"))}
function renderPods(){const p=POD;if(!p)return;$("pod_wifi").checked=p.wifiOnly;$("pod_upnext").checked=p.upNext;
 $("pod_keep").replaceChildren(...KEEPS.map(n=>new Option(n+(n===1?" episode":" episodes"),n)));$("pod_keep").value=p.keep;
 $("pod_last").textContent=p.running?"Downloading…":p.last?p.last:"Not checked yet";$("pod_lastw").textContent=p.lastAt?"Last checked "+ago(p.lastAt)+" · "+p.mb+" MB on the watch":p.mb+" MB on the watch";$("pod_sync").disabled=p.running;
 const auto=p.shows.filter(x=>x.auto).length;$("n_pods").textContent=p.showsKnown?auto+"/"+p.shows.length:"";$("pod_showsh").textContent="Your shows · auto-downloading "+auto+" of "+p.shows.length;
 const q=$("pod_q").value.trim().toLowerCase(),list=p.shows.filter(x=>!q||(x.title+" "+x.author).toLowerCase().includes(q));
 $("pod_shows").replaceChildren(...(!p.showsKnown?[el("p",{class:"empty"},"Pocket Casts didn't answer, so your shows can't be listed. Try again in a moment.")]:list.length?list.map(x=>{
  const k=el("select",{class:"mini","aria-label":"Episodes of "+x.title});k.append(new Option("Default ("+p.keep+")",0),...KEEPS.map(n=>new Option(String(n),n)));k.value=x.own?x.keep:0;k.disabled=!x.auto;
  k.onchange=async()=>{const n=+k.value;if(await podSet({keep:{[x.uuid]:n}},true)){x.own=n>0;x.keep=n||p.keep;toast(x.title+": keeps "+(n||"the default"))}};
  const img=el("img",{class:"art",src:x.image,alt:"",loading:"lazy"});img.onerror=()=>img.style.visibility="hidden";
  return el("div",{class:"prow"},img,el("div",{class:"t"},el("b",{},x.title),el("small",{},x.author)),k,sw(x.auto,"Auto-download "+x.title,async i=>{if(await podSet({auto:{[x.uuid]:i.checked}},true)){x.auto=i.checked;renderPods()}else i.checked=!i.checked}))})
  :[el("p",{class:"empty"},q?"No show matches.":"No shows yet. Subscribe in Pocket Casts.")]));
 $("pod_eph").textContent="On the watch · "+p.episodes.length+(p.episodes.length===1?" episode":" episodes");$("pod_delall").disabled=!p.episodes.length;
 $("pod_eps").replaceChildren(...(p.episodes.length?p.episodes.map(e=>{const t=el("button",{class:"trash","aria-label":"Delete "+e.title,title:"Delete from the watch"});t.append(svg(TRASH));
  t.onclick=async()=>{const r=await act({do:"podcastdelete",id:e.uuid});if(r.ok){p.episodes=p.episodes.filter(x=>x!==e);p.mb=Math.max(0,p.mb-e.mb);renderPods()}};
  const left=e.durationMs?Math.max(0,Math.round((e.durationMs-e.playedMs)/60000))+" min left":"";const img=el("img",{class:"art",src:"https://static.pocketcasts.com/discover/images/400/"+e.podcast+".jpg",alt:"",loading:"lazy"});img.onerror=()=>img.style.visibility="hidden";
  return el("div",{class:"prow"},img,el("div",{class:"t"},el("b",{},e.title),el("small",{},[e.show,e.mb+" MB",left,e.manual?"kept by hand":""].filter(Boolean).join(" · "))),t)}):[el("p",{class:"empty"},"Nothing downloaded yet.")]))}
$("pod_q").oninput=renderPods;
$("pod_wifi").onchange=async e=>{if(await podSet({wifiOnly:e.target.checked},true))POD.wifiOnly=e.target.checked;else e.target.checked=!e.target.checked};
$("pod_upnext").onchange=async e=>{if(await podSet({upNext:e.target.checked},true))POD.upNext=e.target.checked;else e.target.checked=!e.target.checked};
$("pod_keep").onchange=async e=>{const n=+e.target.value;if(await podSet({defaultKeep:n},true)){POD.keep=n;for(const x of POD.shows)if(!x.own)x.keep=n;renderPods();toast("Keeps "+n+" per show")}};
$("pod_sync").onclick=async()=>{if(await podSet({sync:true})){POD.running=true;renderPods();setTimeout(loadPods,8000);setTimeout(loadPods,30000)}};
$("pod_alloff").onclick=async()=>{const on=POD.shows.filter(x=>x.auto);if(!on.length)return;if(!await ask("Stop auto-downloading every show?","Episodes already on the watch stay until the next check removes them.","Turn all off"))return;
 if(await podSet({auto:Object.fromEntries(on.map(x=>[x.uuid,false]))})){for(const x of on)x.auto=false;renderPods()}};
$("pod_delall").onclick=async()=>{if(!await ask("Delete every download?","Removes all "+POD.episodes.length+" episodes from the watch. Auto-download fetches them again on its next check unless you turn shows off.","Delete all"))return;
 const r=await act({do:"podcastdelete",id:"all"});if(r.ok)loadPods()};
// --- status
async function refresh(){try{H=await api("hub")}catch(e){$("lname").textContent="Hub closed";$("facts").textContent="Open Kip Hub again.";return}
 const st=H.status||{},b=+st.battery;$("pill").className="pill "+(H.link||"");$("lname").textContent=H.link==="usb"?"Connected by cable":H.link==="wifi"?"On Wi-Fi · "+H.host:"Not connected";
 $("batt").textContent=H.link&&st.battery?b+"%":"–";$("battl").textContent=st.charging==="true"?"charging":"battery";
 $("ring").setAttribute("stroke-dasharray",(H.link&&st.battery?3.27*b:0)+" 327");$("ring").setAttribute("stroke",b<=20?"var(--bad)":b<=40?"var(--warn)":"var(--ok)");
 $("facts").textContent=H.link?(H.kip?["Kip build "+(st.build||"?"),"Muse "+(st.muse||"?").toLowerCase(),st.wifi==="true"?"on Wi-Fi":"no Wi-Fi"].join(" · "):"Kip isn't on this watch yet"):"";
 const g=(H.addons.google||{}).signed_in;$("gstate").className="state"+(g?" ok":"");$("gstate").querySelector("span").textContent=g==null?"Connect the cable to check.":g?"A Google account is on the watch.":"No Google account on the watch.";
 $("google").disabled=H.link!=="usb"||g;$("full").disabled=H.link!=="usb";$("joinwifi").disabled=$("savetoken").disabled=!H.kip;
 renderAddons();renderPlugins();renderListening();if(!page)go(location.hash.slice(1)||(H.kip?"addons":"watch"))}
$("rescan").onclick=async()=>{$("rescan").disabled=true;await refresh();$("rescan").disabled=false;toast(H.link?"Checked the watch":"Watch not found",!H.link)};
(function loop(){refresh().finally(()=>setTimeout(loop,6000))})();watchJob();
</script></html>"""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass  # never log requests

    def route(self):
        host = (self.headers.get("Host") or "").split(":")[0]
        parts = self.path.strip("/").split("/")
        if host != "127.0.0.1" or not secrets.compare_digest(parts[0].encode(), KEY.encode()):
            self.send_error(404)
            return None
        return parts[1] if len(parts) > 1 else ""

    def reply(self, body, kind="application/json"):
        data = body if isinstance(body, bytes) else body.encode()
        self.send_response(200)
        self.send_header("Content-Type", kind + ("" if kind.startswith("image/") else "; charset=utf-8"))
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("X-Frame-Options", "DENY")
        self.end_headers()
        self.wfile.write(data)

    def body(self):
        given = json.loads(self.rfile.read(min(int(self.headers.get("Content-Length") or 0), 65536)))
        if not isinstance(given, dict):
            raise ValueError
        return given

    def do_GET(self):
        r = self.route()
        if r == "":
            addons = [{k: a[k] for k in ("id", "name", "kind", "app", "pkg", "what", "source", "fields", "hint")} | {"store": bool(a.get("store"))} for a in ADDONS]
            self.reply(PAGE.replace("__KEY__", html.escape(KEY)).replace("__PLUGINS__", json.dumps(PLUGINS)).replace("__ADDONS__", json.dumps(addons)), "text/html")
        elif r == "kip.png":
            try:
                with open(os.path.expanduser("~/.opencharm/kip.png"), "rb") as f:
                    self.reply(f.read(), "image/png")
            except OSError:
                self.send_error(404)
        elif r == "networks":
            self.reply(json.dumps(networks()))
        elif r in ("music", "music?kept=1"):
            self.reply(json.dumps(music(r.endswith("kept=1"))))
        elif r == "podcasts":
            self.reply(json.dumps(podcasts()))
        elif r == "hub":
            self.reply(json.dumps(hub_status()))
        elif r == "progress":
            with lock:
                self.reply(json.dumps(run))
        elif r is not None:
            self.send_error(404)

    def do_POST(self):
        r = self.route()
        if r is None:
            return
        try:
            given = self.body()
        except (ValueError, AttributeError):
            self.send_error(400)
            return
        if r == "act":
            v = {k: (str(x).replace("\r", "").replace("\n", "") if not isinstance(x, bool) else x) for k, x in given.items() if isinstance(x, (str, bool))}
            self.reply(json.dumps(act(v)))
        elif r == "start":  # the full setup
            values = {k: str(given.get(k, "")).replace("\r", "").replace("\n", "") for k in FIELDS}
            values["addons"] = ",".join(a for a in values["addons"].split(",") if a in BY_ID or a == "google")
            self.reply(json.dumps({"ok": start_job("Full setup", values, addons_only=False)}))
        else:
            self.send_error(404)


def main():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    url = "http://127.0.0.1:%d/%s/" % (server.server_port, KEY)
    print("Setup window: " + url + "\nKeep this running until setup finishes. Press Control-C to close it.", flush=True)
    if "--no-open" not in sys.argv:
        subprocess.Popen(["open" if sys.platform == "darwin" else "xdg-open", url], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
