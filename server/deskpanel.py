#!/usr/bin/env python3
"""DeskPanel: sends PC stats, media and GitHub status to a paired phone and runs its buttons.

  deskpanel.py          run the service
  deskpanel.py pair     show the address and a one-time code to type on the phone
  deskpanel.py unpair   forget every paired phone
"""
import asyncio, base64, hashlib, hmac, json, os, re, secrets, shutil, signal, socket, ssl, subprocess, sys, time, urllib.parse, urllib.request
from pathlib import Path

PORT = 8770
DIR = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "deskpanel"
CONFIG, CERT, KEY = DIR / "config.json", DIR / "cert.pem", DIR / "key.pem"
PAIRED, PAIRING = DIR / "paired.json", DIR / "pairing.json"
ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"  # no I, L, O, 0 or 1: they look alike
PAIR_SECONDS, PAIR_TRIES, MAX_CLIENTS = 300, 5, 8
MAX_ART = 1_000_000
APK = Path(__file__).with_name("deskpanel.apk")  # the phone updates itself from this

DEFAULT_CONFIG = {
    "buttons": [
        {"label": "Claude", "icon": "chat", "run": ["claude-desktop"]},
        # not in Anthropic's list of supported links, so an update of Claude Desktop may break it
        {"label": "Usage", "icon": "chart", "open": "claude://claude.ai/settings/usage"},
    ],
    "github_seconds": 120,
}
# what earlier versions wrote; setup() replaces these only if nobody edited them
OLD_BUTTONS = [
    [
        {"label": "Claude", "open": "https://claude.ai/new"},
        {"label": "Claude Code", "terminal": "claude", "dir": "~"},
        {"label": "Resume session", "terminal": "claude --resume", "dir": "~"},
        {"label": "Usage", "open": "https://claude.ai/settings/usage"},
    ],
    [
        {"label": "Claude", "run": ["claude-desktop"]},
        {"label": "Usage", "open": "claude://claude.ai/settings/usage"},
    ],
]

GITHUB_QUERY = """{
  mine: search(query: "is:open is:pr author:@me archived:false sort:updated-desc", type: ISSUE, first: 8) { nodes { ...pr } }
  review: search(query: "is:open is:pr review-requested:@me archived:false sort:updated-desc", type: ISSUE, first: 8) { nodes { ...pr } }
}
fragment pr on PullRequest {
  title number url isDraft reviewDecision repository { name }
  commits(last: 1) { nodes { commit { statusCheckRollup { state } } } }
}"""


# --- files -----------------------------------------------------------------

def save(path, data):
    """Written private from the first byte, then swapped in, so a crash never leaves half a file."""
    tmp = path.with_suffix(".tmp")
    tmp.unlink(missing_ok=True)
    with open(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as f:
        json.dump(data, f, indent=2)
    tmp.replace(path)


def load(path, default):
    try:
        return json.loads(path.read_text())
    except FileNotFoundError:
        return default


def setup():
    DIR.mkdir(parents=True, exist_ok=True)
    DIR.chmod(0o700)
    config = load(CONFIG, None)
    if config is None:
        save(CONFIG, DEFAULT_CONFIG)
    elif config.get("buttons") in OLD_BUTTONS:
        save(CONFIG, {**config, "buttons": DEFAULT_CONFIG["buttons"]})
    if not (CERT.exists() and KEY.exists()):
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                        "-nodes", "-days", "7300", "-subj", "/CN=deskpanel", "-keyout", KEY, "-out", CERT],
                       check=True, stderr=subprocess.DEVNULL)
        KEY.chmod(0o600)


def fingerprint():
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(CERT.read_text())).hexdigest()


# --- pairing ---------------------------------------------------------------

def proof(code, role, fp):
    """Ties the typed code to the certificate the phone saw, so nobody in between can swap in their own."""
    return hmac.new(code.encode(), f"{role}:{fp}".encode(), hashlib.sha256).hexdigest()


