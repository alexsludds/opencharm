#!/usr/bin/env python3
"""Kip Hub: set up the opencharm watch, and come back any time to change its settings, logins, plugins and add-ons.

    curl -fsSL https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/setup_gui.py | python3 -

Opens a page in your browser where you pick a Wi-Fi network the watch can see and paste its password and
your Muse SDK token, then runs tools/setup.sh and shows its progress. The page is served only to this
computer, behind a one-time address. What you type is handed to setup.sh through a pipe and on to the
watch over USB: it is never saved, logged or sent anywhere else. Python standard library only.

After the first wired setup the hub also works over Wi-Fi: Kip gives it a key over USB, saved in
~/.opencharm/hub.json (readable only by you), and the hub then talks to Kip on port 8788 of the watch.
Actions that need the cable (first setup, Jellify sign-in) are marked and only run while it's connected.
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
)
# id, name, what it is, package on the watch (None: a Google account). Ids match addons() in setup.sh.
ADDONS = (
    ("google", "Google account", "Sign in on the watch, for Play Store apps. Not needed for these add-ons", None),
    ("pocketcasts", "Pocket Casts", "Podcasts, from its official GitHub releases", "au.com.shiftyjelly.pocketcasts"),
    ("audiobookshelf", "Audiobookshelf", "Audiobooks from your server", "com.audiobookshelf.app"),
    ("jellify", "Jellify", "Music from your Jellyfin server", "com.cosmonautical.jellify"),
)
lock = threading.Lock()
run = {"state": "idle", "log": ""}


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


def provider(method, arg=None):
    line = "content call --uri content://dev.opencharm.setup --method %s" % method + (" --arg %s" % arg if arg else "")
    m = re.search(r"result=(.*)}\]", adb_stdin(line))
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


def kip(method, arg=None):
    """A setup action on Kip, over USB if connected, otherwise over Wi-Fi."""
    how, _ = link()
    if how == "usb":
        return provider(method, arg)
    if how == "wifi":
        return wifi_call(method, arg, timeout=30)
    return "not connected"


def parse_kv(text):
    return dict(p.split("=", 1) for p in text.split()[1:] if "=" in p) if text.startswith("ok") else {}


def hub_status():
    how, host = link()
    if how == "usb":
        threading.Thread(target=remember_watch, daemon=True).start()
    st = parse_kv(kip("status")) if how else {}
    adds = {k: v == "1" for k, v in (p.split("=") for p in kip("addons")[3:].split(",") if "=" in p)} if how else {}
    listen = parse_kv(kip("listening")) if how else {}
    if listen.get("last"):
        try: listen["last"] = base64.b64decode(listen["last"]).decode("utf-8", "replace")
        except Exception: listen["last"] = ""
    return {"link": how, "host": host, "status": st, "addons": adds, "listening": listen, "remembered": bool(load_config().get("key"))}


def save_settings(v):
    """Applies what was filled in, over USB or Wi-Fi. Returns lines for the log."""
    out = []
    if v.get("wifi"):
        out.append("Wi-Fi: " + kip("wifi", b64(v["wifi"]) + ":" + b64(v.get("wifi_password", ""))))
    if v.get("token"):
        out.append("Muse token: " + kip("token", b64(v["token"].strip())))
    if v.get("tplink_user"):
        out.append("TP-Link login: " + kip("tplink", b64(v["tplink_user"]) + ":" + b64(v.get("tplink_password", ""))))
    if v.get("jf_url") and v.get("jf_password"):  # Kip plays music itself; it keeps only the token Jellyfin gives back
        r = kip("jellyfin", b64(v["jf_url"].strip()) + ":" + b64(v.get("jf_user", "")) + ":" + b64(v["jf_password"]))
        out.append("Music (Jellyfin): " + ("Kip signed in" if r == "ok" else r.replace("failed ", "")))
    if v.get("abs_url") and v.get("abs_password"):  # the same for audiobooks: Kip keeps the server's tokens, not the password
        r = kip("audiobookshelf", b64(v["abs_url"].strip()) + ":" + b64(v.get("abs_user", "")) + ":" + b64(v["abs_password"]))
        out.append("Audiobooks (Audiobookshelf): " + ("Kip signed in" if r == "ok" else r.replace("failed ", "")))
    if v.get("pc_email") and v.get("pc_password"):  # podcasts: Kip keeps the account's tokens, not the password
        r = kip("pocketcasts", b64(v["pc_email"].strip()) + ":" + b64(v["pc_password"]))
        out.append("Podcasts (Pocket Casts): " + ("Kip signed in" if r == "ok" else r.replace("failed ", "")))
    if v.get("plugins"):
        out.append("Plugins: " + kip("plugins", v["plugins"]).split(" ")[0])
    for a in [x for x in v.get("addons", "").split(",") if x in ("jellify", "audiobookshelf", "pocketcasts")]:
        out.append(a + ": " + kip("addon", a))
    v.clear()
    return "\n".join(out) or "Nothing to change."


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
    """Add-on ids already on the watch."""
    pkgs = set(re.findall(r"package:(\S+)", adb("pm list packages")))
    have = {a[0] for a in ADDONS if a[3] in pkgs}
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


PAGE = """<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<title>Kip Hub</title><style>
:root{color-scheme:light dark;--bg:#faf7f2;--card:#fff;--ink:#2a2520;--soft:#756c62;--line:#e2dad0;--go:#b9581a;--on:#fff}
@media(prefers-color-scheme:dark){:root{--bg:#171411;--card:#221e1a;--ink:#f3ece4;--soft:#a89d91;--line:#3a332c;--go:#f09a55;--on:#1c120a}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.5 -apple-system,system-ui,sans-serif}
main{max-width:460px;margin:40px auto;padding:0 20px}h1{font-size:26px;margin:0 0 4px}p{color:var(--soft);margin:0 0 20px}
form,#out{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:22px}
label{display:block;font-weight:600;margin:16px 0 6px}label:first-child{margin-top:0}small{display:block;color:var(--soft);margin-top:6px}
input,select{width:100%;font:inherit;padding:10px 12px;border:1px solid var(--line);border-radius:9px;background:var(--bg);color:var(--ink)}
button{font:inherit;cursor:pointer}.pw{position:relative}.pw input{padding-right:68px}.pw button{position:absolute;right:4px;top:4px;bottom:4px;min-width:56px;border:0;border-radius:7px;background:none;color:var(--go);font-size:14px;font-weight:600}.go{width:100%;margin-top:22px;padding:12px;border:0;border-radius:10px;background:var(--go);color:var(--on);font-weight:650}
.alt{background:none;color:var(--go);border:1px solid var(--go);margin-top:10px}.done{opacity:.6}.go:disabled{opacity:.5;cursor:default}.link{border:0;background:none;color:var(--go);padding:6px 0}fieldset{border:0;padding:0;margin:20px 0 0}legend{font-weight:600;padding:0;margin-bottom:2px}
.pl{display:flex;gap:12px;align-items:flex-start;font-weight:400;margin:0;padding:9px 0;border-bottom:1px solid var(--line);cursor:pointer}.pl input{width:18px;height:18px;margin:3px 0 0;accent-color:var(--go);flex:none}.pl b{font-weight:600}.pl small{margin:0}
#tplink{padding:10px 0 14px 30px;border-bottom:1px solid var(--line)}#todo ul{margin:6px 0 0;padding-left:20px}#todo li{margin:4px 0}
pre{white-space:pre-wrap;overflow-wrap:anywhere;font:13px/1.55 ui-monospace,Menlo,monospace;margin:12px 0 0}:focus-visible{outline:2px solid var(--go);outline-offset:2px}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:16px 22px;margin-bottom:16px}.card b{font-weight:650}.dot{display:inline-block;width:9px;height:9px;border-radius:50%;margin-right:7px;background:#999}.dot.usb,.dot.wifi{background:#3a9a4a}
.tag{display:inline-block;font-size:12px;font-weight:600;color:var(--soft);border:1px solid var(--line);border-radius:6px;padding:0 6px;margin-left:6px;vertical-align:1px}.facts{color:var(--soft);font-size:14px;margin-top:4px}.sync{width:100%;border-collapse:collapse;margin-top:6px;font-size:14px}.sync td{padding:3px 0}.sync td+td{text-align:right;color:var(--soft)}
</style><main><h1>Kip Hub</h1><p>Set up the watch, or come back any time to change its settings, logins and add-ons. What you type goes straight to the watch and isn't saved on this computer.</p>
<section class="card" aria-live="polite"><div><span class="dot" id="ldot"></span><b id="lname">Looking for the watch…</b></div><div class="facts" id="facts"></div></section>
<section class="card" id="listen" hidden><b>Listening</b><table class="sync"></table><div class="facts" id="dl"></div></section>
<form id="f" autocomplete="off"><label for="wifi">Wi-Fi network</label><select id="wifi"><option value="">Looking for networks…</option></select>
<button type="button" class="link" id="again">Look again</button>
<div id="other" hidden><label for="name">Network name</label><input id="name" autocapitalize="off" spellcheck="false"></div>
<label for="wifi_password">Wi-Fi password</label><input id="wifi_password" type="password" autocomplete="off">
<label for="token">Muse SDK token</label><input id="token" type="password" autocomplete="off"><small>From gadgets.muse.ai, under SDK tokens.</small>
<fieldset><legend>Plugins</legend><div id="plugins"></div><small>You can change these later on the watch: swipe up &gt; Plugins.</small></fieldset>
<div id="tplink" hidden><label for="tplink_user">TP-Link ID email (optional)</label><input id="tplink_user" autocomplete="off" autocapitalize="off" spellcheck="false">
<label for="tplink_password">TP-Link ID password (optional)</label><input id="tplink_password" type="password" autocomplete="off"><small>This is the email and password you use to sign in to the Kasa app on your phone (or the Tapo app, which uses the same TP-Link ID). To see which email it is, open Kasa and tap Me. If you've forgotten the password, sign out of Kasa and tap Forgot Password on its sign-in screen. You only need this to control the lights away from home; on home Wi-Fi they work without it.</small></div>
<fieldset><legend>Add-ons</legend><div id="addons"></div>
<div id="jf" hidden><label for="jf_url">Jellyfin server address <span class="tag">Needs the cable</span></label><input id="jf_url" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="http://nas:8096">
<label for="jf_user">Jellyfin username</label><input id="jf_user" autocomplete="off" autocapitalize="off" spellcheck="false">
<label for="jf_password">Jellyfin password</label><input id="jf_password" type="password" autocomplete="off"><small>Setup signs Jellify in for you, so you never use its sign-in screen on the watch. Use the address the watch can reach: your NAS's Tailscale name works at home and away.</small></div>
<div id="abs" hidden><label for="abs_url">Audiobookshelf server address <span class="tag">Needs the cable</span></label><input id="abs_url" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="http://nas:13378">
<label for="abs_user">Audiobookshelf username</label><input id="abs_user" autocomplete="off" autocapitalize="off" spellcheck="false">
<label for="abs_password">Audiobookshelf password</label><input id="abs_password" type="password" autocomplete="off"><small>The hub signs Audiobookshelf in on the watch for you.</small></div>
<div id="pc" hidden><label for="pc_email">Pocket Casts email (optional) <span class="tag">Needs the cable</span></label><input id="pc_email" type="email" autocomplete="off" autocapitalize="off" spellcheck="false">
<label for="pc_password">Pocket Casts password</label><input id="pc_password" type="password" autocomplete="off"><small>Pocket Casts plays without an account; signing in brings your subscriptions. Email accounts only, not "Sign in with Google".</small></div><small>You can add these any time later: open this window again and press Install add-ons.</small></fieldset>
<button type="button" class="go" id="save">Save changes</button><small id="savehint">Sends only what you filled in. Works over the cable or Wi-Fi; app sign-ins need the cable.</small>
<button type="button" class="go alt" id="addonly" hidden>Install add-ons only</button>
<button class="go alt" id="go">Full setup <span class="tag">Needs the cable</span></button><small>For a new or reset watch: installs Kip, makes it the device owner, and pairs Muse.</small></form>
<section id="out" hidden><strong id="status" role="status">Setting up…</strong><div id="todo" hidden><p></p><strong>Still to do for your plugins</strong><ul></ul></div><pre id="log"></pre><button class="go" id="back" hidden>Back</button></section>
<script>
const P=__PLUGINS__,$=i=>document.getElementById(i),K="__KEY__",api=(p,o)=>fetch("/"+K+"/"+p,o).then(r=>r.json());
const A=__ADDONS__,abox=id=>$("a_"+id);const box=id=>$("p_"+id);let touched=false;
for(const[id,name,what]of A){const l=document.createElement("label"),c=document.createElement("input"),s=document.createElement("span"),b=document.createElement("b"),t=document.createElement("small");
 l.className="pl";l.id="al_"+id;c.type="checkbox";c.id="a_"+id;b.textContent=name;t.textContent=what;s.append(b,t);l.append(c,s);$("addons").append(l)}
const chosen=()=>{const c=A.map(a=>a[0]).filter(id=>abox(id).checked&&!abox(id).disabled);for(const[id,,key]of LOGINS)if($(key).value.trim()&&!c.includes(id))c.push(id);return c};
const LOGINS=[["jellify","jf","jf_url",["jf_url","jf_user","jf_password"]],["audiobookshelf","abs","abs_url",["abs_url","abs_user","abs_password"]],["pocketcasts","pc","pc_email",["pc_email","pc_password"]]];
function jf(){for(const[id,div]of LOGINS)$(div).hidden=!abox(id).checked}
for(const[id,div]of LOGINS){$("al_"+id).after($(div));abox(id).addEventListener("change",jf)}
const loginVals=()=>{const o={};for(const[,,,ks]of LOGINS)for(const k of ks)o[k]=k.endsWith("url")||k.endsWith("email")?$(k).value.trim():$(k).value;return o};
for(const[id,name,what]of P){const l=document.createElement("label"),c=document.createElement("input"),s=document.createElement("span"),b=document.createElement("b"),t=document.createElement("small");
 l.className="pl";c.type="checkbox";c.id="p_"+id;c.checked=true;c.onchange=()=>{touched=true;lights()};b.textContent=name;t.textContent=what;s.append(b,t);l.append(c,s);$("plugins").append(l);if(id==="lights")$("plugins").append($("tplink"))}
function lights(){$("tplink").hidden=!box("lights").checked}lights();
async function look(){const s=$("wifi");s.replaceChildren(new Option("Looking for networks…",""));$("again").disabled=true;
 let r={watch:false,networks:[]};try{r=await api("networks")}catch(e){}$("again").disabled=false;
 if(!touched)for(const[id]of P)if(id in(r.plugins||{}))box(id).checked=r.plugins[id];lights();
 for(const[id]of A){const have=(r.addons||[]).includes(id);abox(id).disabled=have;if(have)abox(id).checked=true;$("al_"+id).classList.toggle("done",have);if(have)$("al_"+id).querySelector("small").textContent="Already on the watch"}
 $("addonly").hidden=!r.kip;jf();
 s.replaceChildren(new Option(r.watch?"Choose a network":"Watch not found. Check the cradle","") );
 for(const n of r.networks){const o=new Option(n.name+(n.supported?(n.secure?"":" (open)"):" (needs a username, join on the watch)"),n.name);o.disabled=!n.supported;s.add(o)}
 s.add(new Option("Other network…","\\u0000"));pick()}
function pick(){$("other").hidden=$("wifi").value!=="\\u0000"}
for(const i of document.querySelectorAll("input[type=password]")){const w=document.createElement("div"),b=document.createElement("button"),n=document.querySelector("label[for="+i.id+"]").textContent;
 w.className="pw";i.replaceWith(w);b.type="button";i.autocapitalize="off";i.spellcheck=false;
 const set=s=>{i.type=s?"text":"password";b.textContent=s?"Hide":"Show";b.setAttribute("aria-label",(s?"Hide ":"Show ")+n)};
 b.onclick=()=>set(i.type==="password");set(false);w.append(i,b)}
$("wifi").onchange=pick;$("again").onclick=look;
$("addonly").onclick=async()=>{if(!chosen().length){alert("Choose an add-on first.");return}
 if(linkNow==="wifi"){$("save").click();return}
 const b={addons:chosen().join(","),addons_only:true,...loginVals()};
 try{await api("start",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(b)})}catch(e){alert("The setup window lost its connection. Open it again.");return}
 $("f").hidden=true;$("out").hidden=false;$("back").hidden=true;$("status").textContent="Installing add-ons…";poll()};
$("f").onsubmit=async e=>{e.preventDefault();const b={wifi:$("wifi").value==="\\u0000"?$("name").value:$("wifi").value};
 for(const k of["wifi_password","token","tplink_user","tplink_password"])b[k]=$(k).value;
 b.plugins=P.map(([id])=>id+"="+(box(id).checked?1:0)).join(",");b.addons=chosen().join(",");Object.assign(b,loginVals());if(!box("lights").checked)b.tplink_user=b.tplink_password="";
 if(!b.wifi&&!confirm("No Wi-Fi network chosen. Continue without one?"))return;
 $("go").disabled=true;try{await api("start",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(b)})}catch(e){$("go").disabled=false;alert("The setup window lost its connection. Open it again.");return}
 $("go").disabled=false;$("f").hidden=true;$("out").hidden=false;$("back").hidden=true;$("status").textContent="Setting up…";poll()};
function ago(ms){ms=+ms;if(ms<0)return"not signed in";if(!ms)return"not yet";const m=Math.round((Date.now()-ms)/60000);
 return m<1?"just now":m<60?m+" min ago":m<1440?Math.round(m/60)+" h ago":Math.round(m/1440)+" days ago"}
function showListening(l){const box=$("listen");if(!("music" in l)){box.hidden=true;return}box.hidden=false;
 const t=box.querySelector("table");t.textContent="";
 for(const [k,n] of [["music","Jellyfin"],["books","Audiobookshelf"],["podcasts","Pocket Casts"]]){const tr=t.insertRow();tr.insertCell().textContent=n;tr.insertCell().textContent="synced "+ago(l[k]).replace("synced not","not")}
 const bits=[(l.episodes||0)+" episodes on the watch ("+(l.mb||0)+" MB)","auto-download "+(+l.auto?l.auto+" shows":"off")+(l.upnext==="true"?" + Up Next":""),
  "keeps "+(l.keep||2)+" per show"+(l.wifionly==="true"?", Wi-Fi only":""),"last checked "+ago(l.checked)];
 if(l.last)bits.push("last played: "+l.last+" ("+ago(l.lastat)+")");$("dl").textContent=bits.join(" · ")}
async function poll(){let r;try{r=await api("progress")}catch(e){$("status").textContent="The setup window was closed.";return}
 $("log").textContent=r.log.trim();if(r.state==="running"){if(/Waiting for the Muse app/.test(r.log))$("status").textContent="Now add the watch in the Muse app";
 if(/Sign in to your Google account on the watch now/.test(r.log)&&!/Signed in to Google/.test(r.log.split("Sign in to your Google")[1]||""))$("status").textContent="Now sign in to Google on the watch";
 if(/Tap Install on the watch/.test(r.log)&&!/Pocket Casts installed/.test(r.log))$("status").textContent="Now tap Install on the watch";return setTimeout(poll,1000)}
 $("status").textContent=r.state==="done"?"Finished":"Setup stopped. The last lines say why.";$("back").hidden=r.state==="done";
 const todo=P.filter(p=>box(p[0]).checked&&p[3]);$("todo").hidden=r.state!=="done"||!todo.length;$("todo").querySelector("ul").replaceChildren(...todo.map(p=>{const l=document.createElement("li");l.textContent=p[1]+": "+p[3];return l}));
 if(r.state==="done")for(const k of["wifi_password","token","tplink_password","jf_password","abs_password","pc_password"])$(k).value=""}
$("back").onclick=()=>{$("out").hidden=true;$("f").hidden=false};
let linkNow=null;
async function hub(){let r;try{r=await api("hub")}catch(e){$("lname").textContent="The hub was closed. Open it again.";return}
 const st=r.status||{};linkNow=r.link;$("ldot").className="dot "+(r.link||"");
 $("lname").textContent=r.link==="usb"?"Connected by cable":r.link==="wifi"?"Connected over Wi-Fi ("+r.host+")":r.remembered?"Watch not found. Is it on and on Wi-Fi?":"Watch not found. Put it on the cradle for the first setup.";
 showListening(r.listening||{});
 $("facts").textContent=r.link?["Battery "+(st.battery||"?")+"%"+(st.charging==="true"?", charging":""),"build "+(st.build||"?"),"Muse "+(st.muse||"?").toLowerCase(),st.wifi==="true"?"on Wi-Fi":"no Wi-Fi"].join(" · "):"";
 const usb=r.link==="usb";$("go").disabled=!usb;for(const[,,,ks]of LOGINS)for(const k of ks)$(k).disabled=!usb;$("save").disabled=!r.link;
 $("addonly").hidden=!r.link;
 for(const[id]of A){if(id==="google")continue;const have=!!(r.addons||{})[id];if(have){abox(id).disabled=true;abox(id).checked=true;$("al_"+id).classList.add("done");$("al_"+id).querySelector("small").textContent="Already on the watch"}}
 if(!usb){abox("google").disabled=true;$("al_google").querySelector("small").textContent="Needs the cable"}
 setTimeout(hub,6000)}
$("save").onclick=async()=>{const b={wifi:$("wifi").value==="\\u0000"?$("name").value:$("wifi").value};
 for(const k of["wifi_password","token","tplink_user","tplink_password"])b[k]=$(k).value;
 b.plugins=P.map(([id])=>id+"="+(box(id).checked?1:0)).join(",");if(!box("lights").checked)b.tplink_user=b.tplink_password="";
 b.addons=chosen().filter(a=>a!=="google").join(",");
 for(const k of["jf_url","jf_user","abs_url","abs_user","pc_email"])b[k]=$(k).value.trim();for(const k of["jf_password","abs_password","pc_password"])b[k]=$(k).value;
 $("save").disabled=true;let r;try{r=await api("save",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(b)})}catch(e){r={log:"The hub lost its connection."}}
 $("save").disabled=false;for(const k of["wifi_password","token","tplink_password"])$(k).value="";
 // App sign-ins run on the watch through setup, so Save starts that too when any are filled in and the cable is on.
 if(linkNow==="usb"&&LOGINS.some(([,,key])=>$(key).value.trim())){$("addonly").click();return}
 alert(r.log)};
