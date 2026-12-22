#!/usr/bin/env python3
"""DeskPanel: sends PC stats, media and GitHub status to a paired phone and runs its buttons.

  deskpanel.py          run the service
  deskpanel.py pair     show the address and a one-time code to type on the phone
  deskpanel.py unpair   forget every paired phone
  deskpanel.py claude-alerts on|off   let Claude Code tell the phone when it is done or needs you
"""
import asyncio, base64, fcntl, hashlib, hmac, html, json, os, re, secrets, shutil, signal, socket, ssl, struct, subprocess, sys, time
import urllib.error, urllib.parse, urllib.request
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

PORT = 8770
DIR = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "deskpanel"
CONFIG, CERT, KEY = DIR / "config.json", DIR / "cert.pem", DIR / "key.pem"
PAIRED, PAIRING = DIR / "paired.json", DIR / "pairing.json"
UNMUTE = DIR / "unmute.json"  # how to bring notifications back, should we stop in the middle of a focus round
SOCKET = DIR / "deskpanel.sock"  # where Claude Code's hook reports
ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"  # no I, L, O, 0 or 1: they look alike
PAIR_SECONDS, PAIR_TRIES, MAX_CLIENTS = 300, 5, 8
MAX_ART = 1_000_000
APK = Path(__file__).with_name("deskpanel.apk")  # the phone updates itself from this

DEFAULT_CONFIG = {
    "buttons": [
        {"label": "Claude", "icon": "chat", "run": ["claude-desktop"]},
        {"label": "Terminal", "icon": "terminal", "run": ["x-terminal-emulator"]},
        {"label": "Browser", "icon": "browser", "run": [
            "sh", "-c", 'gtk-launch "$(xdg-settings get default-web-browser)" || exec x-www-browser']},
        {"label": "Screenshot", "icon": "screenshot", "screenshot": True},
        # not Ctrl+C and Ctrl+V: in a terminal, Ctrl+C would stop the program that runs there
        {"label": "Copy", "icon": "copy", "press": "ctrl+insert"},
        {"label": "Paste", "icon": "paste", "press": "shift+insert"},
        {"label": "Power off", "icon": "power", "run": ["systemctl", "poweroff"], "confirm": True},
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
    [
        {"label": "Claude", "icon": "chat", "run": ["claude-desktop"]},
        {"label": "Usage", "icon": "chart", "open": "claude://claude.ai/settings/usage"},
    ],
    [
        {"label": "Claude", "icon": "chat", "run": ["claude-desktop"]},
        {"label": "Terminal", "icon": "terminal", "run": ["x-terminal-emulator"]},
        {"label": "Browser", "icon": "browser", "run": [
            "sh", "-c", 'gtk-launch "$(xdg-settings get default-web-browser)" || exec x-www-browser']},
        {"label": "Copy", "icon": "copy", "press": "ctrl+insert"},
        {"label": "Paste", "icon": "paste", "press": "shift+insert"},
        {"label": "Screenshot", "icon": "screenshot", "screenshot": True},
        {"label": "Power off", "icon": "power", "run": ["systemctl", "poweroff"], "confirm": True},
    ],
]
KEYS = {"ctrl": 29, "shift": 42, "insert": 110, "print": 99}  # from linux/input-event-codes.h
CLAUDE_LOGIN = Path.home() / ".claude" / ".credentials.json"
CLAUDE_SECONDS = 300
CLAUDE_SETTINGS = Path.home() / ".claude" / "settings.json"
MAX_CLIP = 100_000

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
                # version 1.3 of the app stops without it, and then it could not update itself
                "disk": [disk.used, disk.used + disk.free]}


def disks():
    """[mount point, used, total] of the real disks, the system's first."""
    found = {}
    for line in Path("/proc/mounts").read_text().splitlines():
        device, mount, kind = line.split()[:3]
        mount = re.sub(r"\\(\d{3})", lambda m: chr(int(m[1], 8)), mount)  # a space is written \040
        if not device.startswith("/dev/") or kind in ("squashfs", "iso9660") or mount.startswith(("/boot", "/snap")):
            continue
        if device not in found or len(mount) < len(found[device]):  # one disk can be mounted in several places
            found[device] = mount
    out = []
    for mount in sorted(found.values()):
        try:
            d = shutil.disk_usage(mount)
        except OSError:
            continue
        if d.total:
            out.append([mount, d.used, d.used + d.free])
    return out


