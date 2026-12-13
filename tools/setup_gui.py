#!/usr/bin/env python3
"""A small setup window for the opencharm watch.

    curl -fsSL https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/setup_gui.py | python3 -

Opens a page in your browser where you pick a Wi-Fi network the watch can see and paste its password and
your Muse SDK token, then runs tools/setup.sh and shows its progress. The page is served only to this
computer, behind a one-time address. What you type is handed to setup.sh through a pipe and on to the
watch over USB: it is never saved, logged or sent anywhere else. Python standard library only.
"""
import html, json, os, re, secrets, shutil, subprocess, sys, tempfile, threading, time, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

RAW = "https://raw.githubusercontent.com/alexsludds/opencharm/main/tools/setup.sh"
KEY = secrets.token_urlsafe(24)
FIELDS = ("wifi", "wifi_password", "token", "tplink_user", "tplink_password", "plugins", "addons", "jf_url", "jf_user", "jf_password")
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
    ("google", "Google account", "Sign in on the watch; needed for Play Store apps", None),
    ("pocketcasts", "Pocket Casts", "Podcasts, from the Play Store", "au.com.shiftyjelly.pocketcasts"),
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
    if "1" not in adb("getprop sys.boot_completed"):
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
<title>Set up Kip</title><style>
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
</style><main><h1>Set up Kip</h1><p>Keep the watch on its cradle. Everything goes straight to it over USB and isn't saved on this computer.</p>
<form id="f" autocomplete="off"><label for="wifi">Wi-Fi network</label><select id="wifi"><option value="">Looking for networks…</option></select>
<button type="button" class="link" id="again">Look again</button>
<div id="other" hidden><label for="name">Network name</label><input id="name" autocapitalize="off" spellcheck="false"></div>
<label for="wifi_password">Wi-Fi password</label><input id="wifi_password" type="password" autocomplete="off">
<label for="token">Muse SDK token</label><input id="token" type="password" autocomplete="off"><small>From gadgets.muse.ai, under SDK tokens.</small>
<fieldset><legend>Plugins</legend><div id="plugins"></div><small>You can change these later on the watch: swipe up &gt; Plugins.</small></fieldset>
<div id="tplink" hidden><label for="tplink_user">TP-Link ID email (optional)</label><input id="tplink_user" autocomplete="off" autocapitalize="off" spellcheck="false">
<label for="tplink_password">TP-Link ID password (optional)</label><input id="tplink_password" type="password" autocomplete="off"><small>This is the email and password you use to sign in to the Kasa app on your phone (or the Tapo app, which uses the same TP-Link ID). To see which email it is, open Kasa and tap Me. If you've forgotten the password, sign out of Kasa and tap Forgot Password on its sign-in screen. You only need this to control the lights away from home; on home Wi-Fi they work without it.</small></div>
<fieldset><legend>Add-ons</legend><div id="addons"></div>
<div id="jf" hidden><label for="jf_url">Jellyfin server address</label><input id="jf_url" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="http://nas:8096">
<label for="jf_user">Jellyfin username</label><input id="jf_user" autocomplete="off" autocapitalize="off" spellcheck="false">
<label for="jf_password">Jellyfin password</label><input id="jf_password" type="password" autocomplete="off"><small>Setup signs Jellify in for you, so you never use its sign-in screen on the watch. Use the address the watch can reach: your NAS's Tailscale name works at home and away.</small></div><small>You can add these any time later: open this window again and press Install add-ons.</small></fieldset>
<button class="go" id="go">Set up the watch</button><button type="button" class="go alt" id="addonly" hidden>Install add-ons only</button></form>
<section id="out" hidden><strong id="status" role="status">Setting up…</strong><div id="todo" hidden><p></p><strong>Still to do for your plugins</strong><ul></ul></div><pre id="log"></pre><button class="go" id="back" hidden>Back</button></section>
<script>
const P=__PLUGINS__,$=i=>document.getElementById(i),K="__KEY__",api=(p,o)=>fetch("/"+K+"/"+p,o).then(r=>r.json());
const A=__ADDONS__,abox=id=>$("a_"+id);const box=id=>$("p_"+id);let touched=false;
for(const[id,name,what]of A){const l=document.createElement("label"),c=document.createElement("input"),s=document.createElement("span"),b=document.createElement("b"),t=document.createElement("small");
 l.className="pl";l.id="al_"+id;c.type="checkbox";c.id="a_"+id;b.textContent=name;t.textContent=what;s.append(b,t);l.append(c,s);$("addons").append(l)}
