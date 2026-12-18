"""
Clean Your TV Master: game shelf agent for a Windows PC.

Lists the games installed on this PC (Start menu shortcuts that point into a games folder, Epic, Steam, Riot,
Battle.net), finds a cover for each, and opens one when the TV asks. The TV then switches its HDMI input to the PC.

Run:      pythonw games_agent.py          (no window; add a shortcut to it in shell:startup to start with Windows)
Config:   %USERPROFILE%\\.cleanyourtv\\games-agent.json   (created on first run: port, token, extra folders, covers)
Pair TV:  python games_agent.py --tv-config   prints the "games_pc" block for the TV's config.json

Only answers on the home network (private addresses) and only with the token. It can only open games from its own
list, never a path sent by the TV. Python 3.8+, standard library only.
"""
import hmac
import ipaddress
import json
import os
import re
import secrets
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HOME = os.path.join(os.path.expanduser("~"), ".cleanyourtv")
CONFIG = os.path.join(HOME, "games-agent.json")
COVERS = os.path.join(HOME, "game-covers")
LOG = os.path.join(HOME, "games-agent.log")
SAVED = os.path.join(HOME, "displays-saved.json")

DEFAULTS = {
    "port": 48500,
    "token": "",
    "game_dirs": [],             # added to every <drive>:\Games folder found
    "exclude": ["vortex", "uninstall", "desinstalar", "overwolf", "optiscaler", "setup", "redist", "dlss",
                "riot client", "rockstar games launcher", "launcherpatcher"],
    "tv_monitor": "",            # the TV's monitor id (e.g. "TOL2881"): the game plays only on it, then the screens come back
    "before_launch": "",         # optional: a shortcut or program run first (e.g. switch the PC's output to the TV)
    "covers": {},                # "Game name": "https://... or C:\\path\\cover.jpg"
    "search": {},                # "Game name": "name to look its cover up by" (e.g. the English title)
    "names": {},                 # "Name found": "name to show"
    "titles": {},                # "Name": "name the TV shows" (keeps the game's id, art and covers)
    "hidden": [],                # game names to leave out
}

STEAM_SKIP = {"228980"}         # Steamworks Common Redistributables


def log(msg):
    try:
        os.makedirs(HOME, exist_ok=True)
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + msg + "\n")
    except OSError:
        pass


def save_bytes(path, data):
    """Writes through a .tmp and swaps it in: a cut-off write (power, full disk) never leaves half a file behind."""
    tmp = path + ".tmp"
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, path)


def save_json_file(path, d, **kw):
    save_bytes(path, json.dumps(d, ensure_ascii=False, **kw).encode("utf-8"))


def load_config():
    os.makedirs(HOME, exist_ok=True)
    own = {}
    if os.path.exists(CONFIG):
        try:
            with open(CONFIG, encoding="utf-8") as f:
                own = json.load(f)
        except (OSError, ValueError) as e:
            # A typo in the file (an extra comma) used to stop the program with no trace. The file is kept for you to
            # fix and the program starts with a new one, so it never dies silently.
            bad = CONFIG + ".com-erro"
            try:
                os.replace(CONFIG, bad)
            except OSError:
                pass
            log("config: %s (o arquivo foi guardado como %s)" % (e, os.path.basename(bad)))
            own = {}
    if not own.get("token"):   # only your own keys are saved: the defaults stay here and can improve
        own["token"] = secrets.token_urlsafe(24)
        save_json_file(CONFIG, own, indent=2)
    cfg = dict(DEFAULTS)
    cfg.update(own)
    cfg["exclude"] = DEFAULTS["exclude"] + own.get("exclude", [])
    return cfg


# MARK: - Finding the games

def game_dirs(cfg):
    dirs = []
    for d in "CDEFGHIJ":
        p = d + ":\\Games"
        if os.path.isdir(p):
            dirs.append(p)
    dirs += [p for p in cfg.get("game_dirs", []) if os.path.isdir(p)]
    # Steam libraries and Epic installs on any drive: without them a game there was never seen running, and after
    # 2 minutes the screens came back with the game still open on the TV.
    for lib in steam_libraries():
        p = os.path.join(lib, "steamapps", "common")
        if os.path.isdir(p):
            dirs.append(p)
    for m in epic_manifests():
        p = m.get("InstallLocation", "")
        if p and os.path.isdir(p):
            dirs.append(p)
    out = []
    for p in dirs:
        n = os.path.normcase(os.path.normpath(p))
        if n not in out:
            out.append(n)
    return out


def read_shortcuts():
    """Start menu (yours, then everyone's) and Desktop shortcuts, with their targets (read by Windows itself)."""
    ps = r"""
$sh = New-Object -ComObject WScript.Shell
$roots = @(
  @{p=[Environment]::GetFolderPath('Programs'); d=3},
  @{p=[Environment]::GetFolderPath('Desktop'); d=1},
  @{p=[Environment]::GetFolderPath('CommonPrograms'); d=3},
  @{p=[Environment]::GetFolderPath('CommonDesktopDirectory'); d=1})
$out = @()
foreach ($r in $roots) {
  if (-not $r.p -or -not (Test-Path $r.p)) { continue }
  Get-ChildItem $r.p -Filter *.lnk -Recurse -Depth $r.d -ErrorAction SilentlyContinue | ForEach-Object {
    try { $l = $sh.CreateShortcut($_.FullName)
      $out += [pscustomobject]@{ file=$_.FullName; name=$_.BaseName; folder=$_.Directory.Name; target=$l.TargetPath; args=$l.Arguments; icon=$l.IconLocation }
    } catch {}
  }
}
$out | ConvertTo-Json -Compress
"""
    flags = 0x08000000 if os.name == "nt" else 0   # CREATE_NO_WINDOW
    r = subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", ps],
                       capture_output=True, text=True, encoding="utf-8", errors="replace", creationflags=flags, timeout=120)
    text = r.stdout.strip()
    if not text:
        return []
    data = json.loads(text)
    return data if isinstance(data, list) else [data]


def pretty(name):
    name = re.sub(r"[_]+", " ", name)
    name = re.sub(r"(?<=[a-z])(?=[A-Z0-9])", " ", name)   # DetroitBecomeHuman -> Detroit Become Human
    return re.sub(r"\s+", " ", name).strip()


def norm(name):
    n = re.sub(r"[^a-z0-9]", "", name.lower())
    return re.sub(r"^gta(?=[a-z0-9])", "grandtheftauto", n)


def steam_libraries():
    try:
        import winreg
        k = winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Valve\Steam")
        steam = winreg.QueryValueEx(k, "SteamPath")[0]
    except Exception:
        return []
    libs = {os.path.normpath(steam)}
    for vdf in (os.path.join(steam, "config", "libraryfolders.vdf"), os.path.join(steam, "steamapps", "libraryfolders.vdf")):
        try:
            with open(vdf, encoding="utf-8", errors="replace") as f:
                for m in re.finditer(r'"path"\s+"([^"]+)"', f.read()):
                    libs.add(os.path.normpath(m.group(1).replace("\\\\", "\\")))
        except OSError:
            pass
    for d in "CDEFGHIJ":   # libraries Steam forgot about
        for p in (d + ":\\SteamLibrary", d + ":\\Games\\SteamLibrary"):
            if os.path.isdir(p):
                libs.add(os.path.normpath(p))
    return sorted(libs)


def steam_games():
    out = []
    seen = set()
    for lib in steam_libraries():
        apps = os.path.join(lib, "steamapps")
        try:
            names = os.listdir(apps)
        except OSError:   # a library on a drive that is unplugged
            continue
        for fn in names:
            if not (fn.startswith("appmanifest_") and fn.endswith(".acf")):
                continue
            try:
                with open(os.path.join(apps, fn), encoding="utf-8", errors="replace") as f:
                    t = f.read()
            except OSError:
                continue
            appid = re.search(r'"appid"\s+"(\d+)"', t)
            name = re.search(r'"name"\s+"([^"]+)"', t)
            if not appid or not name or appid.group(1) in STEAM_SKIP or appid.group(1) in seen:
                continue
            seen.add(appid.group(1))
            out.append({"name": name.group(1), "source": "Steam", "launch": "steam://rungameid/" + appid.group(1),
                        "steam": appid.group(1)})
    return out