class Details:
    """What only the Computer page shows. Reading every process costs time, so only while that page is open."""
    def __init__(self):
        self.ticks, self.total = {}, 0

    def read(self):
        ticks, busy, ram = {}, defaultdict(int), defaultdict(int)
        page = os.sysconf("SC_PAGE_SIZE")
        for pid in filter(str.isdigit, os.listdir("/proc")):
            try:
                name, stat = Path(f"/proc/{pid}/stat").read_text().split("(", 1)[1].rsplit(")", 1)
                resident, shared = map(int, Path(f"/proc/{pid}/statm").read_text().split()[1:3])
                if not resident:
                    continue  # a kernel thread
                f = stat.split()
                try:
                    name = os.path.basename(os.readlink(f"/proc/{pid}/exe")).removesuffix(" (deleted)")
                except OSError:
                    pass  # another user's program: its short name will do
            except (OSError, ValueError, IndexError):
                continue  # it just ended
            key = pid, f[19]  # with the start time, because numbers are used again
            ticks[key] = int(f[11]) + int(f[12])
            busy[name] += ticks[key] - self.ticks.get(key, ticks[key])
            ram[name] += (resident - shared) * page
        total = cpu_times()[0]
        spent = max(total - self.total, 1)
        self.ticks, self.total = ticks, total
        top = sorted(ram, key=lambda n: (busy[n], ram[n]), reverse=True)[:4]
        mem = {k: int(v.split()[0]) * 1024 for k, v in
               (l.split(":", 1) for l in Path("/proc/meminfo").read_text().splitlines())}
        return {"apps": [[n, round(100 * busy[n] / spent, 1), ram[n]] for n in top], "disks": disks(),
                "swap": [mem["SwapTotal"] - mem["SwapFree"], mem["SwapTotal"]],
                "uptime": int(float(Path("/proc/uptime").read_text().split()[0])), "net": net_bytes()[0]}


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
        "{{position}}", "{{mpris:length}}", "{{mpris:artUrl}}", "{{album}}")))
    rows = [r for r in (l.split("\x1f") for l in out.splitlines()) if len(r) == 9]
    if not ok or not rows:
        return None
    r = next((r for r in rows if r[2] == "Playing"), rows[0])
    return {"player": r[0], "source": r[1], "playing": r[2] == "Playing", "title": r[3][:200], "artist": r[4][:200],
            "position": seconds(r[5]), "length": seconds(r[6]), "art_url": r[7],
            "album": r[8][:200]}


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


async def read_outputs():
    """The places sound can go to: [name, description, in use]."""
    (ok, out), (_, now) = await asyncio.gather(run("pactl", "-f", "json", "list", "sinks"),
                                               run("pactl", "get-default-sink"))
    try:
        return [[s["name"], s.get("description") or s["name"], s["name"] == now.strip()] for s in json.loads(out)]
    except (ValueError, KeyError, TypeError, AttributeError):
        return []  # an old pactl can't write JSON


def web_address(subject, repo):
    """The page of a notification: GitHub only gives the address of its data."""
    m = re.fullmatch(r"https://api\.github\.com/repos/([\w.-]+/[\w.-]+)/(pulls|issues|commits)/(\w+)", subject.get("url") or "")
    if m:
        return f"https://github.com/{m[1]}/{ {'pulls': 'pull', 'commits': 'commit'}.get(m[2], m[2]) }/{m[3]}"
    return f"https://github.com/{repo}" + ("/actions" if subject.get("type") == "CheckSuite" else "")


async def read_activity():
    ok, out = await run("gh", "api", "notifications?per_page=8", timeout=20)
    return [{"title": n["subject"]["title"], "repo": n["repository"]["name"], "why": n["reason"].replace("_", " "),
             "ago": max(0, int(time.time() - epoch(n["updated_at"]))),
             "url": web_address(n["subject"], n["repository"]["full_name"])} for n in json.loads(out)] if ok else []


def epoch(iso):
    t = datetime.fromisoformat(iso.replace("Z", "+00:00"))  # Python before 3.11 doesn't know the Z
    return (t if t.tzinfo else t.replace(tzinfo=timezone.utc)).timestamp()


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
    return {"prs": prs, "activity": await read_activity()}


def parse_limits(answer):
    """[{label, percent, resets (epoch or None), window}] of the session and the week, from either known format."""
    found = {}
    for l in answer.get("limits") or []:
        found[l.get("kind")] = l.get("percent"), l.get("resets_at")
    for kind, old in (("session", "five_hour"), ("weekly_all", "seven_day")):
        if kind not in found and answer.get(old):
            found[kind] = answer[old].get("utilization"), answer[old].get("resets_at")
    return [{"label": label, "percent": round(found[kind][0] or 0), "window": window,
             "resets": epoch(found[kind][1]) if found[kind][1] else None}
            for kind, label, window in (("session", "Session", 5 * 3600), ("weekly_all", "This week", 7 * 86400))
            if kind in found]