const chosen=()=>{const c=A.map(a=>a[0]).filter(id=>abox(id).checked&&!abox(id).disabled);if($("jf_url").value.trim()&&!c.includes("jellify"))c.push("jellify");return c};
function jf(){$("jf").hidden=!abox("jellify").checked}
$("al_jellify").after($("jf"));abox("jellify").addEventListener("change",jf);
abox("pocketcasts").addEventListener("change",()=>{if(abox("pocketcasts").checked&&!abox("google").disabled)abox("google").checked=true});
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
 const b={addons:chosen().join(","),addons_only:true,jf_url:$("jf_url").value.trim(),jf_user:$("jf_user").value,jf_password:$("jf_password").value};
 try{await api("start",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(b)})}catch(e){alert("The setup window lost its connection. Open it again.");return}
 $("f").hidden=true;$("out").hidden=false;$("back").hidden=true;$("status").textContent="Installing add-ons…";poll()};
$("f").onsubmit=async e=>{e.preventDefault();const b={wifi:$("wifi").value==="\\u0000"?$("name").value:$("wifi").value};
 for(const k of["wifi_password","token","tplink_user","tplink_password"])b[k]=$(k).value;
 b.plugins=P.map(([id])=>id+"="+(box(id).checked?1:0)).join(",");b.addons=chosen().join(",");b.jf_url=$("jf_url").value.trim();b.jf_user=$("jf_user").value;b.jf_password=$("jf_password").value;if(!box("lights").checked)b.tplink_user=b.tplink_password="";
 if(!b.wifi&&!confirm("No Wi-Fi network chosen. Continue without one?"))return;
 $("go").disabled=true;try{await api("start",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(b)})}catch(e){$("go").disabled=false;alert("The setup window lost its connection. Open it again.");return}
 $("go").disabled=false;$("f").hidden=true;$("out").hidden=false;$("back").hidden=true;$("status").textContent="Setting up…";poll()};
async function poll(){let r;try{r=await api("progress")}catch(e){$("status").textContent="The setup window was closed.";return}
 $("log").textContent=r.log.trim();if(r.state==="running"){if(/Waiting for the Muse app/.test(r.log))$("status").textContent="Now add the watch in the Muse app";
 if(/Sign in to your Google account on the watch now/.test(r.log)&&!/Signed in to Google/.test(r.log.split("Sign in to your Google")[1]||""))$("status").textContent="Now sign in to Google on the watch";
 if(/Tap Install on the watch/.test(r.log)&&!/Pocket Casts installed/.test(r.log))$("status").textContent="Now tap Install on the watch";return setTimeout(poll,1000)}
 $("status").textContent=r.state==="done"?"Finished":"Setup stopped. The last lines say why.";$("back").hidden=r.state==="done";
 const todo=P.filter(p=>box(p[0]).checked&&p[3]);$("todo").hidden=r.state!=="done"||!todo.length;$("todo").querySelector("ul").replaceChildren(...todo.map(p=>{const l=document.createElement("li");l.textContent=p[1]+": "+p[3];return l}));
 if(r.state==="done")for(const k of["wifi_password","token","tplink_password","jf_password"])$(k).value=""}
$("back").onclick=()=>{$("out").hidden=true;$("f").hidden=false};look();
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
        elif r == "progress":
            with lock:
                self.reply(json.dumps(run))
        elif r is not None:
            self.send_error(404)

    def do_POST(self):
        if self.route() != "start":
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