def epic_manifests():
    d = r"C:\ProgramData\Epic\EpicGamesLauncher\Data\Manifests"
    out = []
    try:
        names = os.listdir(d)
    except OSError:
        return out
    for fn in names:
        if not fn.endswith(".item"):
            continue
        try:
            with open(os.path.join(d, fn), encoding="utf-8") as f:
                out.append(json.load(f))
        except (OSError, ValueError):
            continue
    return out


def epic_games():
    out = []
    for m in epic_manifests():
        if not m.get("AppName") or "UE_" in m.get("AppName", ""):
            continue
        out.append({"name": m.get("DisplayName", m["AppName"]), "source": "Epic",
                    "launch": "com.epicgames.launcher://apps/%s?action=launch&silent=true" % m["AppName"]})
    return out


def battlenet():
    for base in ("E:\\Games\\Battle.net", "C:\\Program Files (x86)\\Battle.net", "D:\\Games\\Battle.net"):
        exe = os.path.join(base, "Battle.net Launcher.exe")
        if os.path.exists(exe):
            return [{"name": "Battle.net", "source": "Battle.net", "launch": exe}]
    return []


def scan(cfg):
    dirs = game_dirs(cfg)
    exclude = [e.lower() for e in cfg.get("exclude", [])]
    hidden = {norm(h) for h in cfg.get("hidden", [])}
    games, keys, names = [], set(), set()

    renames = cfg.get("names", {})

    def add(g, key):
        g["name"] = renames.get(g["name"], g["name"])   # your own name for it ("Hookshot" -> the game it runs)
        n = norm(g["name"])
        if not n or n in hidden or key in keys or n in names:
            return
        keys.add(key)
        names.add(n)
        games.append(g)

    try:
        links = read_shortcuts()
    except Exception as e:
        log("shortcuts: %s" % e)
        links = []
    # A folder of your own ("Meus Jogos") names games best: it goes first.
    links.sort(key=lambda l: 0 if "jogo" in (l.get("folder") or "").lower() or "game" in (l.get("folder") or "").lower() else 1)
    for l in links:
        target, args = l.get("target") or "", l.get("args") or ""
        both = (target + " " + args).lower()
        if (l.get("folder") or "").lower() in ("startup", "inicializar"):   # runs at sign-in, not a game
            continue
        if any(e in l["name"].lower() or e in os.path.basename(target).lower() for e in exclude):
            continue
        in_games = any(d in os.path.normcase(both) for d in dirs)
        store = "epicgames.launcher://" in both or "--launch-product=" in both or "steam://" in both
        if not (in_games or store):
            continue
        source = "Epic" if "epicgames" in both else "Riot" if "launch-product" in both else "Steam" if "steam://" in both else "PC"
        add({"name": pretty(l["name"]), "source": source, "launch": l["file"], "target": target}, os.path.normcase(target) + "|" + args.lower())
    for g in epic_games() + steam_games() + battlenet():
        add(g, g["launch"].lower())
    for g in games:   # stable ids: the TV keeps covers by address, so an id must always mean the same game
        g["id"] = norm(g["name"])
    return sorted(games, key=lambda g: g["name"].lower())


# MARK: - Covers (portrait art from the Steam store, cached on disk)

UA = {"User-Agent": "CleanYourTV-Games/1.0"}


def fetch(url, timeout=12):
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def steam_portrait(appid):
    """The game's portrait capsule, wherever Steam keeps it now (newer games use hashed paths)."""
    q = json.dumps({"ids": [{"appid": int(appid)}], "context": {"language": "english", "country_code": "US"},
                    "data_request": {"include_assets": True}})
    try:
        data = json.loads(fetch("https://api.steampowered.com/IStoreBrowseService/GetItems/v1/?input_json=" + urllib.parse.quote(q)))
        assets = data["response"]["store_items"][0]["assets"]
        fmt = assets["asset_url_format"]
        for key in ("library_capsule_2x", "library_capsule", "main_capsule", "header"):
            if assets.get(key):
                return "https://shared.cloudflare.steamstatic.com/store_item_assets/" + fmt.replace("${FILENAME}", assets[key])
    except Exception as e:
        log("steam assets %s: %s" % (appid, e))
    return None


def steam_id_for(name):
    name = re.sub(r"\b(\d{3,4}p|4k|enhanced|deluxe edition|premium edition)\b", "", name, flags=re.I).strip() or name
    q = urllib.parse.quote(name)
    try:
        data = json.loads(fetch("https://store.steampowered.com/api/storesearch/?term=%s&l=english&cc=US" % q))
    except Exception:
        return None
    items = data.get("items") or []
    want = norm(name)
    for it in items:   # the closest name first
        if norm(it.get("name", "")) == want:
            return str(it["id"])
    for it in items:   # only a clear match: a wrong cover is worse than the name on a plain card
        got = norm(it.get("name", ""))
        if len(want) >= 6 and len(got) >= 6 and (got.startswith(want) or want.startswith(got)) and abs(len(got) - len(want)) <= 10:
            return str(it["id"])
    return None


def cover_path(g):
    return os.path.join(COVERS, norm(g["name"]) + ".jpg")


def make_cover(g, cfg):
    os.makedirs(COVERS, exist_ok=True)
    path = cover_path(g)
    if os.path.exists(path) and os.path.getsize(path) > 1000:
        return path
    own = cfg.get("covers", {}).get(g["name"])
    try:
        if own:
            data = fetch(own) if own.startswith("http") else read_file(own)
        else:
            appid = g.get("steam") or steam_id_for(cfg.get("search", {}).get(g["name"], g["name"]))
            if not appid:
                return None
            data = None
            urls = [steam_portrait(appid), "https://cdn.cloudflare.steamstatic.com/steam/apps/%s/library_600x900.jpg" % appid]
            for url in [u for u in urls if u]:
                try:
                    data = fetch(url)
                    if data and len(data) > 1000:
                        break
                except Exception:
                    data = None
            if not data:
                return None
        save_bytes(path, data)
        return path
    except Exception as e:
        log("cover %s: %s" % (g["name"], e))
        return None


# MARK: - Wide art for the TV's background (Steam's library hero), and when each game was last played

ART = os.path.join(HOME, "game-art")
ART_OWN = os.path.join(HOME, "game-art-own")
PLAYED = os.path.join(HOME, "games-played.json")
PLAYTIME = os.path.join(HOME, "games-time.json")      # seconds played, counted for games opened from the TV
SESSIONS = os.path.join(HOME, "games-sessions.json")  # list of play sessions: {id, name, start, end, sec}
TRAILERS = os.path.join(HOME, "games-trailer.json")   # game id -> YouTube id of its trailer
DATA_LOCK = threading.Lock()


def make_art(g, cfg):
    """A wide picture of the game for the TV's background: your own (game-art-own/<name>.jpg) or Steam's hero."""
    for d in (ART_OWN, ART):
        p = os.path.join(d, norm(g["name"]) + ".jpg")
        if os.path.exists(p) and os.path.getsize(p) > 1000:
            return p
    miss = os.path.join(ART, norm(g["name"]) + ".none")
    if os.path.exists(miss) and time.time() - os.path.getmtime(miss) < 7 * 86400:
        return None
    os.makedirs(ART, exist_ok=True)
    appid = g.get("steam") or steam_id_for(cfg.get("search", {}).get(g["name"], g["name"]))
    for url in ["https://cdn.cloudflare.steamstatic.com/steam/apps/%s/library_hero.jpg" % appid,
                "https://cdn.cloudflare.steamstatic.com/steam/apps/%s/page_bg_generated_v6b.jpg" % appid] if appid else []:
        try:
            data = fetch(url)
            if data and len(data) > 5000:
                path = os.path.join(ART, norm(g["name"]) + ".jpg")
                save_bytes(path, data)
                return path
        except Exception:
            pass
    open(miss, "w").close()   # no wide art: the TV uses the cover; asked again in a week
    return None