look();hub();
</script></main></html>"""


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
        data = body.encode()
        self.send_response(200)
        self.send_header("Content-Type", kind + "; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("X-Frame-Options", "DENY")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        r = self.route()
        if r == "":
            self.reply(PAGE.replace("__KEY__", html.escape(KEY)).replace("__PLUGINS__", json.dumps(PLUGINS)).replace("__ADDONS__", json.dumps(ADDONS)), "text/html")
        elif r == "networks":
            self.reply(json.dumps(networks()))
        elif r == "hub":
            self.reply(json.dumps(hub_status()))
        elif r == "progress":
            with lock:
                self.reply(json.dumps(run))
        elif r is not None:
            self.send_error(404)

    def do_POST(self):
        r = self.route()
        if r == "save":
            try:
                given = json.loads(self.rfile.read(min(int(self.headers.get("Content-Length") or 0), 65536)))
                values = {k: str(given.get(k, "")).replace("\r", "").replace("\n", "") for k in FIELDS}
            except (ValueError, AttributeError):
                self.send_error(400)
                return
            self.reply(json.dumps({"log": save_settings(values)}))
            return
        if r != "start":
            return
        try:
            given = json.loads(self.rfile.read(min(int(self.headers.get("Content-Length") or 0), 65536)))
            values = {k: str(given.get(k, "")).replace("\r", "").replace("\n", "") for k in FIELDS}
            addons_only = given.get("addons_only") is True
            known = {a[0] for a in ADDONS}
            values["addons"] = ",".join(a for a in values["addons"].split(",") if a in known)
        except (ValueError, AttributeError):
            self.send_error(400)
            return
        with lock:
            if run["state"] != "running":
                run.update(state="running", log="")
                threading.Thread(target=run_setup, args=(values, addons_only), daemon=True).start()
        self.reply("{}")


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
