"""Talks to a running DeskPanel service the way the phone does.

Run it only against a test service: it changes the volume and unpairs every phone.
  XDG_CONFIG_HOME=/tmp/test python3 deskpanel.py &
  XDG_CONFIG_HOME=/tmp/test python3 test_deskpanel.py
"""
import base64, hashlib, json, socket, ssl, time
import deskpanel as d


def connect():
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname, ctx.verify_mode = False, ssl.CERT_NONE
    ctx.maximum_version = ssl.TLSVersion.TLSv1_2  # like Android 6
    s = ctx.wrap_socket(socket.create_connection(("127.0.0.1", d.PORT), 5))
    return s, s.makefile("r"), hashlib.sha256(s.getpeercert(True)).hexdigest()


def ask(msg):
    s, f, _ = connect()
    s.sendall(json.dumps(msg).encode() + b"\n")
    line = f.readline()
    return json.loads(line) if line else None


def tap(s, f, do, value=None):
    """Sends one tap and returns everything the computer says in the next two seconds."""
    s.sendall(json.dumps({"do": do, "value": value}).encode() + b"\n")
    out, end = [], time.time() + 2
    while time.time() < end:
        out.append(json.loads(f.readline()))
    return out


# covers: only pictures may leave the computer, whatever a player names
d.DIR.mkdir(parents=True, exist_ok=True)
pic = d.DIR / "test cover.png"
pic.write_bytes(b"\x89PNG\r\n" + b"x" * 20)
assert d.fetch_art(pic.as_uri()) == pic.read_bytes()
pic.write_bytes(b"\x89PNG\r\n" + b"x" * d.MAX_ART)
assert d.fetch_art(pic.as_uri()) is None, "too big"
pic.unlink()
for url in (pic.as_uri(), "file:///etc/passwd", "http://127.0.0.1/a.png", "data:image/png,x", "https://[", ""):
    assert d.fetch_art(url) is None, url
assert [d.seconds(x) for x in ("61000000", "", "-5000000", str(2**63))] == [61, None, None, None]

# version 1.0's own buttons are replaced, edited ones are kept
new, edited = d.DEFAULT_CONFIG["buttons"], d.OLD_BUTTONS[0][:1]
for before, after in ((d.OLD_BUTTONS[0], new), (d.OLD_BUTTONS[1], new), (d.OLD_BUTTONS[2], new), (d.OLD_BUTTONS[3], new), (edited, edited)):
    d.save(d.CONFIG, {"buttons": before, "github_seconds": 60})
    d.setup()
    assert d.load(d.CONFIG, None) == {"buttons": after, "github_seconds": 60}
d.save(d.CONFIG, d.DEFAULT_CONFIG)

# Claude's limits: both formats of the answer, and what they mean for the rest of the session
iso, at = "2026-12-22T10:00:00Z", d.epoch("2026-12-22T10:00:00+00:00")
one = d.parse_limits({"limits": [{"kind": "session", "percent": 50, "resets_at": iso}, {"kind": "weekly_scoped"}]})
assert one == d.parse_limits({"five_hour": {"utilization": 50.0, "resets_at": iso}, "seven_day": None})
assert one == [{"label": "Session", "percent": 50, "window": 18000, "resets": at}]
assert d.pace(one[0], at - 3600)["full_in"] is None, "4 hours for one half: the last hour is safe"
assert d.pace(one[0], at - 4 * 3600)["full_in"] == 3600, "1 hour for one half: full an hour from now"
assert d.pace(one[0], at + 1)["percent"] == 0
assert d.parse_limits({}) == []
login = d.CLAUDE_LOGIN
d.CLAUDE_LOGIN = d.DIR / "no such file"
assert "Sign in" in d.fetch_claude()[0]["error"]
d.CLAUDE_LOGIN = d.DIR / "old login.json"
d.save(d.CLAUDE_LOGIN, {"claudeAiOauth": {"accessToken": "x", "expiresAt": 1}})
assert "expired" in d.fetch_claude()[0]["error"]
d.CLAUDE_LOGIN.unlink()
d.CLAUDE_LOGIN = login

api = "https://api.github.com/repos/a/b.c/"
for subject, page in (({"url": api + "pulls/3"}, "/pull/3"), ({"url": api + "issues/4"}, "/issues/4"),
                      ({"url": None, "type": "CheckSuite"}, "/actions"), ({"url": "https://evil.example/pulls/1"}, "")):
    assert d.web_address(subject, "a/b.c") == "https://github.com/a/b.c" + page
assert d.DEFAULT_CONFIG["buttons"][-1]["confirm"] and d.DEFAULT_CONFIG["buttons"][-1]["label"] == "Power off"
for b in d.DEFAULT_CONFIG["buttons"]:
    assert all(k in d.KEYS for k in b.get("press", "ctrl").split("+"))