def fetch_claude():
    """(limits or an error, seconds until asking again).

    Anthropic doesn't document this address, so it may change. The sign-in is Claude Code's own: it is only read
    here, sent only to Anthropic, and never renewed, because that could sign Claude Code out.
    """
    try:
        login = json.loads(CLAUDE_LOGIN.read_text())["claudeAiOauth"]
        token, until = login["accessToken"], login.get("expiresAt")
    except (OSError, ValueError, KeyError, TypeError):
        return {"error": "Sign in to Claude Code on the computer to see your limits here: run claude in a terminal"}, 60
    old = {"error": "Claude Code's sign-in has expired. Open Claude Code on the computer to renew it"}
    if until and until / 1000 < time.time():
        return old, 60
    request = urllib.request.Request("https://api.anthropic.com/api/oauth/usage", headers={
        "Authorization": "Bearer " + token, "anthropic-beta": "oauth-2025-04-20", "User-Agent": "DeskPanel"})
    try:
        with urllib.request.urlopen(request, timeout=15) as f:
            limits = parse_limits(json.load(f))
        return ({"limits": limits} if limits else {"error": "Claude gave an answer this version doesn't know"}), CLAUDE_SECONDS
    except urllib.error.HTTPError as e:
        if e.code == 401:
            return old, CLAUDE_SECONDS
        wait = e.headers.get("Retry-After") or ""
        return {"error": "Claude's limits can't be read now"}, max(CLAUDE_SECONDS, min(int(wait) if wait.isdigit() else 0, 3600))
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        return {"error": "Claude's limits can't be read now"}, CLAUDE_SECONDS


def pace(limit, now):
    """Adds the seconds left, and when the limit is full if work goes on as it did so far (None: not before it resets)."""
    left = max(0, limit["resets"] - now) if limit["resets"] else None
    if left == 0:
        return {**limit, "percent": 0, "left": None, "full_in": None}  # it has reset since we asked
    full_in, gone = None, limit["window"] - (left or 0)
    if left and limit["percent"] >= 10 and gone > 0:
        full_in = max(0, (100 - limit["percent"]) * gone / limit["percent"])
        full_in = round(full_in) if full_in < left else None
    return {**limit, "left": round(left) if left else None, "full_in": full_in}


# --- acting on the desktop -------------------------------------------------

class Keyboard:
    """A virtual keyboard in the kernel, which works on X11 and on every Wayland desktop."""
    def __init__(self):
        self.device = None

    async def press(self, combination):
        try:
            codes = [KEYS[k] for k in combination.split("+")]
        except KeyError:
            raise ValueError(f"config.json asks for unknown keys: {combination}") from None
        if self.device is None:
            try:
                f = os.open("/dev/uinput", os.O_WRONLY)
            except OSError:
                raise ValueError("DeskPanel may not press keys yet. Run server/install.sh again") from None
            fcntl.ioctl(f, 0x40045564, 1)  # UI_SET_EVBIT, EV_KEY
            for code in range(1, 128):  # all common keys, or the desktop won't take it for a keyboard
                fcntl.ioctl(f, 0x40045565, code)  # UI_SET_KEYBIT
            fcntl.ioctl(f, 0x405C5503, struct.pack("<HHHH80sI", 6, 0, 0, 1, b"DeskPanel", 0))  # UI_DEV_SETUP, BUS_VIRTUAL
            fcntl.ioctl(f, 0x5501)  # UI_DEV_CREATE
            self.device = f
            await asyncio.sleep(0.7)  # the desktop needs a moment to notice a new keyboard
        for code, down in [(c, 1) for c in codes] + [(c, 0) for c in reversed(codes)]:
            os.write(self.device, struct.pack("llHHi", 0, 0, 1, code, down) + bytes(24))  # the zeros end the event
            await asyncio.sleep(0.02)


def on_desktop(name):
    return name in os.environ.get("XDG_CURRENT_DESKTOP", "").split(":")


def on_wayland():
    return bool(os.environ.get("WAYLAND_DISPLAY")) or os.environ.get("XDG_SESSION_TYPE") == "wayland"


def clipboard_tool():
    """GNOME lets no background program read a Wayland clipboard, but it shares it with X11 programs."""
    if on_wayland() and not on_desktop("GNOME") and shutil.which("wl-paste"):
        return "wl"
    return "x" if shutil.which("xclip") else None