def make_art_b(g, cfg):
    """Image B, a second wide picture the TV shows every other 10 minutes for variety: your own
    (game-art-own/<name>.b.jpg), else Steam's other one (the library hero when A is your own picture, else a
    screenshot from the game's store page). Only for games whose Steam page is known, so it is never another game's."""
    name = norm(g["name"])
    own = os.path.join(ART_OWN, name + ".b.jpg")
    if os.path.exists(own) and os.path.getsize(own) > 1000:
        return own
    path = os.path.join(ART, name + ".b.jpg")
    if os.path.exists(path) and os.path.getsize(path) > 1000:
        return path
    miss = os.path.join(ART, name + ".b.none")
    if os.path.exists(miss) and time.time() - os.path.getmtime(miss) < 7 * 86400:
        return None
    # The same Steam page image A came from (its hero is on disk), or one you named in "search".
    trusted = g["name"] in cfg.get("search", {}) or os.path.exists(os.path.join(ART, name + ".jpg"))
    appid = g.get("steam") or (steam_id_for(cfg.get("search", {}).get(g["name"], g["name"])) if trusted else None)
    urls = []
    if appid:
        if os.path.exists(os.path.join(ART_OWN, name + ".jpg")):
            urls.append("https://cdn.cloudflare.steamstatic.com/steam/apps/%s/library_hero.jpg" % appid)
        try:
            d = json.loads(fetch("https://store.steampowered.com/api/appdetails?appids=%s&filters=screenshots" % appid))
            shots = (d.get(str(appid), {}).get("data") or {}).get("screenshots") or []
            urls += [s["path_full"] for s in shots[:3] if s.get("path_full")]
        except Exception:
            pass
    os.makedirs(ART, exist_ok=True)
    for url in urls:
        try:
            data = fetch(url)
            if data and len(data) > 5000:
                save_bytes(path, data)
                return path
        except Exception:
            pass
    open(miss, "w").close()   # no image B: the TV keeps image A; asked again in a week
    return None


def read_file(path):
    with open(path, "rb") as f:
        return f.read()


def played_on_tv():
    with DATA_LOCK:
        try:
            with open(PLAYED, encoding="utf-8") as f:
                return json.load(f)
        except (OSError, ValueError):
            return {}


def mark_played(g):
    with DATA_LOCK:
        try:
            with open(PLAYED, encoding="utf-8") as f:
                d = json.load(f)
        except (OSError, ValueError):
            d = {}
        d[g["id"]] = int(time.time())
        try:
            save_json_file(PLAYED, d)
        except OSError as e:
            log("played: %s" % e)


def _read_json_unlocked(path, default=None):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except OSError:
        return {} if default is None else default
    except ValueError:   # damaged: kept aside so the next save doesn't wipe the history for good
        try:
            os.replace(path, path + ".com-erro")
        except OSError:
            pass
        return {} if default is None else default


def read_json(path, default=None):
    with DATA_LOCK:
        return _read_json_unlocked(path, default)


def write_json(path, d):
    with DATA_LOCK:
        try:
            save_json_file(path, d)
        except OSError as e:
            log("%s: %s" % (os.path.basename(path), e))


def _seed_sessions_from_log():
    """One-time import of historical sessions from games-agent.log so the calendar starts populated."""
    if os.path.exists(SESSIONS) or not os.path.exists(LOG):
        return []
    import datetime
    cfg = load_config()
    renames = cfg.get("names", {})
    titles = cfg.get("titles", {})
    sessions = []
    active = {}   # game_name -> start_ts
    try:
        with open(LOG, encoding="utf-8", errors="replace") as f:
            for line in f:
                m = re.match(r"^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}) (.+)$", line.strip())
                if not m:
                    continue
                try:
                    ts = int(datetime.datetime.strptime(m.group(1), "%Y-%m-%d %H:%M:%S").timestamp())
                except ValueError:
                    continue
                msg = m.group(2)
                if msg.startswith("launch "):
                    gname = msg[7:].split(" -> ")[0].strip()
                    active[gname] = ts
                elif msg.startswith("game closed: "):
                    gname = msg[13:].strip()
                    t0 = active.pop(gname, None)
                    if t0 and 30 <= ts - t0 <= 16 * 3600:
                        canon = renames.get(gname, gname)
                        gid = norm(canon)
                        sessions.append({
                            "id": gid,
                            "name": titles.get(canon, canon),
                            "start": t0,
                            "end": ts,
                            "sec": int(ts - t0),
                        })
                elif msg.startswith("start failed: ") or msg.startswith("listening on "):
                    active.clear()
    except OSError:
        return []
    if sessions:
        try:
            save_json_file(SESSIONS, sessions)
        except OSError:
            pass
    return sessions


def read_sessions():
    with DATA_LOCK:
        data = _read_json_unlocked(SESSIONS, default=None)
        if isinstance(data, list):
            return data
    return _seed_sessions_from_log()


def add_playtime(g, seconds, start_ts=None, end_ts=None):
    sec = max(0, int(round(seconds)))
    with DATA_LOCK:
        d = _read_json_unlocked(PLAYTIME)
        d[g["id"]] = int(d.get(g["id"], 0) + sec)
        try:
            save_json_file(PLAYTIME, d)
        except OSError as e:
            log("games-time.json: %s" % e)
        if sec >= 30:
            sess = _read_json_unlocked(SESSIONS, default=[])
            if not isinstance(sess, list):
                sess = []
            now_ts = int(end_ts or time.time())
            s_ts = int(start_ts or (now_ts - sec))
            sess.append({
                "id": g["id"],
                "name": g["name"],
                "start": s_ts,
                "end": now_ts,
                "sec": sec,
            })
            try:
                save_json_file(SESSIONS, sess[-2000:])   # keep up to 2000 sessions
            except OSError as e:
                log("games-sessions.json: %s" % e)


def steam_playtime():
    """appid -> minutes played, from Steam's own record (localconfig.vdf of each Steam account on this PC)."""
    out = {}
    for text in steam_localconfigs():
        for m in re.finditer(r'"(\d+)"\s*\{[^{}]*?"Playtime"\s+"(\d+)"', text):
            out[m.group(1)] = max(out.get(m.group(1), 0), int(m.group(2)))
    return out


def seconds_played(items):
    """Each game's seconds: Steam's playtime, or the time counted when it was opened from the TV."""
    mine, steam = read_json(PLAYTIME), steam_playtime()
    out = {}
    for g in items:
        out[g["id"]] = int(max(mine.get(g["id"], 0), steam.get(g.get("steam") or "", 0) * 60))
    return out


def hours_played(items):
    return {gid: round(sec / 3600, 1) for gid, sec in seconds_played(items).items()}


def build_stats(items, cfg):
    """Metrics and calendar data by day (YYYY-MM-DD) for the TV's Games Calendar screen."""
    sessions = read_sessions()
    titles = cfg.get("titles", {})
    name_by_id = {g["id"]: titles.get(g["name"], g["name"]) for g in items}
    by_game = {}
    days = {}
    total_sec = 0
    for s in sessions:
        gid = s.get("id", "")
        sec = int(s.get("sec", 0))
        start = int(s.get("start", 0))
        if not gid or sec <= 0 or start <= 0:
            continue
        gname = name_by_id.get(gid) or titles.get(s.get("name", ""), s.get("name", gid))
        total_sec += sec
        bg = by_game.setdefault(gid, {"id": gid, "name": gname, "sec": 0, "sessions": 0, "last": 0})
        bg["sec"] += sec
        bg["sessions"] += 1
        bg["last"] = max(bg["last"], start)
        day_key = time.strftime("%Y-%m-%d", time.localtime(start))
        d = days.setdefault(day_key, {"sec": 0, "sessions": []})
        d["sec"] += sec
        d["sessions"].append({"id": gid, "name": gname, "start": start, "sec": sec})
    for d in days.values():
        d["sessions"].sort(key=lambda x: x["start"])
    ranking = sorted(by_game.values(), key=lambda x: (-x["sec"], -x["last"]))
    return {
        "total_sec": total_sec,
        "total_sessions": sum(x["sessions"] for x in ranking),
        "days_played": len(days),
        "by_game": ranking,
        "days": days,
    }