def new_code():
    code = "".join(secrets.choice(ALPHABET) for _ in range(10))
    save(PAIRING, {"code": code, "until": time.time() + PAIR_SECONDS, "tries": PAIR_TRIES})
    return code


def try_pair(given, fp):
    """Returns the reply for the phone: a new token, or why not."""
    p = load(PAIRING, None)
    if not p or time.time() > p["until"] or p["tries"] < 1:
        return {"error": "No pairing code is active. Run the pair command on the computer again."}
    if not hmac.compare_digest(proof(p["code"], "phone", fp).encode(), given.encode()):
        p["tries"] -= 1
        save(PAIRING, p)
        return {"error": "That code is not right."}
    PAIRING.unlink()
    token = secrets.token_hex(32)
    save(PAIRED, load(PAIRED, []) + [hashlib.sha256(token.encode()).hexdigest()])
    return {"token": token, "proof": proof(p["code"], "computer", fp)}


def is_paired(token):
    return hashlib.sha256(token.encode()).hexdigest() in load(PAIRED, [])


# --- reading the computer --------------------------------------------------

async def run(*cmd, timeout=4):
    """(ok, stdout) of a command; a missing or stuck tool is just not ok."""
    try:
        p = await asyncio.create_subprocess_exec(*cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                                 stderr=subprocess.DEVNULL)
    except OSError:
        return False, ""
    try:
        out, _ = await asyncio.wait_for(p.communicate(), timeout)
    except asyncio.TimeoutError:
        p.kill()
        await p.wait()
        return False, ""
    return p.returncode == 0, out.decode(errors="replace")


def cpu_times():
    v = [int(x) for x in Path("/proc/stat").read_text().split("\n", 1)[0].split()[1:9]]
    return sum(v), v[3] + v[4]  # total, idle + iowait


def net_bytes():
    """Received and sent bytes of the interface that holds the default route."""
    routes = [r.split() for r in Path("/proc/net/route").read_text().splitlines()[1:]]
    iface = next((r[0] for r in routes if r[1] == "00000000"), None)
    for line in Path("/proc/net/dev").read_text().splitlines()[2:]:
        name, _, rest = line.partition(":")
        if name.strip() == iface:
            f = rest.split()
            return iface, int(f[0]), int(f[8])
    return None, 0, 0


def cpu_temp():
    for h in Path("/sys/class/hwmon").glob("hwmon*"):
        try:
            if (h / "name").read_text().strip() in ("coretemp", "k10temp", "zenpower", "cpu_thermal"):
                return round(int((h / "temp1_input").read_text()) / 1000)
        except (OSError, ValueError):
            pass
    return None


def cpu_ghz():
    """The average clock of all cores, or None where the kernel doesn't tell."""
    try:
        khz = [int(p.read_text()) for p in Path("/sys/devices/system/cpu").glob("cpu[0-9]*/cpufreq/scaling_cur_freq")]
    except (OSError, ValueError):
        return None
    return round(sum(khz) / len(khz) / 1e6, 1) if khz else None


class Stats:
    def __init__(self):
        self.cpu, self.net, self.at = cpu_times(), net_bytes(), time.monotonic()

    def read(self):
        cpu, net, at = cpu_times(), net_bytes(), time.monotonic()
        total, secs = cpu[0] - self.cpu[0], max(at - self.at, 0.001)
        busy = 100 * (1 - (cpu[1] - self.cpu[1]) / total) if total > 0 else 0
        same = net[0] == self.net[0]
        down, up = [max(0, round((net[i] - self.net[i]) / secs)) if same else 0 for i in (1, 2)]
        self.cpu, self.net, self.at = cpu, net, at
        mem = {k: int(v.split()[0]) * 1024 for k, v in
               (l.split(":", 1) for l in Path("/proc/meminfo").read_text().splitlines())}
        disk = shutil.disk_usage("/")
        return {"cpu": min(100, max(0, round(busy))), "temp": cpu_temp(), "ghz": cpu_ghz(), "down": down, "up": up,
                "ram": [mem["MemTotal"] - mem["MemAvailable"], mem["MemTotal"]],
                "disk": [disk.used, disk.used + disk.free]}