async def read_clipboard():
    """The copied text, or None: also when a password manager has marked it as secret."""
    tool = clipboard_tool()
    if not tool:
        return None
    x = ("xclip", "-selection", "clipboard", "-o")
    ok, kinds = await (run("wl-paste", "--list-types", timeout=1) if tool == "wl" else run(*x, "-t", "TARGETS", timeout=1))
    if not ok or "passwordmanagerhint" in kinds.lower() or not re.search(r"UTF8_STRING|text/plain", kinds):
        return None
    ok, text = await (run("wl-paste", "--no-newline", timeout=1) if tool == "wl"
                      else run(*x, "-t", "UTF8_STRING", timeout=1))
    return text if ok and text.strip() and len(text) <= MAX_CLIP else None


async def write_clipboard(text):
    """Fills the selection too, because Shift+Insert pastes that one in some terminals."""
    wl = clipboard_tool() == "wl"
    for cmd in ((["wl-copy"], ["wl-copy", "--primary"]) if wl
                else (["xclip", "-selection", "clipboard"], ["xclip", "-selection", "primary"])):
        p = await asyncio.create_subprocess_exec(*cmd, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
                                                 stderr=subprocess.DEVNULL, start_new_session=True)
        try:
            await asyncio.wait_for(p.communicate(text.encode()), 3)
        except asyncio.TimeoutError:
            raise ValueError("The clipboard didn't answer") from None


def list_folders(path):
    """The folders in a folder, for choosing a project on the phone. Names only, and nothing hidden."""
    if not path:
        places = [str(Path.home())] + [d[0] for d in disks() if d[0] != "/"]
        return {"path": "", "up": None, "folders": [[p, p] for p in places]}
    here = Path(path)
    if not here.is_absolute() or not here.is_dir():
        raise ValueError("That folder is gone")
    try:
        with os.scandir(here) as entries:
            names = sorted((e.name for e in entries if not e.name.startswith(".") and e.is_dir()), key=str.lower)
    except OSError:
        raise ValueError("That folder can't be opened") from None
    top = path in [p for _, p in list_folders("")["folders"]] or here.parent == here
    return {"path": path, "up": "" if top else str(here.parent), "folders": [[n, str(here / n)] for n in names[:300]]}


def github_page(remote):
    m = re.search(r"github\.com[:/]([\w.-]+/[\w.-]+?)(\.git)?/?$", remote.strip())
    return f"https://github.com/{m[1]}" if m else None


async def lock():
    _, session = await run("loginctl", "show-user", str(os.getuid()), "-p", "Display", "--value")
    ok = session.strip() and (await run("loginctl", "lock-session", session.strip()))[0]
    if not ok and not (await run("xdg-screensaver", "lock"))[0]:
        raise ValueError("This desktop can't be locked from here")


async def screens_off():
    """Any key or mouse move turns them on again."""
    if not on_wayland():
        cmd = ["xset", "dpms", "force", "off"]
    elif on_desktop("KDE"):
        cmd = ["kscreen-doctor", "-platform", "wayland", "--dpms", "off"]
    elif on_desktop("GNOME"):
        cmd = ["busctl", "--user", "set-property", "org.gnome.Mutter.DisplayConfig", "/org/gnome/Mutter/DisplayConfig",
               "org.gnome.Mutter.DisplayConfig", "PowerSaveMode", "i", "1"]
    else:
        raise ValueError("This desktop can't turn its screens off from here")
    if not (await run(*cmd))[0]:
        raise ValueError("The screens could not be turned off")


async def mute_notifications():
    """Whether this desktop's notifications are now quiet. Remembers on disk how they were."""
    if on_desktop("XFCE"):
        read = ["xfconf-query", "-c", "xfce4-notifyd", "-p", "/do-not-disturb"]
        write, quiet, normal = read + ["-n", "-t", "bool", "-s"], "true", "false"
    elif on_desktop("GNOME") or on_desktop("X-Cinnamon"):
        key = (["org.gnome.desktop.notifications", "show-banners"] if on_desktop("GNOME")
               else ["org.cinnamon.desktop.notifications", "display-notifications"])
        read, write, quiet, normal = ["gsettings", "get"] + key, ["gsettings", "set"] + key, "false", "true"
    elif shutil.which("dunstctl"):
        read, write, quiet, normal = ["dunstctl", "is-paused"], ["dunstctl", "set-paused"], "true", "false"
    else:
        return False
    if (await run(*read))[1].strip() == quiet:
        return True  # the person did that, so leave it when the round ends
    save(UNMUTE, write + [normal])
    if (await run(*write, quiet))[0]:
        return True
    UNMUTE.unlink()
    return False