call = {"member": "Notify", "payload": {"data": ["App", 0, "", "Hi", "<b>a</b> &amp;\nb", [], {}, -1]}}
assert d.parse_notice(json.dumps(call)) == ("App", "Hi", "a & b")
call["payload"]["data"][6] = {"x-canonical-private-synchronous": {"type": "s", "data": "volume"}}
assert d.parse_notice(json.dumps(call)) is None and d.parse_notice("[]") is None and d.parse_notice("x") is None
gtk = {"member": "AddNotification", "payload": {"data": ["org.x.Mail", "1", {"title": {"type": "s", "data": "New"}}]}}
assert d.parse_notice(json.dumps(gtk)) == ("Mail", "New", "")
assert d.claude_event({"event": "Stop", "cwd": "/a/shop", "text": "Fixed."}) == ("Claude is done", "shop: Fixed.", False)
assert d.claude_event({"event": "PermissionRequest", "tool": "Bash", "cwd": None})[1:] == ("Claude Code: Bash", True)
for remote in ("git@github.com:a/b.c.git\n", "https://github.com/a/b.c", "https://x@github.com/a/b.c.git"):
    assert d.github_page(remote) == "https://github.com/a/b.c"
assert d.github_page("https://gitlab.com/a/b") is None

# Claude Code's settings: what is already there stays, twice is once, and off removes only ours
old = d.CLAUDE_SETTINGS
d.CLAUDE_SETTINGS = d.DIR / "claude test" / "settings.json"
theirs = {"model": "x", "hooks": {"Stop": [{"hooks": [{"type": "command", "command": "beep"}]}]}}
d.CLAUDE_SETTINGS.parent.mkdir(exist_ok=True)
d.save(d.CLAUDE_SETTINGS, theirs)
d.set_claude_alerts(True)
once = d.load(d.CLAUDE_SETTINGS, None)
assert once["hooks"]["Stop"][0] == theirs["hooks"]["Stop"][0] and len(once["hooks"]) == 3
d.set_claude_alerts(True)
assert d.load(d.CLAUDE_SETTINGS, None) == once
d.set_claude_alerts(False)
assert d.load(d.CLAUDE_SETTINGS, None) == theirs
for f in d.CLAUDE_SETTINGS.parent.iterdir():
    f.unlink()
d.CLAUDE_SETTINGS.parent.rmdir()
d.CLAUDE_SETTINGS = old

fp = connect()[2]
assert fp == d.fingerprint()
assert ask({"token": "nope"}) == {"error": "unpaired"}
assert ask([1]) is None and ask({"do": "mute"}) == {"error": "unpaired"}

# a code dies after five wrong tries, even for the right answer
code = d.new_code()
for _ in range(d.PAIR_TRIES):
    assert "not right" in ask({"pair": "0"})["error"]
assert "No pairing code" in ask({"pair": d.proof(code, "phone", fp)})["error"]

code = d.new_code()
assert "error" in ask({"pair": d.proof(code, "phone", "someone else's certificate")})
r = ask({"pair": d.proof(code, "phone", fp)})
assert r["proof"] == d.proof(code, "computer", fp)
assert "error" in ask({"pair": d.proof(code, "phone", fp)}), "a code must work only once"

s, f, _ = connect()
s.sendall(json.dumps({"token": r["token"]}).encode() + b"\n")
state = next(m for m in map(json.loads, f) if "pc" in m)  # a cover may come first
print(json.dumps(state, indent=1))
assert 0 <= state["pc"]["cpu"] <= 100 and state["pc"]["ram"][0] < state["pc"]["ram"][1]

sent = next(m for m in tap(s, f, "apk") if "apk" in m)["apk"]
assert (hashlib.sha256(base64.b64decode(sent)).hexdigest() if sent else "") == state["app"]
assert any("note" in m for m in tap(s, f, "button", "rm -rf"))
# without the confirming tap, nothing may happen
assert any("Update the app" in m.get("note", "") for m in tap(s, f, "button", "Power off"))
for do, value in (("seek", 10**9), ("output", "nowhere"), ("page", "/etc"), ("claude", "rm"), ("focus", 7), ("clip", "x"),
                  ("project", "/etc"), ("project-add", "etc"), ("folders", "/no such")):
    assert any("note" in m for m in tap(s, f, do, value)), do
assert state["more"] is None
more = tap(s, f, "page", "computer")[-1]["more"]
print(more)
assert more["apps"] and more["disks"] and more["uptime"] > 0
assert not any("note" in m for m in tap(s, f, "page", "phone"))
first = next(m for m in tap(s, f, "folders", "") if "folders" in m)["folders"]
assert first["up"] is None and first["folders"]
here = next(m for m in tap(s, f, "folders", str(d.DIR.parent)) if "folders" in m)["folders"]
assert ["deskpanel", str(d.DIR)] in here["folders"] and here["up"]
assert tap(s, f, "project-add", str(d.DIR))[-1]["tools"]["projects"] == [["deskpanel", str(d.DIR)]]
assert d.load(d.CONFIG, None)["projects"] == [str(d.DIR)]
assert tap(s, f, "project-remove", str(d.DIR))[-1]["tools"]["projects"] == []
assert 1490 < tap(s, f, "focus", 25)[-1]["tools"]["focus"]["left"] <= 1500
assert tap(s, f, "focus", 0)[-1]["tools"]["focus"] is None
assert tap(s, f, "page", "home")[-1]["more"] is None
assert any("note" in m for m in tap(s, f, "open", "https://evil.example"))
assert any("note" in m for m in tap(s, f, "volume", 900))
if state["volume"]:
    tap(s, f, "volume", 37)
    assert tap(s, f, "ping")[-1]["volume"]["level"] == 37

d.save(d.PAIRED, [])
try:
    while f.readline():
        pass
except OSError:
    pass
assert ask({"token": r["token"]}) == {"error": "unpaired"}
print("all good")