def seconds(microseconds):
    """Players leave the time empty, or send nonsense for a live stream."""
    try:
        n = int(microseconds) // 1_000_000
    except ValueError:
        return None
    return n if 0 <= n < 1_000_000 else None


async def read_media():
    ok, out = await run("playerctl", "-a", "metadata", "--format", "\x1f".join((
        "{{playerInstance}}", "{{playerName}}", "{{status}}", "{{title}}", "{{artist}}",
        "{{position}}", "{{mpris:length}}", "{{mpris:artUrl}}")))
    rows = [r for r in (l.split("\x1f") for l in out.splitlines()) if len(r) == 8]
    if not ok or not rows:
        return None
    r = next((r for r in rows if r[2] == "Playing"), rows[0])
    return {"player": r[0], "source": r[1], "playing": r[2] == "Playing", "title": r[3][:200], "artist": r[4][:200],
            "position": seconds(r[5]), "length": seconds(r[6]), "art_url": r[7]}


def fetch_art(url):
    """The cover's bytes, or None. Only pictures: a player could name any file, and this one leaves the computer."""
    try:
        u = urllib.parse.urlsplit(url)
        if u.scheme == "file":
            path = Path(urllib.parse.unquote(u.path))
            if not path.is_file():
                return None
            with path.open("rb") as f:
                data = f.read(MAX_ART + 1)
        elif u.scheme == "https":
            with urllib.request.urlopen(url, timeout=8) as f:
                data = f.read(MAX_ART + 1)
        else:
            return None
    except (OSError, ValueError):
        return None
    picture = data.startswith((b"\xff\xd8\xff", b"\x89PNG\r\n")) or (data[:4] == b"RIFF" and data[8:12] == b"WEBP")
    return data if picture and len(data) <= MAX_ART else None


async def read_volume():
    if shutil.which("pactl"):
        (ok, vol), (_, mute) = await asyncio.gather(run("pactl", "get-sink-volume", "@DEFAULT_SINK@"),
                                                    run("pactl", "get-sink-mute", "@DEFAULT_SINK@"))
        m, muted = re.search(r"(\d+)%", vol), not mute.strip().endswith("no")
    else:
        ok, vol = await run("wpctl", "get-volume", "@DEFAULT_AUDIO_SINK@")
        m, muted = re.search(r"([\d.]+)", vol), "MUTED" in vol
    if not ok or not m:
        return None
    level = int(m[1]) if shutil.which("pactl") else round(float(m[1]) * 100)
    return {"level": min(level, 100), "muted": muted}


async def read_github():
    if not shutil.which("gh"):
        return {"error": "Install gh on the computer"}
    ok, out = await run("gh", "api", "graphql", "-f", "query=" + GITHUB_QUERY, timeout=20)
    if not ok:
        signed_in, _ = await run("gh", "auth", "token")
        return {"error": "GitHub can't be reached" if signed_in else "Run: gh auth login"}
    data = json.loads(out)["data"]
    prs, seen = [], set()
    for kind in ("review", "mine"):
        for n in data[kind]["nodes"]:
            if not n or n["url"] in seen:
                continue
            seen.add(n["url"])
            commits = n["commits"]["nodes"]
            checks = ((commits[0]["commit"]["statusCheckRollup"] if commits else None) or {}).get("state")
            prs.append({"title": n["title"], "repo": n["repository"]["name"], "number": n["number"], "url": n["url"],
                        "review": kind == "review", "draft": n["isDraft"], "decision": n["reviewDecision"],
                        "checks": checks})
    return {"prs": prs}


# --- service ---------------------------------------------------------------