async def hold_kde_quiet(seconds):
    """KDE stays quiet for as long as a program asks it to. This is that program, or None if it didn't work."""
    try:
        p = await asyncio.create_subprocess_exec("kde-inhibit", "--notifications", "sleep", str(seconds),
                                                 stdin=subprocess.DEVNULL, start_new_session=True)
    except OSError:
        return None
    try:
        await asyncio.wait_for(p.wait(), 1)
    except asyncio.TimeoutError:
        return p  # still holding
    return None


async def unmute_notifications():
    cmd = load(UNMUTE, None)
    if cmd and (await run(*cmd))[0]:
        UNMUTE.unlink()


def parse_notice(line):
    """(app, title, text) of a notification that busctl saw, or None if it is not one to show."""
    try:
        m = json.loads(line)
        data = m["payload"]["data"]
        if m.get("member") == "Notify":
            app, title, text, hints = data[0], data[3], data[4], data[6]
            if "x-canonical-private-synchronous" in hints:
                return None  # the little window of a volume or brightness key
        elif m.get("member") == "AddNotification":
            app, title, text = data[0].split(".")[-1], data[2]["title"]["data"], data[2].get("body", {}).get("data", "")
        else:
            return None
        text = html.unescape(re.sub(r"<[^>]*>", "", text))
        return (app[:60], title[:150], " ".join(text.split())[:300]) if title or text else None
    except (ValueError, KeyError, IndexError, TypeError, AttributeError):
        return None


def claude_event(e):
    """What to show for an event of Claude Code: (title, text, whether it waits for the person)."""
    where = os.path.basename(str(e.get("cwd") or "")) or "Claude Code"
    if e.get("event") == "Stop":
        return "Claude is done", f"{where}: {e.get('text') or 'finished'}", False
    if e.get("tool") == "AskUserQuestion":
        return "Claude has a question", where, True
    return "Claude needs your OK", f"{where}: {e.get('tool') or 'permission'}", True


def report_claude_event():
    """Runs inside Claude Code as its hook: says nothing and never fails, so it can't get in Claude's way."""
    try:
        e = json.load(sys.stdin)
        text = " ".join(str(e.get("last_assistant_message") or "").split())[:200]
        with socket.socket(socket.AF_UNIX) as s:
            s.settimeout(2)
            s.connect(str(SOCKET))
            s.sendall(json.dumps({"event": e.get("hook_event_name"), "cwd": e.get("cwd"), "tool": e.get("tool_name"),
                                  "text": text}).encode() + b"\n")
    except (OSError, ValueError, AttributeError):
        pass


def set_claude_alerts(on):
    """Adds or removes DeskPanel's hooks in Claude Code's settings and leaves everything else there alone."""
    path = CLAUDE_SETTINGS.resolve()
    settings = load(path, {})
    if not isinstance(settings, dict) or not isinstance(settings.get("hooks", {}), dict):
        raise ValueError("unexpected contents")
    before, hooks = json.dumps(settings), settings.setdefault("hooks", {})
    command = f"python3 '{Path(__file__).resolve()}' claude-event"
    for event in list(hooks):
        hooks[event] = [g for g in hooks[event] if "deskpanel.py" not in json.dumps(g)]
        if not hooks[event]:
            del hooks[event]
    if on:
        for event, matcher in (("Stop", None), ("PermissionRequest", None), ("PreToolUse", "AskUserQuestion")):
            group = {"hooks": [{"type": "command", "command": command, "async": True, "timeout": 10}]}
            hooks.setdefault(event, []).append({"matcher": matcher, **group} if matcher else group)
    if not hooks:
        del settings["hooks"]
    if json.dumps(settings) == before:
        return
    path.parent.mkdir(mode=0o700, exist_ok=True)
    backup = path.with_name("settings.json.before-deskpanel")
    if path.exists() and not backup.exists():
        shutil.copy2(path, backup)
    save(path, settings)


def screenshot_command():
    """How this desktop takes a picture of a rectangle, to the clipboard: a command, or None for its own Print key."""
    if on_desktop("GNOME"):
        return None  # its own tool has no command, and refuses to be called by others
    for cmd in (["spectacle", "--region", "--background", "--copy-image"], ["xfce4-screenshooter", "-r", "-c"],
                ["flameshot", "gui"], ["mate-screenshot", "-a", "-c"], ["gnome-screenshot", "-a", "-c"]):
        if shutil.which(cmd[0]):
            return cmd
    if all(map(shutil.which, ("grim", "slurp", "wl-copy"))):
        return ["sh", "-c", 'area=$(slurp) && grim -g "$area" - | wl-copy']
    raise ValueError("No screenshot tool found. On the computer: sudo apt install flameshot")