def trailer(g, cfg):
    """The YouTube id of the game's trailer: a search on YouTube, Portuguese first (dubbed, then subtitled); cached."""
    own = cfg.get("trailers", {}).get(g["name"])   # your pick in games-agent.json: "trailers": {"Game": "<YouTube id>"}
    if own:
        return own
    cache = read_json(TRAILERS)
    if cache.get(g["id"]):
        return cache[g["id"]]
    name = cfg.get("search", {}).get(g["name"], g["name"])
    key = None
    for q in (name + " trailer dublado", name + " trailer legendado", name + " official trailer"):
        try:
            html = fetch("https://www.youtube.com/results?hl=pt-BR&gl=BR&search_query=" + urllib.parse.quote(q)).decode("utf-8", "replace")
        except Exception as e:
            log("trailer: %s" % e)
            continue
        for m in re.finditer(r'"videoRenderer":\{"videoId":"([\w-]{11})".{0,1500}?"title":\{"runs":\[\{"text":"([^"]*)"', html):
            title = m.group(2).lower()
            if "trailer" in title and not any(w in title for w in ("react", "reação", "review", "análise", "gameplay walkthrough")):
                key = m.group(1)
                break
        if key:
            break
    if key:
        cache[g["id"]] = key
        write_json(TRAILERS, cache)
    return key


def steam_localconfigs():
    try:
        import winreg
        k = winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Valve\Steam")
        steam = winreg.QueryValueEx(k, "SteamPath")[0]
    except Exception:
        return
    root = os.path.join(steam, "userdata")
    for user in os.listdir(root) if os.path.isdir(root) else []:
        try:
            with open(os.path.join(root, user, "config", "localconfig.vdf"), encoding="utf-8", errors="replace") as f:
                yield f.read()
        except OSError:
            continue


def steam_last_played():
    """appid -> last time played, from Steam's own record (localconfig.vdf of each Steam account on this PC)."""
    out = {}
    try:
        import winreg
        k = winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Valve\Steam")
        steam = winreg.QueryValueEx(k, "SteamPath")[0]
    except Exception:
        return out
    root = os.path.join(steam, "userdata")
    for user in os.listdir(root) if os.path.isdir(root) else []:
        vdf = os.path.join(root, user, "config", "localconfig.vdf")
        try:
            with open(vdf, encoding="utf-8", errors="replace") as f:
                text = f.read()
        except OSError:
            continue
        for m in re.finditer(r'"(\d+)"\s*\{[^{}]*?"LastPlayed"\s+"(\d+)"', text):
            out[m.group(1)] = max(out.get(m.group(1), 0), int(m.group(2)))
    return out


def windows_last_run():
    """Path -> last run, from Windows' own list of programs and shortcuts opened (UserAssist, names in ROT13)."""
    import codecs
    out = {}
    try:
        import winreg
        base = r"Software\Microsoft\Windows\CurrentVersion\Explorer\UserAssist"
        top = winreg.OpenKey(winreg.HKEY_CURRENT_USER, base)
        for i in range(winreg.QueryInfoKey(top)[0]):
            try:
                k = winreg.OpenKey(top, winreg.EnumKey(top, i) + "\\Count")
            except OSError:
                continue
            for j in range(winreg.QueryInfoKey(k)[1]):
                name, data, _ = winreg.EnumValue(k, j)
                if not isinstance(data, bytes) or len(data) < 68:
                    continue
                ft = int.from_bytes(data[60:68], "little")
                if ft:
                    path = os.path.normcase(codecs.decode(name, "rot13"))
                    out[path] = max(out.get(path, 0), int(ft / 10_000_000 - 11644473600))
    except Exception as e:
        log("userassist: %s" % e)
    return out


def last_played(cfg, items):
    """Each game's last play (0 = never seen): opened from the TV, Steam's record, or Windows' record."""
    tv, steam, win = played_on_tv(), steam_last_played(), windows_last_run()
    out = {}
    for g in items:
        t = tv.get(g["id"], 0)
        if g.get("steam"):
            t = max(t, steam.get(g["steam"], 0))
        launch = os.path.normcase(g.get("launch", ""))
        for key in (launch, os.path.normcase(g.get("target", ""))):
            if key:
                t = max(t, win.get(key, 0), max((v for p, v in win.items() if p.endswith(os.path.basename(key)) and len(os.path.basename(key)) > 4), default=0))
        out[g["id"]] = t
    return out


# MARK: - Server

STATE = {"games": [], "at": 0}
LOCK = threading.Lock()


SCAN_LOCK = threading.Lock()


def games(cfg, fresh=False):
    with LOCK:
        have, stale = STATE["games"], fresh or time.time() - STATE["at"] > 300
    if have and not stale:
        return have
    if have and not fresh:
        # Stale but usable: answered now, refreshed in the background (the scan can take up to a minute, and the TV's
        # status checks used to wait for it).
        if SCAN_LOCK.acquire(blocking=False):
            def bg():
                try:
                    found = scan(cfg)
                    with LOCK:
                        STATE["games"], STATE["at"] = found, time.time()
                except Exception as e:
                    log("scan: %s" % e)
                finally:
                    SCAN_LOCK.release()
            threading.Thread(target=bg, daemon=True).start()
        return have
    with SCAN_LOCK:   # first time, or asked fresh: one scan, a second caller reuses it
        with LOCK:
            if STATE["games"] and not fresh and time.time() - STATE["at"] <= 300:
                return STATE["games"]
        found = scan(cfg)
        with LOCK:
            STATE["games"], STATE["at"] = found, time.time()
        return found


def warm_covers(cfg):
    for g in games(cfg):
        make_cover(g, cfg)
        make_art(g, cfg)


def private(addr):
    try:
        ip = ipaddress.ip_address(addr)
        return ip.is_private or ip.is_loopback
    except ValueError:
        return False


LAUNCHERS = ("\\battle.net\\", "\\riot client\\", "\\epic games\\launcher", "\\overwolf\\", "\\vortex",
             "\\steam.exe", "steamwebhelper", "\\ubisoft game launcher\\", "rockstar games launcher", "\\nswtl")


def game_running(cfg):
    import displays
    dirs = game_dirs(cfg)
    for p in displays.process_paths():
        n = os.path.normcase(p)
        if any(n.startswith(d + "\\") for d in dirs) and not any(x in n for x in LAUNCHERS):
            return True
    return False


RESTORE_LOCK = threading.Lock()


def restore_screens(gen=None):
    """gen: the launch this restore belongs to. A watcher left over from an earlier game must not take the screens
    away from a game opened since (it did: the TV showed "no signal" when Zelda was reopened right after closing)."""
    # Closing a game makes two watchers restore at nearly the same moment; interleaved, they could leave the screens
    # in a wrong layout. One at a time: the second finds nothing saved and does nothing.
    with RESTORE_LOCK:
        if gen is not None and RUN.get("gen", 0) != gen:
            log("restore skipped: a newer game was opened")
            return
        try:
            import displays
            if displays.restore(SAVED):
                log("screens restored")
        except Exception as e:
            log("restore: %s" % e)
        try:
            import audio
            note = audio.restore(SAVED + ".audio")
            if note:
                log("audio: " + note)
        except Exception as e:
            log("audio restore: %s" % e)