class Service:
    def __init__(self):
        self.config, self.fp = load(CONFIG, DEFAULT_CONFIG), fingerprint()
        self.buttons = {b["label"]: b for b in self.config["buttons"]}
        self.clients, self.connections, self.children = {}, 0, set()  # clients: writer -> [token hash, art it has]
        self.stats, self.github, self.media = Stats(), None, None
        self.art_id, self.art = "", None
        self.apk = APK.read_bytes() if APK.exists() else b""
        self.app = hashlib.sha256(self.apk).hexdigest() if self.apk else ""
        self.wake, self.github_at = asyncio.Event(), 0

    async def refresh_github(self):
        try:
            self.github = await read_github()
        except (ValueError, KeyError, TypeError) as e:
            print("GitHub answer not understood:", repr(e), file=sys.stderr)
            self.github = {"error": "GitHub gave an unexpected answer"}

    async def refresh_art(self, art_id, url):
        data = await asyncio.to_thread(fetch_art, url)
        if art_id == self.art_id:  # the track may have changed meanwhile
            self.art = base64.b64encode(data).decode() if data else None
            self.wake.set()

    async def broadcast(self):
        """Reads the computer only while a phone is watching."""
        while True:
            if self.clients:
                now = time.monotonic()
                if not self.github_at or now - self.github_at > max(30, self.config.get("github_seconds", 120)):
                    self.github_at = now
                    self.spawn(self.refresh_github())
                self.media, volume = await asyncio.gather(read_media(), read_volume())
                if self.media:
                    # some players reuse one file name for every cover, so the title counts too
                    url = self.media.pop("art_url")
                    art_id = hashlib.sha256(f"{url} {self.media['title']}".encode()).hexdigest()[:16] if url else ""
                    if art_id != self.art_id:
                        self.art_id, self.art = art_id, None
                        self.spawn(self.refresh_art(art_id, url))
                    self.media["art"] = self.art_id if self.art else ""
                state = {"host": socket.gethostname(), "pc": self.stats.read(), "media": self.media,
                         "volume": volume, "github": self.github, "app": self.app,
                         "keys": [{"label": k, "icon": b.get("icon", "")} for k, b in self.buttons.items()]}
                paired = load(PAIRED, [])
                for writer, (key, has_art) in list(self.clients.items()):
                    if key not in paired or writer.transport.get_write_buffer_size() > 3 * MAX_ART:
                        writer.close()  # unpaired, or gone without saying so
                        continue
                    if self.media and self.art and has_art != self.art_id:
                        self.clients[writer][1] = self.art_id
                        send(writer, {"art": self.art_id, "data": self.art})
                    send(writer, state)
            try:
                await asyncio.wait_for(self.wake.wait(), 1.5)
            except asyncio.TimeoutError:
                pass
            self.wake.clear()

    def spawn(self, coro):
        t = asyncio.ensure_future(coro)
        self.children.add(t)
        t.add_done_callback(self.children.discard)

    async def launch(self, cmd, cwd=None):
        p = await asyncio.create_subprocess_exec(*cmd, cwd=cwd, stdin=subprocess.DEVNULL, start_new_session=True)
        self.spawn(p.wait())

    async def act(self, msg):
        """Runs one tap. Everything the phone can cause is listed here; it never sends a command."""
        do, value = msg.get("do"), msg.get("value")
        if do in ("play-pause", "next", "previous"):
            if self.media:
                await run("playerctl", "-p", self.media["player"], do)
        elif do == "volume" and type(value) is int and 0 <= value <= 100:
            if shutil.which("pactl"):
                await run("pactl", "set-sink-volume", "@DEFAULT_SINK@", f"{value}%")
            else:
                await run("wpctl", "set-volume", "@DEFAULT_AUDIO_SINK@", f"{value}%")
        elif do == "mute":
            if shutil.which("pactl"):
                await run("pactl", "set-sink-mute", "@DEFAULT_SINK@", "toggle")
            else:
                await run("wpctl", "set-mute", "@DEFAULT_AUDIO_SINK@", "toggle")
        elif do == "button" and isinstance(value, str) and value in self.buttons:
            b = self.buttons[value]
            if "open" in b:
                await self.launch(["xdg-open", b["open"]])
            elif "run" in b:
                await self.launch(b["run"])
            else:  # an interactive shell, so PATH is the one from the person's own terminal
                await self.launch(["x-terminal-emulator", "-e", "bash", "-ic", b["terminal"] + "; exec bash"],
                                  Path(b.get("dir", "~")).expanduser())
        elif do == "open" and any(p["url"] == value for p in (self.github or {}).get("prs", [])):
            await self.launch(["xdg-open", value])
        else:
            raise ValueError("The computer doesn't know that button")

    async def client(self, reader, writer):
        if self.connections >= MAX_CLIENTS:
            writer.close()
            return
        self.connections += 1
        try:
            hello = json.loads(await asyncio.wait_for(reader.readline(), 10))
            if isinstance(hello.get("pair"), str):
                send(writer, try_pair(hello["pair"], self.fp))
                await writer.drain()
                return
            token = hello.get("token")
            if not isinstance(token, str) or not is_paired(token):
                send(writer, {"error": "unpaired"})
                await writer.drain()
                return
            self.clients[writer] = [hashlib.sha256(token.encode()).hexdigest(), ""]
            self.wake.set()
            # the phone pings every 10 s, so silence means it is gone
            while line := await asyncio.wait_for(reader.readline(), 40):
                msg = json.loads(line)
                if msg.get("do") == "ping":
                    continue
                if not is_paired(token):
                    break
                if msg.get("do") == "apk":
                    send(writer, {"apk": base64.b64encode(self.apk).decode()})
                    continue
                try:
                    await self.act(msg)
                except (OSError, ValueError) as e:
                    send(writer, {"note": str(e)})
                self.wake.set()
        except (OSError, ValueError, AttributeError, asyncio.TimeoutError, asyncio.IncompleteReadError):
            pass  # not our phone, or the Wi-Fi dropped: the phone reconnects by itself
        finally:
            self.connections -= 1
            self.clients.pop(writer, None)
            writer.close()