# --- service ---------------------------------------------------------------

class Service:
    def __init__(self):
        self.config, self.fp = load(CONFIG, DEFAULT_CONFIG), fingerprint()
        self.buttons = {b["label"]: b for b in self.config["buttons"]}
        self.clients, self.connections, self.children = {}, 0, set()  # clients: writer -> [token hash, art it has, page]
        self.stats, self.github, self.media = Stats(), None, None
        self.art_id, self.art = "", None
        self.apk = APK.read_bytes() if APK.exists() else b""
        self.app = hashlib.sha256(self.apk).hexdigest() if self.apk else ""
        self.wake, self.github_at = asyncio.Event(), 0
        self.details, self.outputs, self.keyboard = Details(), [], Keyboard()
        self.claude, self.claude_at = None, 0
        self.clips, self.notices, self.count = [], [], 0  # newest first, and only in memory
        self.focus = self.quiet = None  # {"phase", "end", "minutes", "muted"}, and what keeps KDE quiet
        self.forgotten = None
        self.projects = [p for p in self.config.get("projects", []) if isinstance(p, str)]

    def tell(self, title, text, stay=False, claude=False):
        """Lights up every phone."""
        for writer in self.clients:
            send(writer, {"alert": title, "text": text, "stay": stay, "claude": claude})

    async def set_focus(self, minutes):
        if self.focus and self.focus["muted"]:
            await unmute_notifications()
        if self.quiet and self.quiet.returncode is None:
            os.killpg(self.quiet.pid, signal.SIGTERM)
        self.focus = self.quiet = None
        if minutes:
            if on_desktop("KDE"):
                self.quiet = await hold_kde_quiet(60 * minutes)
            self.focus = {"phase": "focus", "minutes": minutes, "end": time.time() + 60 * minutes,
                          "muted": bool(self.quiet) or await mute_notifications()}

    async def check_focus(self):
        f = self.focus
        if not f or time.time() < f["end"]:
            return
        if f["phase"] == "break":
            self.focus, title, text = None, "Break is over", "Ready for another round?"
        else:
            rest = f["minutes"] // 5
            await self.set_focus(0)
            self.focus = {"phase": "break", "minutes": rest, "end": time.time() + 60 * rest, "muted": False}
            title, text = "Time for a break", f"{f['minutes']} minutes done. Take {rest}."
        self.tell(title, text)
        await run("notify-send", "-a", "DeskPanel", title, text)

    async def watch_clipboard(self):
        while True:
            await asyncio.sleep(1.5)
            text = await read_clipboard() if self.clients else None
            if text and text != self.forgotten and (not self.clips or self.clips[0] != text):
                self.forgotten = None
                self.clips = [text] + [c for c in self.clips if c != text][:7]

    async def watch_notices(self):
        """Listens to the desktop's own notification calls."""
        while shutil.which("busctl"):
            p = await asyncio.create_subprocess_exec(
                "busctl", "--user", "--json=short", "--match=type='method_call',member='Notify',"
                "interface='org.freedesktop.Notifications'", "--match=type='method_call',member='AddNotification',"
                "interface='org.gtk.Notifications'", "monitor", stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL, limit=16_000_000)  # an icon can come along as numbers
            try:
                while line := await p.stdout.readline():
                    self.notice(parse_notice(line))
            except ValueError:
                pass  # an even longer one: start again
            finally:
                if p.returncode is None:
                    p.kill()
            await p.wait()
            await asyncio.sleep(10)

    def notice(self, n):
        source = (self.media or {}).get("source", "")
        if not n or n[0] == "DeskPanel" or n[0].lower() == source.lower():
            return  # ours, or a player that announces every song
        if self.notices and self.notices[0]["what"] == n and time.time() - self.notices[0]["at"] < 2:
            return  # GNOME passes each one on to itself
        self.count += 1
        self.notices = [{"id": self.count, "what": n, "at": time.time()}] + self.notices[:19]
        self.wake.set()

    async def claude_reports(self, reader, writer):
        try:
            title, text, stay = claude_event(json.loads(await asyncio.wait_for(reader.readline(), 5)))
            self.tell(title, text, stay, claude=True)
        except (OSError, ValueError, AttributeError, asyncio.TimeoutError):
            pass
        finally:
            writer.close()

    def set_projects(self, projects):
        self.projects = projects
        save(CONFIG, {**load(CONFIG, DEFAULT_CONFIG), "projects": projects})  # afresh, as the person may have edited it

    async def open_project(self, path, writer):
        if not Path(path).is_dir():
            raise ValueError("That folder is gone. Hold its button to remove it")
        await self.launch(["xdg-open", path], writer=writer)
        await self.launch(["x-terminal-emulator"], path, writer)
        page = github_page((await run("git", "-C", path, "remote", "get-url", "origin"))[1])
        if page:
            await self.launch(["xdg-open", page], writer=writer)

    def tools_now(self):
        f = self.focus
        return {"focus": f and {"phase": f["phase"], "muted": f["muted"], "left": max(0, round(f["end"] - time.time()))},
                "clips": [[clip_id(c), " ".join(c[:300].split())[:120]] for c in self.clips],
                "clipboard": clipboard_tool() is not None,
                "projects": [[os.path.basename(p) or p, p] for p in self.projects]}

    async def refresh_github(self):
        try:
            self.github = await read_github()
        except (ValueError, KeyError, TypeError) as e:
            print("GitHub answer not understood:", repr(e), file=sys.stderr)
            self.github = {"error": "GitHub gave an unexpected answer"}

    async def refresh_claude(self):
        new, wait = await asyncio.to_thread(fetch_claude)
        self.claude_at = time.monotonic() + wait
        if "limits" not in new and self.claude and "limits" in self.claude:
            new = {**self.claude, "error": new["error"]}  # old numbers with a word on why beat none
        self.claude = new

    def claude_now(self):
        if not self.claude or "limits" not in self.claude:
            return self.claude
        return {**self.claude, "limits": [pace(l, time.time()) for l in self.claude["limits"]]}

    async def refresh_art(self, art_id, url):
        data = await asyncio.to_thread(fetch_art, url)
        if art_id == self.art_id:  # the track may have changed meanwhile
            self.art = base64.b64encode(data).decode() if data else None
            self.wake.set()

    async def broadcast(self):
        """Reads the computer only while a phone is watching."""
        while True:
            await self.check_focus()
            if self.clients:
                now = time.monotonic()
                if not self.github_at or now - self.github_at > max(30, self.config.get("github_seconds", 120)):
                    self.github_at = now
                    self.spawn(self.refresh_github())
                if now >= self.claude_at:
                    self.claude_at = now + CLAUDE_SECONDS
                    self.spawn(self.refresh_claude())
                pages = {c[2] for c in self.clients.values()}
                self.media, volume, (heard, mic) = await asyncio.gather(
                    read_media(), read_volume(), run("pactl", "get-source-mute", "@DEFAULT_SOURCE@"))
                self.outputs = await read_outputs() if "music" in pages else []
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
                         "mic": not mic.strip().endswith("no") if heard else None, "tools": self.tools_now(),
                         "notices": [[n["id"], *n["what"], time.strftime("%H:%M", time.localtime(n["at"]))]
                                     for n in self.notices],
                         "claude": self.claude_now(), "outputs": self.outputs,
                         "more": self.details.read() if "computer" in pages else None,
                         "keys": [{"label": k, "icon": b.get("icon", ""), "confirm": bool(b.get("confirm"))}
                                  for k, b in self.buttons.items()]}
                paired = load(PAIRED, [])
                for writer, (key, has_art, _) in list(self.clients.items()):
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

    async def launch(self, cmd, cwd=None, writer=None):
        """Starts a program, and tells the phone if it fails right away."""
        p = await asyncio.create_subprocess_exec(*cmd, cwd=cwd, stdin=subprocess.DEVNULL, start_new_session=True)

        async def watch():
            started = time.monotonic()
            if await p.wait() and time.monotonic() - started < 3 and writer in self.clients:
                send(writer, {"note": f"{cmd[0]} failed on the computer"})
        self.spawn(watch())

    async def act(self, msg, writer):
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
        elif do == "seek" and type(value) is int and 0 <= value <= ((self.media or {}).get("length") or -1):
            await run("playerctl", "-p", self.media["player"], "position", str(value))
        elif do == "output" and value in [o[0] for o in self.outputs]:
            await run("pactl", "set-default-sink", value)
        elif do == "page" and value in ("github", "claude", "home", "computer", "music", "phone", "tools", "notices"):
            if writer in self.clients:
                self.clients[writer][2] = value
        elif do == "mic":
            await run("pactl", "set-source-mute", "@DEFAULT_SOURCE@", "toggle")
        elif do == "lock":
            await lock()
        elif do == "screens":
            await screens_off()
        elif do == "focus" and type(value) is int and value in (0, 25, 50):
            await self.set_focus(value)
        elif do == "clip" and value in (ids := [clip_id(c) for c in self.clips]):
            await write_clipboard(self.clips[ids.index(value)])
            await self.keyboard.press("shift+insert")
        elif do == "forget-clips":
            # it is still in the clipboard, and KDE would even put it back there
            self.forgotten, self.clips = (self.clips or [self.forgotten])[0], []
        elif do == "forget-notices":
            self.notices = []
        elif do == "folders" and isinstance(value, str):
            send(writer, {"folders": await asyncio.to_thread(list_folders, value)})
        elif do == "project-add" and isinstance(value, str) and value not in self.projects:
            if not Path(value).is_absolute() or not Path(value).is_dir():
                raise ValueError("That folder is gone")
            self.set_projects(self.projects + [value])
        elif do == "project-remove" and value in self.projects:
            self.set_projects([p for p in self.projects if p != value])
        elif do == "project" and value in self.projects:
            await self.open_project(value, writer)
        elif do == "claude" and value in ("open", "new"):
            await self.launch(["claude-desktop"] if value == "open" else ["xdg-open", "claude://claude.ai/new"], writer=writer)
        elif do in ("button", "confirmed") and isinstance(value, str) and value in self.buttons:
            b = self.buttons[value]
            if b.get("confirm") and do != "confirmed":  # version 1.2 of the app doesn't ask
                raise ValueError(f"Update the app first to use {value}")
            if "open" in b:
                await self.launch(["xdg-open", b["open"]], writer=writer)
            elif "run" in b:
                await self.launch(b["run"], writer=writer)
            elif "press" in b:
                await self.keyboard.press(b["press"])
            elif "screenshot" in b:
                cmd = screenshot_command()
                await (self.launch(cmd, writer=writer) if cmd else self.keyboard.press("print"))
            else:  # an interactive shell, so PATH is the one from the person's own terminal
                await self.launch(["x-terminal-emulator", "-e", "bash", "-ic", b["terminal"] + "; exec bash"],
                                  Path(b.get("dir", "~")).expanduser())
        elif do == "open" and any(p["url"] == value for k in ("prs", "activity") for p in (self.github or {}).get(k, [])):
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
            self.clients[writer] = [hashlib.sha256(token.encode()).hexdigest(), "", "home"]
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
                    await self.act(msg, writer)
                except (OSError, ValueError) as e:
                    send(writer, {"note": str(e)})
                self.wake.set()
        except (OSError, ValueError, AttributeError, asyncio.TimeoutError, asyncio.IncompleteReadError):
            pass  # not our phone, or the Wi-Fi dropped: the phone reconnects by itself
        finally:
            self.connections -= 1
            self.clients.pop(writer, None)
            writer.close()