def watch_game(cfg, gen=None):
    """Puts the screens back once the game has closed (or if it never started); one watcher per launch, and it
    stands down as soon as another game is opened."""
    try:
        start, seen, gone = time.time(), False, 0
        while True:
            time.sleep(10)
            if gen is not None and RUN.get("gen", 0) != gen:
                return
            if game_running(cfg):
                seen, gone = True, 0
            elif seen:
                gone += 1
                if gone >= 2:
                    break
            elif time.time() - start > 240:
                break
        restore_screens(gen)
    except Exception as e:
        log("watch: %s" % e)


def tv_sound(tv_monitor):
    """The TV's speakers become the PC's sound output while the game is on the TV (its output shows up a few seconds
    after the screen does, so it is looked for for a while)."""
    try:
        import audio
        import displays
        tv = displays.find_tv(tv_monitor)
        name = displays.friendly(tv) if tv else ""
        for _ in range(10):
            note = audio.to_tv(name, SAVED + ".audio")
            if note.startswith("som"):
                break
            time.sleep(1)
        log("audio: " + note)
    except Exception as e:
        log("audio: %s" % e)


RUN = {"state": "idle", "game": "", "error": "", "at": 0, "gen": 0, "extra_dirs": [], "extra_exes": []}


POPUPS = ("clickmonitorddc",)   # tools whose on-screen notice pops up when the screens switch, over the game


def hide_popups(cfg):
    """Hides the visible windows of tools that pop a notice over the game when the screens switch (ClickMonitorDDC
    shows its brightness box). Only hidden, never closed: the tool keeps running and shows them again later."""
    names = tuple(n.lower() for n in cfg.get("hide_popups", POPUPS))
    if not names:
        return
    try:
        import ctypes
        from ctypes import wintypes
        u = ctypes.windll.user32
        pids = set()
        out = subprocess.run(["tasklist", "/fo", "csv", "/nh"], capture_output=True, text=True,
                             creationflags=0x08000000).stdout
        for line in out.splitlines():
            parts = [x.strip('"') for x in line.split('","')]
            if len(parts) > 1 and parts[0].lower().startswith(names):
                pids.add(int(parts[1]))
        if not pids:
            return
        hidden = []

        def each(h, _):
            pid = wintypes.DWORD()
            u.GetWindowThreadProcessId(h, ctypes.byref(pid))
            if pid.value in pids and u.IsWindowVisible(h):
                u.ShowWindow(h, 0)
                hidden.append(h)
            return True

        u.EnumWindows(ctypes.WINFUNCTYPE(ctypes.c_bool, wintypes.HWND, wintypes.LPARAM)(each), 0)
        if hidden:
            log("popups hidden: %d" % len(hidden))
    except Exception as e:
        log("popups: %s" % e)


def park_cursor():
    """The mouse arrow sits in the middle of the TV over the game: it goes to the bottom-right corner, out of sight."""
    try:
        import ctypes
        u = ctypes.windll.user32
        # the virtual screen (all screens together; during a game the TV is the only one)
        x, y, w, h = (u.GetSystemMetrics(i) for i in (76, 77, 78, 79))
        u.SetCursorPos(x + w - 1, y + h - 1)
    except Exception as e:
        log("cursor: %s" % e)


def check_start(g, cfg, gen=None):
    """
    After a launch from the TV: the game must start (a process under the game folders) and show a full-screen window.
    If it doesn't, the PC's screens go back and the TV hears it (/api/status says "failed") and returns to its games.
    """
    t0 = time.time()
    start_wait, show_wait = float(cfg.get("start_timeout", 120)), float(cfg.get("fullscreen_timeout", 150))
    seen = None
    while True:
        time.sleep(3)
        if RUN.get("at") != t0 and RUN.get("at", 0) > t0:
            return   # another launch took over
        pids = game_pids(cfg)
        if pids and seen is None:
            seen = time.time()
        if pids:
            try:
                import displays
                hide_popups(cfg)
                front = displays.bring_to_front(pids)   # the game in front of everything, with the controller's focus
                if displays.fullscreen_window(pids):
                    for _ in range(4):   # games often lose the focus while they load: put it back a few times
                        time.sleep(2)
                        hide_popups(cfg)
                        front = displays.bring_to_front(game_pids(cfg) or pids)
                        park_cursor()
                    RUN.update(state="playing")
                    log("start ok: %s%s" % (g["name"], "" if front else " (not in front)"))
                    return watch_until_closed(g, cfg, t0, gen)
            except Exception as e:
                log("fullscreen check: %s" % e)
        if seen is None and time.time() - t0 > start_wait:
            return start_failed(g, "o jogo não abriu em 2 minutos. Abra o jogo uma vez direto no PC para ver se ele pede atualização ou login", gen)
        if seen is not None and not pids and time.time() - seen > 5:
            return start_failed(g, "o jogo fechou logo depois de abrir. Abra o jogo uma vez direto no PC para ver o que ele pede", gen)
        if seen is not None and time.time() - seen > show_wait:
            return start_failed(g, "o jogo não ficou em tela cheia. No PC, ligue a tela cheia nas opções de vídeo do jogo", gen)


def watch_until_closed(g, cfg, t0, gen=None):
    """The game is on: once it closes, the PC's screens go back and /api/status says "closed" (the TV goes Home)."""
    gone = 0
    while True:
        time.sleep(2)
        if RUN.get("at", 0) > t0:
            return   # another game was opened meanwhile
        gone = 0 if game_pids(cfg) else gone + 1
        if gone >= 2:
            break
    if gen is not None and RUN.get("gen", 0) != gen:
        return   # another game was opened meanwhile: it owns the screens now
    log("game closed: %s" % g["name"])
    RUN.update(state="closed")   # first: the TV leaves the PC's input and goes Home while the screens come back
    now = time.time()
    add_playtime(g, now - t0 - 4, start_ts=t0, end_ts=now)   # minus the last checks after it closed
    restore_screens(gen)


def start_failed(g, why, gen=None):
    if gen is not None and RUN.get("gen", 0) != gen:
        return   # an older launch: a newer game owns the screens
    log("start failed: %s (%s)" % (g["name"], why))
    RUN.update(state="failed", error=why)
    restore_screens(gen)


def wake_tv(cfg):
    """Sends Wake-on-LAN to the TV and, if ADB is reachable, wakes the screen so HDMI switches cleanly."""
    mac = re.sub(r"[^0-9a-fA-F]", "", cfg.get("tv_mac", ""))
    if len(mac) == 12:
        try:
            pkt = b"\xff" * 6 + bytes.fromhex(mac) * 16
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            s.sendto(pkt, ("255.255.255.255", 9))
            s.close()
        except OSError as e:
            log("wake_tv wol: %s" % e)
    ip = cfg.get("tv_ip", "").strip()
    adb = r"D:\Claude\_tools\android-build\android-sdk\platform-tools\adb.exe"
    if ip and os.path.exists(adb):
        hide = 0x08000000
        target = ip if ":" in ip else ip + ":5555"
        for _ in range(3):
            try:
                r = subprocess.run([adb, "connect", target], capture_output=True, text=True,
                                   creationflags=hide, timeout=4)
                if "connected" in (r.stdout + r.stderr).lower():
                    subprocess.run([adb, "-s", target, "shell", "input", "keyevent", "KEYCODE_WAKEUP"],
                                   capture_output=True, creationflags=hide, timeout=4)
                    hdmi_uri = cfg.get("tv_hdmi_uri", "").strip()
                    if hdmi_uri:
                        subprocess.run([adb, "-s", target, "shell", "am", "start", "-a",
                                        "android.intent.action.VIEW", "-d", hdmi_uri],
                                       capture_output=True, creationflags=hide, timeout=4)
                    break
            except Exception:
                pass
            time.sleep(2)