def send(writer, msg):
    writer.write(json.dumps(msg).encode() + b"\n")


def tls():
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2  # the newest that Android 6 speaks
    ctx.load_cert_chain(CERT, KEY)
    return ctx


async def serve():
    service = Service()
    server = await asyncio.start_server(service.client, "0.0.0.0", PORT, ssl=tls(), limit=4096)
    print(f"DeskPanel is listening on port {PORT}", flush=True)
    asyncio.get_running_loop().add_signal_handler(signal.SIGTERM, server.close)
    loop = asyncio.ensure_future(service.broadcast())
    try:
        # broadcast() only ends by failing: let that stop the service, so systemd restarts it
        await asyncio.wait({loop, asyncio.ensure_future(server.serve_forever())}, return_when=asyncio.FIRST_COMPLETED)
        if loop.done():
            loop.result()
    except asyncio.CancelledError:
        pass


def lan_address():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        try:
            s.connect(("192.0.2.1", 9))  # sends nothing: only asks which address would be used
            return s.getsockname()[0]
        except OSError:
            return "(not connected to a network)"


def main():
    command = sys.argv[1] if len(sys.argv) > 1 else "serve"
    if command not in ("serve", "pair", "unpair"):
        sys.exit(__doc__)
    setup()
    if command == "pair":
        code = new_code()
        print(f"On the phone, type:\n\n  Computer  {lan_address()}\n  Code      {code[:5]} {code[5:]}\n\n"
              f"The code works once, for {PAIR_SECONDS // 60} minutes.")
    elif command == "unpair":
        save(PAIRED, [])
        print("Every phone is unpaired.")
    else:
        asyncio.run(serve())


if __name__ == "__main__":
    main()