def clip_id(text):
    return hashlib.sha256(text.encode()).hexdigest()[:16]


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
    await unmute_notifications()  # should we have stopped in the middle of a focus round
    SOCKET.unlink(missing_ok=True)
    hook = await asyncio.start_unix_server(service.claude_reports, SOCKET)
    SOCKET.chmod(0o600)
    service.spawn(service.watch_clipboard())
    service.spawn(service.watch_notices())
    loop = asyncio.ensure_future(service.broadcast())
    try:
        # broadcast() only ends by failing: let that stop the service, so systemd restarts it
        await asyncio.wait({loop, asyncio.ensure_future(server.serve_forever())}, return_when=asyncio.FIRST_COMPLETED)
        if loop.done():
            loop.result()
    except asyncio.CancelledError:
        pass
    await service.set_focus(0)  # a restart must not leave notifications muted


def lan_address():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        try:
            s.connect(("192.0.2.1", 9))  # sends nothing: only asks which address would be used
            return s.getsockname()[0]
        except OSError:
            return "(not connected to a network)"


def main():
    command = sys.argv[1] if len(sys.argv) > 1 else "serve"
    if command == "claude-event":
        return report_claude_event()
    if command not in ("serve", "pair", "unpair", "claude-alerts"):
        sys.exit(__doc__)
    if command == "claude-alerts":
        try:
            return set_claude_alerts(sys.argv[2:] != ["off"])
        except (OSError, ValueError) as e:
            sys.exit(f"{CLAUDE_SETTINGS} was left as it is: {e}")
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