def launch(g, cfg, screen="", extra_dirs=(), extra_exes=()):
    with RESTORE_LOCK:   # a restore already under way finishes first, then every older watcher stands down
        gen = RUN.get("gen", 0) + 1
        RUN.update(state="starting", game=g["name"], error="", at=time.time(), gen=gen,
                   extra_dirs=list(extra_dirs), extra_exes=list(extra_exes))
    if cfg.get("tv_mac") or cfg.get("tv_ip"):
        threading.Thread(target=wake_tv, args=(cfg,), daemon=True).start()
    # The TV says which PC screen is its own (Settings › Tela do computador); else the PC's "tv_monitor".
    cfg = dict(cfg, tv_monitor="" if screen == "none" else screen or cfg.get("tv_monitor", ""))
    if cfg.get("tv_monitor"):
        try:
            import displays
            problem = displays.tv_only(cfg["tv_monitor"], SAVED)
            if problem:
                log("tv_only: " + problem)
            elif not displays.wait_tv_only(cfg["tv_monitor"]):   # the game opens only once the TV is the screen
                log("tv_only: the TV took long to become the only screen")
        except Exception as e:
            log("tv_only: %s" % e)
        tv_sound(cfg["tv_monitor"])   # the sound follows the picture
    before = cfg.get("before_launch")
    if before:
        try:
            os.startfile(before)
            time.sleep(2.5)
        except OSError as e:
            log("before_launch: %s" % e)
    log("launch %s -> %s" % (g["name"], g["launch"]))
    try:
        os.startfile(g["launch"])
    except OSError as e:
        log("launch error: %s" % e)
        start_failed(g, "o PC não achou o atalho do jogo. Ele pode ter sido desinstalado ou mudado de pasta", gen)
        raise
    if cfg.get("tv_monitor"):
        threading.Thread(target=watch_game, args=(cfg, gen), daemon=True).start()
    threading.Thread(target=check_start, args=(g, cfg, gen), daemon=True).start()


# MARK: - Controller shortcut: hold View + Menu to close the game and put the screens back

PAD_BUTTONS = {"back": 0x0020, "view": 0x0020, "select": 0x0020, "start": 0x0010, "menu": 0x0010,
               "lb": 0x0100, "rb": 0x0200, "lt": 0x10000, "rt": 0x20000,
               "ls": 0x0040, "rs": 0x0080, "a": 0x1000, "b": 0x2000, "x": 0x4000, "y": 0x8000,
               "up": 0x0001, "down": 0x0002, "left": 0x0004, "right": 0x0008}

GI_MAP = ((0x0001, 0x0010), (0x0002, 0x0020), (0x0004, 0x1000), (0x0008, 0x2000),
          (0x0010, 0x4000), (0x0020, 0x8000), (0x0040, 0x0001), (0x0080, 0x0002),
          (0x0100, 0x0004), (0x0200, 0x0008), (0x0400, 0x0100), (0x0800, 0x0200),
          (0x1000, 0x0040), (0x2000, 0x0080))


def game_pids(cfg):
    import displays
    dirs = game_dirs(cfg) + [os.path.normcase(os.path.normpath(d)) for d in RUN.get("extra_dirs", []) if d]
    exes = {os.path.normcase(os.path.normpath(e)) for e in RUN.get("extra_exes", []) if e}
    out = []
    for pid, path in displays.processes():
        n = os.path.normcase(path)
        if n in exes or (any(n.startswith(d + "\\") for d in dirs) and not any(x in n for x in LAUNCHERS)):
            out.append(pid)
    return out


def close_game(cfg):
    """Asks the game to close, forces it after a few seconds, then puts the screens back."""
    pids = game_pids(cfg)
    log("pad: closing %d game process(es)" % len(pids))
    hide = 0x08000000
    for pid in pids:
        subprocess.run(["taskkill", "/PID", str(pid)], creationflags=hide, capture_output=True)
    for _ in range(16):
        time.sleep(0.5)
        if not game_pids(cfg):
            break
    for pid in game_pids(cfg):
        subprocess.run(["taskkill", "/F", "/PID", str(pid)], creationflags=hide, capture_output=True)
    time.sleep(1)
    if RUN.get("state") in ("starting", "playing"):
        RUN.update(state="closed")
    restore_screens()


def _init_gameinput():
    """Windows GameInput (GIP): reads modern Xbox / GameSir G7 Pro controllers even in the background."""
    import ctypes

    class GI_STATE(ctypes.Structure):
        _fields_ = [("buttons", ctypes.c_uint32), ("lt", ctypes.c_float), ("rt", ctypes.c_float),
                    ("lx", ctypes.c_float), ("ly", ctypes.c_float), ("rx", ctypes.c_float), ("ry", ctypes.c_float)]

    class GI_RUMBLE(ctypes.Structure):
        _fields_ = [("low", ctypes.c_float), ("high", ctypes.c_float), ("lt", ctypes.c_float), ("rt", ctypes.c_float)]

    try:
        dll = ctypes.WinDLL("GameInput")
        gi = ctypes.c_void_p()
        if dll.GameInputCreate(ctypes.byref(gi)) != 0 or not gi.value:
            return None, None
        vt = ctypes.cast(gi, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
        ctypes.WINFUNCTYPE(None, ctypes.c_void_p, ctypes.c_uint32)(vt[21])(gi, 0)   # background input allowed
        get_reading = ctypes.WINFUNCTYPE(ctypes.c_int32, ctypes.c_void_p, ctypes.c_uint32, ctypes.c_void_p,
                                         ctypes.POINTER(ctypes.c_void_p))(vt[4])
    except Exception as e:
        log("pad: GameInput unavailable (%s)" % e)
        return None, None

    def read_bits():
        rd = ctypes.c_void_p()
        if get_reading(gi, 0x00040000, None, ctypes.byref(rd)) < 0 or not rd.value:
            return 0
        rvt = ctypes.cast(rd, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
        rel = ctypes.WINFUNCTYPE(ctypes.c_uint32, ctypes.c_void_p)(rvt[2])
        try:
            gs = GI_STATE()
            if not ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.POINTER(GI_STATE))(rvt[21])(rd, ctypes.byref(gs)):
                return 0
            b = 0
            for gbit, xbit in GI_MAP:
                if gs.buttons & gbit:
                    b |= xbit
            if gs.lt >= 0.35:
                b |= 0x10000
            if gs.rt >= 0.35:
                b |= 0x20000
            return b
        finally:
            rel(rd)

    def buzz():
        rd = ctypes.c_void_p()
        if get_reading(gi, 0x00040000, None, ctypes.byref(rd)) < 0 or not rd.value:
            return
        rvt = ctypes.cast(rd, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
        rel_rd = ctypes.WINFUNCTYPE(ctypes.c_uint32, ctypes.c_void_p)(rvt[2])
        dev = ctypes.c_void_p()
        try:
            ctypes.WINFUNCTYPE(None, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p))(rvt[6])(rd, ctypes.byref(dev))
            if dev.value:
                dvt = ctypes.cast(dev, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
                set_rumble = ctypes.WINFUNCTYPE(None, ctypes.c_void_p, ctypes.POINTER(GI_RUMBLE))(dvt[10])
                rel_dev = ctypes.WINFUNCTYPE(ctypes.c_uint32, ctypes.c_void_p)(dvt[2])
                try:
                    set_rumble(dev, ctypes.byref(GI_RUMBLE(0.6, 0.6, 0.0, 0.0)))
                    time.sleep(0.35)
                    set_rumble(dev, ctypes.byref(GI_RUMBLE(0.0, 0.0, 0.0, 0.0)))
                finally:
                    rel_dev(dev)
        finally:
            rel_rd(rd)

    return read_bits, buzz


VK_MAP = {"ctrl": 0x11, "control": 0x11, "alt": 0x12, "menu": 0x12, "shift": 0x10,
          "f1": 0x70, "f2": 0x71, "f3": 0x72, "f4": 0x73, "f5": 0x74, "f6": 0x75,
          "f7": 0x76, "f8": 0x77, "f9": 0x78, "f10": 0x79, "f11": 0x7A, "f12": 0x7B,
          "f13": 0x7C, "f14": 0x7D, "f15": 0x7E, "f16": 0x7F}


def watch_pad(cfg):
    """Xbox / GameSir controllers (XInput + GameInput) and keyboard combos: held for `pad_hold` seconds closes the game."""
    import ctypes

    class PAD(ctypes.Structure):
        _fields_ = [("buttons", ctypes.c_ushort), ("lt", ctypes.c_ubyte), ("rt", ctypes.c_ubyte),
                    ("lx", ctypes.c_short), ("ly", ctypes.c_short), ("rx", ctypes.c_short), ("ry", ctypes.c_short)]

    class STATE(ctypes.Structure):
        _fields_ = [("packet", ctypes.c_ulong), ("pad", PAD)]

    class BUZZ(ctypes.Structure):
        _fields_ = [("left", ctypes.c_ushort), ("right", ctypes.c_ushort)]

    xi = None
    for dll in ("xinput1_4", "xinput1_3", "xinput9_1_0"):
        try:
            xi = getattr(ctypes.windll, dll)
            break
        except OSError:
            pass
    gi_read, gi_buzz = _init_gameinput()
    user32 = ctypes.windll.user32
    key_combos = [[VK_MAP[k.lower()] for k in kc if k.lower() in VK_MAP] for kc in cfg.get("key_close", [])]
    key_combos = [kc for kc in key_combos if kc]
    if xi is None and gi_read is None and not key_combos:
        log("pad: no XInput or GameInput")
        return

    def mask(names):
        m = 0
        for name in names:
            m |= PAD_BUTTONS.get(str(name).lower(), 0)
        return m

    # [mask, seconds held, what to do]; the most buttons first, so a bigger combo wins over one inside it.
    combos = []
    raw_close = cfg.get("pad_close", ["view", "menu"])
    close_sets = raw_close if (raw_close and isinstance(raw_close[0], list)) else ([raw_close] if raw_close else [])
    for cs in close_sets:
        if mask(cs):
            combos.append([mask(cs), float(cfg.get("pad_hold", 2)), None])
    for sc in cfg.get("pad_shortcuts", []):   # {"buttons": ["lb", "rb", "y"], "hold": 3, "run": "C:\...\x.lnk"}
        if sc.get("run") and mask(sc.get("buttons", [])):
            combos.append([mask(sc["buttons"]), float(sc.get("hold", 3)), sc["run"]])
    combos.sort(key=lambda c: (-bin(c[0]).count("1"), c[2] is not None))   # same buttons: closing the game comes first
    since, fired, key_since, key_fired, st = {}, set(), {}, set(), STATE()
    hold_sec = float(cfg.get("pad_hold", 2))
    while True:
        time.sleep(0.15)
        for kn, vks in enumerate(key_combos):
            if all(user32.GetAsyncKeyState(vk) & 0x8000 for vk in vks):
                key_since.setdefault(kn, time.time())
                if kn not in key_fired and time.time() - key_since[kn] >= hold_sec:
                    key_fired.add(kn)
                    log("pad: key combo closing game")
                    try:
                        if gi_buzz is not None:
                            gi_buzz()
                    except Exception:
                        pass
                    threading.Thread(target=close_game, args=(cfg,), daemon=True).start()
            else:
                key_since.pop(kn, None)
                key_fired.discard(kn)
        pressed = {}
        if xi is not None:
            for i in range(4):
                if xi.XInputGetState(i, ctypes.byref(st)) != 0:
                    continue
                b = int(st.pad.buttons) | (0x10000 if st.pad.lt >= 90 else 0) | (0x20000 if st.pad.rt >= 90 else 0)
                for n, (m, hold, run) in enumerate(combos):
                    if b & m == m:
                        pressed.setdefault(n, i)
                        break
        if gi_read is not None:
            try:
                b = gi_read()
                if b:
                    for n, (m, hold, run) in enumerate(combos):
                        if b & m == m:
                            pressed.setdefault(n, "gi")
                            break
            except Exception:
                pass
        for n in list(since):
            if n not in pressed:
                since.pop(n, None)
                fired.discard(n)
        for n, who in pressed.items():
            m, hold, run = combos[n]
            since.setdefault(n, time.time())
            if n in fired or time.time() - since[n] < hold:
                continue
            fired.add(n)
            if run is None and not game_pids(cfg) and not os.path.exists(SAVED):
                # No game open: the same buttons may have another job then (turning the controllers off).
                run = next((c[2] for c in combos if c[0] == m and c[2]), None)
                if run is None:
                    continue
            try:
                if who == "gi" and gi_buzz is not None:
                    gi_buzz()
                elif xi is not None and isinstance(who, int):
                    xi.XInputSetState(who, ctypes.byref(BUZZ(40000, 40000)))
                    time.sleep(0.35)
                    xi.XInputSetState(who, ctypes.byref(BUZZ(0, 0)))
            except Exception:
                pass
            if run is None:
                threading.Thread(target=close_game, args=(cfg,), daemon=True).start()
            else:
                log("pad: run %s" % run)
                try:
                    os.startfile(run)
                except OSError as e:
                    log("pad run: %s" % e)


def handler(cfg):
    class H(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def send(self, code, body, kind="application/json"):
            self.send_response(code)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store" if kind.endswith("json") else "max-age=86400")
            self.end_headers()
            self.wfile.write(body)

        def allowed(self, q):
            if not private(self.client_address[0]):
                return False
            token = self.headers.get("X-Token") or (q.get("t") or [""])[0]
            return hmac.compare_digest(token.encode(), cfg["token"].encode())

        def route(self, method):
            u = urllib.parse.urlparse(self.path)
            q = urllib.parse.parse_qs(u.query)
            if u.path == "/api/ping":
                return self.send(200, json.dumps({"ok": True, "name": socket.gethostname()}).encode())
            if u.path == "/api/pair" and private(self.client_address[0]) and ip_host(self.headers.get("Host", "")):
                # A TV found this PC on the network and asks to connect: the person allows it on the PC's screen.
                tv = ((q.get("tv") or [""])[0] or "TV")[:40]
                if not ask_pair(tv, self.client_address[0]):
                    return self.send(403, b'{"error":"denied"}')
                body = {"token": cfg["token"], "name": socket.gethostname(), "port": int(cfg["port"])}
                return self.send(200, json.dumps(body).encode())
            if not self.allowed(q):
                return self.send(403, b'{"error":"forbidden"}')
            if u.path == "/api/games" and method == "GET":
                items = games(cfg, fresh="fresh" in q)
                played = last_played(cfg, items)
                secs = seconds_played(items)
                items = sorted(items, key=lambda g: (-played.get(g["id"], 0), g["name"].lower()))   # latest played first
                titles = cfg.get("titles", {})   # a name to show only ("Starfield 1080p" -> "Starfield"), the game stays the same
                missing_covers = False
                body = []
                for g in items:
                    cp = cover_path(g)
                    has_cover = os.path.exists(cp) and os.path.getsize(cp) > 1000
                    if not has_cover:
                        missing_covers = True
                    sec = secs.get(g["id"], 0)
                    body.append({
                        "id": g["id"],
                        "name": titles.get(g["name"], g["name"]),
                        "source": g["source"],
                        "cover": has_cover,
                        "v": int(os.path.getmtime(cp)) if has_cover else 0,
                        "played": played.get(g["id"], 0),
                        "hours": round(sec / 3600, 1),
                        "minutes": int(round(sec / 60)),
                        "seconds": sec,
                    })
                if missing_covers:
                    threading.Thread(target=warm_covers, args=(cfg,), daemon=True).start()
                return self.send(200, json.dumps(body, ensure_ascii=False).encode("utf-8"))
            if u.path == "/api/stats" and method == "GET":
                items = games(cfg)
                return self.send(200, json.dumps(build_stats(items, cfg), ensure_ascii=False).encode("utf-8"))
            gid = (q.get("id") or [""])[0]
            g = next((x for x in games(cfg) if x["id"] == gid), None)
            if u.path == "/api/trailer" and method == "GET":
                if not g:
                    return self.send(404, b'{"error":"no such game"}')
                return self.send(200, json.dumps({"key": trailer(g, cfg)}).encode())
            if u.path == "/api/cover" and method == "GET":
                p = make_cover(g, cfg) if g else None
                if not p:
                    return self.send(404, b'{"error":"no cover"}')
                with open(p, "rb") as f:
                    return self.send(200, f.read(), "image/jpeg")
            if u.path == "/api/screens" and method == "GET":
                import displays
                seen, out = set(), []
                for d in displays.devices():
                    key = displays.hw(d["monitor"])
                    if d["attached"] and displays.physical(d) and key not in seen:
                        seen.add(key)
                        out.append({"id": key, "name": displays.friendly(d)})
                return self.send(200, json.dumps(out, ensure_ascii=False).encode("utf-8"))
            if u.path == "/api/status" and method == "GET":
                return self.send(200, json.dumps({k: RUN[k] for k in ("state", "game", "error")}, ensure_ascii=False).encode("utf-8"))
            if u.path == "/api/art" and method == "GET":
                want_b = (q.get("b") or [""])[0] == "1"
                p = (make_art_b(g, cfg) if want_b else make_art(g, cfg)) if g else None
                if not p:
                    return self.send(404, b'{"error":"no art"}')
                with open(p, "rb") as f:
                    return self.send(200, f.read(), "image/jpeg")
            if u.path == "/api/restore" and method == "POST":
                restore_screens()
                return self.send(200, b'{"ok":true}')
            if u.path == "/api/launch-local" and method == "POST":
                if not ipaddress.ip_address(self.client_address[0]).is_loopback:
                    return self.send(403, b'{"error":"forbidden"}')
                length = int(self.headers.get("Content-Length") or 0)
                data = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
                path = os.path.abspath(data.get("path", ""))
                if not path or not os.path.exists(path):
                    return self.send(404, b'{"error":"file not found"}')
                target = path
                if path.lower().endswith(".lnk"):
                    ps = '$l=(New-Object -ComObject WScript.Shell).CreateShortcut("%s");$l.TargetPath' % path.replace('"', '`"')
                    r = subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, text=True,
                                       creationflags=0x08000000, timeout=15)
                    if r.stdout.strip():
                        target = r.stdout.strip()
                extra_dirs = [os.path.dirname(target)] if os.path.isfile(target) else []
                extra_exes = [target] if target.lower().endswith(".exe") else []
                name = pretty(os.path.splitext(os.path.basename(path))[0])
                g_local = {"id": norm(name), "name": name, "launch": path}
                RUN.update(state="starting", game=name, error="", at=time.time())

                def go_local():
                    try:
                        launch(g_local, cfg, extra_dirs=extra_dirs, extra_exes=extra_exes)
                        mark_played(g_local)
                    except Exception as e:
                        log("launch-local: %s" % e)

                threading.Thread(target=go_local, daemon=True).start()
                return self.send(200, json.dumps({"ok": True, "name": name}, ensure_ascii=False).encode("utf-8"))
            if u.path == "/api/launch" and method == "POST":
                if not g:
                    return self.send(404, b'{"error":"no such game"}')
                # Answered at once: switching the screens can take ~15 s and the TV must switch its input meanwhile;
                # a game that fails to open shows up in /api/status, and the TV comes back from the input.
                RUN.update(state="starting", game=g["name"], error="", at=time.time())
                screen = (q.get("screen") or [""])[0]

                def go():
                    try:
                        launch(g, cfg, screen)
                        mark_played(g)
                    except Exception as e:
                        log("launch: %s" % e)

                threading.Thread(target=go, daemon=True).start()
                return self.send(200, json.dumps({"ok": True, "name": g["name"]}, ensure_ascii=False).encode("utf-8"))
            return self.send(404, b'{"error":"not found"}')

        def do_GET(self):
            self.route("GET")

        def do_POST(self):
            self.route("POST")
    return H


PAIR_LOCK = threading.Lock()


def ip_host(host):
    """The address the request was sent to is a bare IP (as the TV sends it), never a name: a web page that points a
    name of its own at this PC (DNS rebinding) can't read the access code."""
    h = host.rsplit(":", 1)[0].strip("[]") if host.count(":") <= 1 or host.startswith("[") else host
    if h == "localhost":
        return True
    try:
        ipaddress.ip_address(h)
        return True
    except ValueError:
        return False


def ask_pair(tv, ip):
    """Windows dialog on top of everything: Yes gives that TV the access code. One question at a time."""
    if not PAIR_LOCK.acquire(blocking=False):
        return False
    try:
        import ctypes
        text = ("A TV \"%s\" (%s) quer mostrar os jogos deste computador e abri-los pelo controle.\n\n"
                "Permitir?" % (tv, ip))
        # MB_YESNO | MB_ICONQUESTION | MB_TOPMOST | MB_SETFOREGROUND
        # Gone by itself after a minute (as No): a request nobody answers never stays open on the screen.
        box = getattr(ctypes.windll.user32, "MessageBoxTimeoutW", None)
        if box:
            return box(None, text, "Jogos do PC na TV", 0x4 | 0x20 | 0x40000 | 0x10000, 0, 60000) == 6
        return ctypes.windll.user32.MessageBoxW(None, text, "Jogos do PC na TV", 0x4 | 0x20 | 0x40000 | 0x10000) == 6
    except Exception as e:
        log("pair: %s" % e)
        return False
    finally:
        PAIR_LOCK.release()


def answer_discovery(cfg):
    """The TV looks for this PC with a broadcast ("CYT-GAMES?") on UDP; the answer says where the agent listens."""
    port = int(cfg.get("discovery_port", 48501))
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        s.bind(("0.0.0.0", port))
    except OSError as e:
        log("discovery off: %s" % e)
        return
    reply = json.dumps({"name": socket.gethostname(), "port": int(cfg["port"])}).encode()
    while True:
        try:
            data, addr = s.recvfrom(256)
            if data.strip() == b"CYT-GAMES?" and private(addr[0]):
                s.sendto(reply, addr)
        except OSError:
            pass


def local_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("192.168.0.1", 9))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def main():
    cfg = load_config()
    if "--list" in sys.argv:
        for g in scan(cfg):
            print("%-5s %-34s %-9s %s" % (g["id"], g["name"], g["source"], g["launch"]))
        return
    if "--restore" in sys.argv:
        restore_screens()
        return
    if "--displays" in sys.argv:
        import displays
        for d in displays.devices():
            print(d)
        return
    if "--tv-config" in sys.argv:
        print(json.dumps({"games_pc": {"host": "%s:%d" % (local_ip(), cfg["port"]), "token": cfg["token"], "input": "PC"}}))
        return
    threading.Thread(target=warm_covers, args=(cfg,), daemon=True).start()
    threading.Thread(target=answer_discovery, args=(cfg,), daemon=True).start()
    if cfg.get("pad_close", ["view", "menu"]) or cfg.get("pad_shortcuts"):
        threading.Thread(target=watch_pad, args=(cfg,), daemon=True).start()
    if os.path.exists(SAVED) and not game_running(cfg):   # the PC was turned off mid-game: screens back
        # In the background: it takes ~20 s, and the TV couldn't find the PC meanwhile.
        threading.Thread(target=restore_screens, daemon=True).start()
    elif os.path.exists(SAVED):
        threading.Thread(target=watch_game, args=(cfg, 0), daemon=True).start()
    srv = ThreadingHTTPServer(("0.0.0.0", int(cfg["port"])), handler(cfg))
    log("listening on %s:%d" % (local_ip(), cfg["port"]))
    srv.serve_forever()


if __name__ == "__main__":
    main()
