#!/usr/bin/env python3
"""voiceBot bridge: implements the dev.voicebot.tv HTTP protocol on 127.0.0.1:8787.

POST /v1/messages        {"id","text","locale","timestamp"} -> {"id","status":"pending"|"done", ...}
GET  /v1/messages/<id>   -> {"id","status","text","cards":[...],"error"}
Cards: {"type":"film"|"youtube","title","subtitle","imageUrl","openUrl","videoId"}

Routing: fast rules first (YouTube -> yt-dlp, collections -> TMDB mirror, titles -> app search providers via
VbSearch on 127.0.0.1:8788); cursor-agent is used as a planner only when the rules cannot understand a phrase.
Descriptive phrases (title forgotten, "фильм где …", "не помню название") go to cursor-agent for identification,
then to VbSearch/TMDB or yt-dlp. Runs inside the Debian arm64 chroot on the TV box. The TMDB key is read at runtime from a root-only file.
"""
import datetime, json, os, re, subprocess, sys, threading, time, traceback, urllib.parse, urllib.request
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CONF_DIR = "/root/.config/voicebot"
DEFAULTS = {
    "port": 8787,
    "search_url": "http://127.0.0.1:8788",
    "apps": ["seena", "zona", "num", "kinopoisk", "smarttube", "kinotrend", "lampa"],
    "model": "gpt-5.3-codex-low-fast",
    "agent_timeout": 38,
    "tmdb_api": "https://apitmdb.cub.red/3/",
    "tmdb_img": "https://imagetmdb.cub.red/t/p/w500",
    "max_cards": 12,
}
LOG = "/var/log/voicebot-bridge.log"
JOBS = {}
JOB_CONTEXT = {}  # job id -> normalized optional "context" from POST /v1/messages (kept out of the job JSON)
JOBS_LOCK = threading.Lock()
POOL = ThreadPoolExecutor(max_workers=8)
ID_RE = re.compile(r"^[A-Za-z0-9._:-]{1,128}$")


def conf():
    c = dict(DEFAULTS)
    try:
        with open(os.path.join(CONF_DIR, "config.json")) as f:
            c.update(json.load(f))
    except FileNotFoundError:
        pass
    return c


def log(*a):
    line = time.strftime("%Y-%m-%d %H:%M:%S ") + " ".join(str(x) for x in a)
    try:
        with open(LOG, "a") as f:
            f.write(line + "\n")
    except OSError:
        pass


def http_json(url, timeout=8):
    req = urllib.request.Request(url, headers={"User-Agent": "voiceBot-bridge/1.0", "Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


# ---------------------------------------------------------------- TMDB (mirror)
GENRES = {
    "триллер": 53, "ужас": 27, "хоррор": 27, "комеди": 35, "боевик": 28, "экшн": 28, "фантастик": 878,
    "драм": 18, "мульт": 16, "анимац": 16, "детектив": 9648, "криминал": 80, "приключен": 12,
    "мелодрам": 10749, "романт": 10749, "документал": 99, "семейн": 10751, "военн": 10752, "фэнтези": 14,
    "историческ": 36, "вестерн": 37, "музыкал": 10402, "мистик": 9648,
}
TV_GENRES = {53: 9648, 27: 9648, 28: 10759, 12: 10759, 878: 10765, 14: 10765, 10752: 10768}


def tmdb_key():
    with open(os.path.join(CONF_DIR, "tmdb_key")) as f:
        return f.read().strip()


def tmdb(path, timeout=10, **params):
    c = conf()
    params["api_key"] = tmdb_key()
    params.setdefault("language", "ru-RU")
    url = c["tmdb_api"] + path.lstrip("/") + "?" + urllib.parse.urlencode(params)
    return http_json(url, timeout=timeout)


def film_card(m, kind="movie"):
    c = conf()
    title = m.get("title") or m.get("name") or m.get("original_title") or "?"
    date = m.get("release_date") or m.get("first_air_date") or ""
    bits = []
    if date[:4]:
        bits.append(date[:4])
    if m.get("vote_average"):
        bits.append("★ %.1f" % m["vote_average"])
    q = m.get("release_quality")
    if q:
        bits.append(QUAL_LABEL.get(str(q).lower(), str(q)))
    if kind == "tv":
        bits.append("сериал")
    poster = m.get("poster_path")
    return {
        "type": "film",
        "title": title,
        "subtitle": " · ".join(bits) or None,
        "imageUrl": (c["tmdb_img"] + poster) if poster else None,
        # Seena understands TMDB ids directly (seena://movie/<id>/movie) and is a plain VIEW deep link
        "openUrl": "seena://%s/%d/%s" % (kind, m["id"], kind),
    }


QUAL_LABEL = {"webdl": "WEB-DL", "webrip": "WEBRip", "bdrip": "BDRip", "bd": "Blu-ray", "4k": "4K", "1080p": "1080p"}
GOOD_Q = re.compile(r"(4k|2160|1080|web|bd|blu|hdr|uhd)", re.I)


def tmdb_collection(kind="movie", genres=None, year=None, date_from=None, date_to=None, quality=True,
                    sort="vote_average.desc", min_votes=None, limit=12):
    best = sort.startswith("vote_average")
    # "best": take a pool of the most popular titles and rank it by rating (pure rating sort surfaces obscure titles)
    params = {"sort_by": "popularity.desc" if best else sort, "include_adult": "false", "page": 1}
    if genres:
        params["with_genres"] = ",".join(str(g) for g in genres)
    if kind == "movie":
        if year:
            params["primary_release_year"] = year
        if date_from:
            params["primary_release_date.gte"] = date_from
        if date_to:
            params["primary_release_date.lte"] = date_to
        if quality:
            params["with_release_type"] = "4|5"  # digital / physical release exists
    else:
        if year:
            params["first_air_date_year"] = year
        if date_from:
            params["first_air_date.gte"] = date_from
        if date_to:
            params["first_air_date.lte"] = date_to
    if min_votes is None:
        recent = bool(date_from) or (year and int(year) >= datetime.date.today().year)
        min_votes = 5 if date_from else 80 if recent else 500
    params["vote_count.gte"] = min_votes
    res = []
    for page in ((1, 2, 3) if best else (1, 2)):
        params["page"] = page
        d = tmdb("discover/" + kind, **params)
        for m in d.get("results", []):
            if quality and kind == "movie" and not GOOD_Q.search(str(m.get("release_quality") or "")):
                continue  # mirror reports the best available release; require 1080p/4K/WEB-DL/BD
            if not m.get("poster_path"):
                continue
            res.append(m)
        if (not best and len(res) >= limit) or page >= d.get("total_pages", 1):
            break
    if best:
        res.sort(key=lambda m: -(m.get("vote_average") or 0))
    return [film_card(m, kind) for m in res[:limit]]


def tmdb_titles(items, limit=12, raw=None):
    def one(it):
        kind = "tv" if it.get("type") == "tv" else "movie"
        p = {"query": it.get("title", "")}
        if it.get("year"):
            p["year" if kind == "movie" else "first_air_date_year"] = it["year"]
        try:
            d = tmdb("search/" + kind, **p)
            r = [m for m in d.get("results", []) if m.get("poster_path")]
            if r and raw is not None:
                return (film_card(r[0], kind), r[0], kind)  # raw TMDB item kept for the genre check
            return film_card(r[0], kind) if r else None
        except Exception as e:
            log("tmdb search fail", it, e)
            return None
    # keep the input (agent) order explicitly: collect every result with its index, then sort by it
    futs = [(i, POOL.submit(one, it)) for i, it in enumerate(items[:limit])]
    out = [f.result() for _, f in sorted(futs, key=lambda x: x[0])]
    if raw is not None:
        # raw[card openUrl] = (raw TMDB item, kind), so callers can check genres without extra requests
        res = []
        for x in out:
            if x:
                raw[x[0]["openUrl"]] = (x[1], x[2])
                res.append(x[0])
        return res
    return [c for c in out if c]


# ---------------------------------------------------------------- YouTube (yt-dlp, in-process)
_ydl = None
_ydl_lock = threading.Lock()


def youtube(query, n=10):
    global _ydl
    with _ydl_lock:
        if _ydl is None:
            sys.path.insert(0, "/usr/local/bin/yt-dlp")
            import yt_dlp
            _ydl = yt_dlp.YoutubeDL({"quiet": True, "no_warnings": True, "extract_flat": "in_playlist",
                                     "skip_download": True, "socket_timeout": 10})
        ydl = _ydl
    info = ydl.extract_info("ytsearch%d:%s" % (n, query), download=False)
    cards = []
    for e in info.get("entries") or []:
        vid = e.get("id")
        if not vid or e.get("ie_key") not in (None, "Youtube"):
            continue
        bits = [e.get("channel") or e.get("uploader") or ""]
        dur = e.get("duration")
        if dur:
            dur = int(dur)
            bits.append("%d:%02d:%02d" % (dur // 3600, dur % 3600 // 60, dur % 60) if dur >= 3600 else "%d:%02d" % (dur // 60, dur % 60))
        vc = e.get("view_count")
        if vc:
            bits.append(human_views(vc))
        cards.append({"type": "youtube", "title": e.get("title") or vid, "subtitle": " · ".join(b for b in bits if b) or None,
                      "imageUrl": "https://i.ytimg.com/vi/%s/hqdefault.jpg" % vid,
                      "openUrl": "https://www.youtube.com/watch?v=" + vid, "videoId": vid})
    return cards


def human_views(v):
    if v >= 1_000_000:
        return "%.1f млн просм." % (v / 1e6)
    if v >= 1000:
        return "%d тыс. просм." % (v // 1000)
    return "%d просм." % v


# ---------------------------------------------------------------- app search (VbSearch on Android side)
APP_ORDER = {"seena": 0, "zona": 1, "num": 2, "kinopoisk": 3, "lampa": 4, "kinotrend": 5, "smarttube": 6, "vk": 7, "lmd": 8}
YT_THUMB = re.compile(r"i\.ytimg\.com/vi/([A-Za-z0-9_-]{6,20})/")


def norm(s):
    s = (s or "").lower().replace("ё", "е")
    return re.sub(r"[^\w ]+", " ", s).strip()


def relevant(query, title):
    q, t = norm(query), norm(title)
    if not q or not t:
        return False
    if q in t or t in q:
        return True
    qt = [w for w in q.split() if len(w) > 2]
    return bool(qt) and sum(1 for w in qt if w in t) / len(qt) >= 0.6


def apps_search(query, apps=None, limit_per_app=6):
    c = conf()
    apps = apps or c["apps"]
    url = c["search_url"] + "/search?" + urllib.parse.urlencode({"q": query, "apps": ",".join(apps), "limit": limit_per_app, "timeout": 5000})
    d = http_json(url, timeout=12)
    film_cards, yt_cards, found_in, seen = [], [], [], set()
    for a in d.get("apps", []):
        hits = 0
        for r in a.get("results", []):
            title = r.get("title") or ""
            m = YT_THUMB.search(r.get("image") or "")
            if a["key"] == "smarttube" and m:
                yt_cards.append({"type": "youtube", "title": title, "subtitle": "SmartTube · " + (r.get("subtitle") or ""),
                                 "imageUrl": r.get("image"), "videoId": m.group(1),
                                 "openUrl": "https://www.youtube.com/watch?v=" + m.group(1)})
                hits += 1
                continue
            if not relevant(query, title) or (r.get("subtitle") or "").upper() == "PERSON":
                continue
            year = r.get("year") or (re.search(r"(19|20)\d\d", r.get("subtitle") or "") or [None])[0]
            key = (a["key"], norm(title), year)
            if key in seen:
                continue
            seen.add(key)
            sub = [a["label"]]
            if r.get("subtitle") and r.get("subtitle") not in ("MOVIE", "SERIAL", "ZONA"):
                sub.append(r["subtitle"])
            elif year:
                sub.append(str(year))
            open_url = r.get("viewUrl") if a["key"] in ("seena", "kinopoisk") and r.get("viewUrl") else r.get("intentUri")
            mm = re.match(r"^(seena://\w+/(\d+)/\w+)/(\d+)$", open_url or "")
            if mm and mm.group(2) == mm.group(3):
                open_url = mm.group(1)  # Seena row already carries the id; SearchManager-style "/<id>" suffix is redundant
            nt = norm(title)
            rank = 0 if nt == norm(query) else 1 if nt.startswith(norm(query)) else 2
            film_cards.append({"type": "film", "title": title, "subtitle": " · ".join(sub), "imageUrl": r.get("image"),
                               # plain VIEW deep links open directly; other apps need an explicit intent (intent: URI)
                               "openUrl": open_url, "_sort": (rank, str(year or "9999"), nt, APP_ORDER.get(a["key"], 50))})
            hits += 1
        if hits:
            found_in.append(a["label"])
    film_cards.sort(key=lambda x: x.pop("_sort"))
    log("apps_search", query, "ms=%s" % d.get("ms"), "found_in=%s" % found_in)
    return film_cards, yt_cards, found_in


# ---------------------------------------------------------------- title lookup with a type prefix / misspelling
# The app's watchlist lookup sends «фильм <название>» / «фильм или сериал <название>». Providers and TMDB then
# search the literal phrase, so a misspelled title («фильм Книга эллая») found nothing usable.
import difflib

_TYPE_PREFIX = re.compile(
    r"^(?:пожалуйста\s+)?(?:(?:найди|найти|поищи|покажи)\s+)?(?:мне\s+)?"
    r"(?:фильм\s+или\s+сериал|сериал\s+или\s+фильм|мультфильм|мультсериал|мульт|фильм|сериал|кино)\s+(?=\S)", re.I)
FUZZY_MIN = 0.75
TITLE_TMDB_TIMEOUT = 6


def split_type_prefix(q):
    """('фильм'|'сериал'|None, title without the leading type word)."""
    m = _TYPE_PREFIX.match(q or "")
    if not m:
        return None, (q or "").strip()
    head = m.group(0).lower()
    rest = q[m.end():].strip()
    if not rest:
        return None, (q or "").strip()
    kind = "tv" if ("сериал" in head and "фильм или" not in head and "или сериал" not in head) else "movie"
    if "или" in head:
        kind = None
    return kind, rest


def _sim(a, b):
    return difflib.SequenceMatcher(None, norm(a), norm(b)).ratio()


def _tmdb_candidates(query, kind=None):
    paths = ["search/multi"] if kind is None else ["search/" + kind]
    out = []
    for path in paths:
        try:
            for m in tmdb(path, timeout=TITLE_TMDB_TIMEOUT, query=query, include_adult="false").get("results", []):
                mt = m.get("media_type") or ("tv" if path.endswith("tv") else "movie")
                if mt in ("movie", "tv"):
                    m = dict(m)
                    m["_kind"] = mt
                    out.append(m)
        except Exception as e:
            log("tmdb title search fail", path, query, type(e).__name__)
    return out


def resolve_title_tmdb(title, kind=None):
    """Canonical TMDB hit for a (possibly misspelled) title: exact/close ru or original title, else fuzzy
    search by the longest word. Returns (media dict, similarity) or (None, 0)."""
    want = norm(title)
    if not want:
        return None, 0.0

    def best(cands):
        top, score = None, 0.0
        for m in cands:
            names = [m.get("title"), m.get("name"), m.get("original_title"), m.get("original_name")]
            s = max(_sim(want, n) for n in names if n)
            # prefer closer titles; on ties prefer the more popular one
            if s > score + 1e-9 or (abs(s - score) < 1e-9 and top is not None and
                                    (m.get("popularity") or 0) > (top.get("popularity") or 0)):
                top, score = m, s
        return top, score

    top, score = best(_tmdb_candidates(title, kind))
    if top is not None and score >= FUZZY_MIN:
        return top, score
    words = sorted([w for w in want.split() if len(w) >= 4], key=len, reverse=True)
    futs = [POOL.submit(_tmdb_candidates, w, kind) for w in words[:2]]
    cands = []
    for f in futs:
        try:
            cands += f.result()
        except Exception:
            pass
    top2, score2 = best(cands)
    if top2 is not None and score2 >= FUZZY_MIN and score2 > score:
        return top2, score2
    return (top, score) if top is not None and score >= FUZZY_MIN else (None, score)


def _exact_film(cards, title):
    n = norm(title)
    return any(norm(c.get("title")) == n for c in cards)


def title_lookup(q, max_cards):
    """Title search for «[type] <title>». Returns (reply, cards) or None to keep the old behaviour."""
    kind, title = split_type_prefix(q)
    prefixed = title != q.strip()
    films, yts, found_in = [], [], []
    fut_tm = POOL.submit(resolve_title_tmdb, title, kind) if prefixed else None
    try:
        films, yts, found_in = apps_search(title)
    except Exception as e:
        log("apps_search fail", title, type(e).__name__)
    if _exact_film(films, title):
        if not prefixed:
            return None
        cards = films[:max_cards]
        return "«%s» есть в приложениях: %s." % (title, ", ".join(x for x in found_in if x != "SmartTube") or ", ".join(found_in)), cards
    if fut_tm is None:
        fut_tm = POOL.submit(resolve_title_tmdb, title, kind)
    try:
        tm, score = fut_tm.result()
    except Exception as e:
        log("tmdb resolve fail", title, type(e).__name__)
        tm, score = None, 0.0
    if tm is None:
        log("title resolve miss", q, "->", title, "best=%.2f" % score)
        return None
    tkind = tm.get("_kind", "movie")
    canon = tm.get("title") or tm.get("name") or title
    log("title resolve", q, "->", title, "=>", canon, tm.get("id"), "sim=%.2f" % score)
    films2, found2 = [], []
    if norm(canon) != norm(title):
        names = [canon] + [x for x in (tm.get("original_title"), tm.get("original_name")) if x and norm(x) != norm(canon)]
        futs = [POOL.submit(apps_search, n) for n in names[:2]]
        for f in futs:
            try:
                ff, _, fi = f.result()
            except Exception as e:
                log("apps_search fail", canon, type(e).__name__)
                continue
            ff = [c for c in ff if _sim(canon, c.get("title")) >= 0.8 or relevant(canon, c.get("title"))]
            if ff and not films2:
                films2, found2 = ff, fi
    tcard = film_card(tm, tkind)
    year = None
    m = re.match(r"(\d{4})", tcard.get("subtitle") or "")
    if m:
        year = int(m.group(1))
    if year:
        films2 = [c for c in films2 if not _other_year(c, year)] or films2
    cards = films2[:max_cards]
    if tcard.get("imageUrl"):
        for c in cards:
            if not c.get("imageUrl"):
                c["imageUrl"] = tcard["imageUrl"]
    cards.append(tcard)
    src = ", ".join(x for x in found2 if x != "SmartTube")
    reply = "Нашёл «%s»%s." % (canon, (" в приложениях: " + src) if src else "")
    return reply, cards[:max_cards + 1]


def _other_year(card, year):
    ys = [int(y) for y in re.findall(r"(?<!\d)((?:19|20)\d\d)(?!\d)", card.get("subtitle") or "")]
    return bool(ys) and all(abs(y - year) > 1 for y in ys)


# ---------------------------------------------------------------- watch context (from the app: history / watchlist)
def normalize_context(ctx):
    """Keep only the known lists of the optional 'context' object; unknown fields and bad entries are ignored."""
    if not isinstance(ctx, dict):
        return None
    out = {}
    for key in ("watched", "watchlist", "recent_titles"):
        v = ctx.get(key)
        if not isinstance(v, list):
            continue
        items = []
        for it in v[:500]:
            if isinstance(it, str):
                items.append({"title": it})
            elif isinstance(it, dict):
                d = {}
                tid = it.get("tmdb_id", it.get("id"))
                try:
                    if tid is not None and str(tid).strip() != "":
                        d["tmdb_id"] = int(tid)
                except (TypeError, ValueError):
                    pass
                if it.get("kind") is not None:
                    d["kind"] = str(it.get("kind"))
                if it.get("title") is not None:
                    d["title"] = str(it.get("title"))
                items.append(d)
        out[key] = items
    return out or None


def context_ids(ctx):
    ids = set()
    for key in ("watched", "watchlist"):
        for it in (ctx or {}).get(key) or []:
            if isinstance(it, dict) and isinstance(it.get("tmdb_id"), int):
                ids.add(it["tmdb_id"])
    return ids


# ---------------------------------------------------------------- TV series status (new episodes for the watchlist)
TV_STATUS_TTL = 6 * 3600
TV_STATUS_TIMEOUT = 6
TV_STATUS_MAX = 50
TV_STATUS_CACHE = {}
TV_STATUS_LOCK = threading.Lock()
TV_POOL = ThreadPoolExecutor(max_workers=6, thread_name_prefix="tvstatus")


def _episode(e):
    if not isinstance(e, dict):
        return None
    try:
        season, episode = int(e.get("season_number")), int(e.get("episode_number"))
    except (TypeError, ValueError):
        return None
    return {"season": season, "episode": episode, "air_date": str(e.get("air_date") or ""), "name": str(e.get("name") or "")}


def tv_status_one(tid, now=None):
    now = time.time() if now is None else now
    with TV_STATUS_LOCK:
        hit = TV_STATUS_CACHE.get(tid)
    if hit and hit[0] > now:
        return dict(hit[1])
    d = tmdb("tv/%d" % tid, timeout=TV_STATUS_TIMEOUT)
    item = {"tmdb_id": int(tid), "name": str(d.get("name") or d.get("original_name") or ""),
            "status": str(d.get("status") or ""),
            "last_episode": _episode(d.get("last_episode_to_air")),
            "next_episode": _episode(d.get("next_episode_to_air"))}
    with TV_STATUS_LOCK:
        TV_STATUS_CACHE[tid] = (now + TV_STATUS_TTL, item)
    return dict(item)


def tv_status(ids):
    def one(tid):
        try:
            return tid, tv_status_one(tid)
        except Exception as e:
            log("tv status fail", tid, type(e).__name__)
            return tid, None
    futs = [(i, TV_POOL.submit(one, tid)) for i, tid in enumerate(ids)]
    res = [f.result() for _, f in sorted(futs, key=lambda x: x[0])]  # request order, whatever finishes first
    out = {"items": [it for _, it in res if it is not None]}
    errors = [tid for tid, it in res if it is None]
    if errors:
        out["errors"] = errors
    return out


def parse_tv_ids(query):
    raw = (urllib.parse.parse_qs(query).get("ids") or [""])[0]
    ids = []
    for part in raw.split(","):
        part = part.strip()
        if not part:
            continue
        if not part.isdigit():
            raise ValueError("bad id")
        tid = int(part)
        if tid not in ids:
            ids.append(tid)
    if len(ids) > TV_STATUS_MAX:
        raise ValueError("too many ids")
    return ids


# ---------------------------------------------------------------- mood / recommendation route
MOOD_TIMEOUT = 60  # agent fallback for mood phrases
MOOD_LIMIT = 8
MOOD_PROGRESS = "Подбираю…"

_M_ASK = re.compile(r"\b(что[- ]нибудь|что[- ]то|что нибудь|что то|чего[- ]нибудь|чего[- ]то|посоветуй\w*|посоветуйте|"
                    r"подбери\w*|подберите|порекомендуй\w*|предложи\w*|хочу|хочется|хотим|посмотреть|глянуть)\b")
_M_MOOD = re.compile(r"\b(легк\w*|весел\w*|смешн\w*|добр\w*|уютн\w*|мрачн\w*|напряженн\w*|страшн\w*|жутк\w*|"
                     r"романтичн\w*|романтик\w*|умн\w*|подумать|экшн\w*|боевик\w*|комеди\w*|триллер\w*|"
                     r"ужас\w*|хоррор\w*|мелодрам\w*|для всей семьи|семейн\w*)\b")
_M_COMPANY = re.compile(r"\bс (женой|девушкой|мужем|парнем|любимой|любимым)\b")
_M_LIKE = re.compile(r"\b(?:похож\w*\s+на|в стиле|как)\s+(.+)$")
_M_LIKE_TAIL = re.compile(r"\s+(только|но|посвежее|поновее|новое|новей|свежее|постарше|старое|покороче|короткое|"
                          r"на вечер|чтобы)\b.*$")
_M_NOT_LIKE = re.compile(r"^(называ|дела|там|тут|обычно|всегда|можно|быть|же)\b")
_M_TV = re.compile(r"\b(сериал\w*|сериалы)\b")

_M_GENRES = [  # (regex, genres, label for reply)
    (re.compile(r"\bстрашн\w*|\bжутк\w*|\bужас\w*|\bхоррор\w*"), [27], "ужасы"),
    (re.compile(r"\bмрачн\w*|\bнапряженн\w*"), [53, 80], "мрачные триллеры"),
    (re.compile(r"\bтриллер\w*"), [53], "триллеры"),
    (re.compile(r"\bромантичн\w*|\bромантик\w*|\bмелодрам\w*"), [10749, 35], "романтичные фильмы"),
    (re.compile(r"с (женой|девушкой|мужем|парнем|любимой|любимым)\b"), [10749, 35], "романтичные комедии"),
    (re.compile(r"\bумн\w*|\bподумать"), [18, 878], "умные фильмы"),
    (re.compile(r"\bэкшн\w*|\bбоевик\w*"), [28], "боевики"),
    (re.compile(r"\bлегк\w*|\bвесел\w*|\bсмешн\w*|\bкомеди\w*"), [35], "комедии"),
    (re.compile(r"\bдобр\w*|\bдля всей семьи|\bсемейн\w*|\bуютн\w*"), [10751], "добрые семейные фильмы"),
]
_M_LIGHT = re.compile(r"\b(легк\w*|весел\w*|смешн\w*)\b")


def _mood_like_title(t):
    m = _M_LIKE.search(t)
    if not m:
        return None
    x = _M_LIKE_TAIL.sub("", m.group(1)).strip(" ,.?!")
    x = re.sub(r"^(фильм\w*|сериал\w*|кино|мультик\w*)\s+", "", x).strip()
    if not x or _M_NOT_LIKE.match(x) or len(x.split()) > 7:
        return None
    return x


def extract_mood(text, today=None):
    """Rule-based parse of a mood/recommendation phrase. Returns None if the phrase is not a mood request,
    else a dict {kind, genres, genre_label, runtime_lte, runtime_label, fresh, like, light}."""
    t = _dnorm(text)
    if not t or YT_RE.search(t):
        return None
    like = _mood_like_title(t) if re.search(r"\b(как|похож\w* на|в стиле)\b", t) else None
    ask = bool(_M_ASK.search(t))
    mood = bool(_M_MOOD.search(t)) or bool(_M_COMPANY.search(t))
    genres, label = [], None
    for rx, gs, lab in _M_GENRES:
        if rx.search(t):
            genres, label = list(gs), lab
            break
    cartoon = bool(re.search(r"\b(мультик\w*|мультфильм\w*|мульт|анимац\w*)\b", t))
    if cartoon and 16 not in genres:
        if not genres:
            genres, label = [16], "мультфильмы"
        else:
            genres.append(16)
            if label == "добрые семейные фильмы":
                label = "мультфильмы для всей семьи"
    runtime, rlabel = None, None
    if re.search(r"\bполтора часа\b|\b1[.,]5 часа\b", t):
        runtime, rlabel = 100, "до 1 ч 40 мин"
    elif re.search(r"\b(коротк\w*|недолг\w*|покороче)\b", t):
        runtime, rlabel = 95, "до 1 ч 35 мин"
    fresh = None
    if re.search(r"\b(посвежее|поновее|свеж\w*|новее|новые|новый|новое|новых|недавн\w*)\b", t):
        fresh = "new"
    elif re.search(r"\b(стар\w*|постарше|классик\w*)\b", t):
        fresh = "old"
    evening = bool(re.search(r"\b(на вечер|вечером|на ночь)\b", t))
    signal = mood or cartoon or like or runtime or (ask and (fresh or evening))
    if not signal:
        return None
    return {"kind": "tv" if _M_TV.search(t) else "movie", "genres": genres, "genre_label": label,
            "light": bool(_M_LIGHT.search(t)), "runtime_lte": runtime, "runtime_label": rlabel,
            "fresh": fresh, "like": like, "evening": evening}


def is_mood(text):
    return extract_mood(text) is not None


def _fresh_bounds(fresh, kind, today=None):
    today = today or datetime.date.today()
    pre = "primary_release_date" if kind == "movie" else "first_air_date"
    if fresh == "new":
        try:
            d = today.replace(year=today.year - 3)
        except ValueError:
            d = today.replace(year=today.year - 3, day=28)
        return {pre + ".gte": d.isoformat()}
    if fresh == "old":
        return {pre + ".lte": "2000-12-31"}
    return {}


def _mood_ok(m, kind, exclude):
    if m.get("id") in exclude:
        return False
    if not m.get("poster_path"):
        return False
    if kind == "movie" and not GOOD_Q.search(str(m.get("release_quality") or "")):
        return False  # same availability filter as tmdb_collection (1080p/4K/WEB-DL/BD)
    return True


def _genre_spec(p, kind=None):
    """(required genre ids, require_all) for a mood request, or (None, False) if it names no genre.
    Same mapping as the discover query: TV ids differ, family + animation must both match, otherwise any."""
    gs = list(p.get("genres") or [])
    if not gs:
        return None, False
    kind = kind or p.get("kind") or "movie"
    if kind == "tv":
        gs = [TV_GENRES.get(g, g) for g in gs]
    gs = list(dict.fromkeys(gs))
    return gs, (10751 in gs and 16 in gs)


def _genre_ids_of(m):
    ids = m.get("genre_ids")
    if ids is None and isinstance(m.get("genres"), list):
        ids = [g.get("id") for g in m["genres"] if isinstance(g, dict)]
    if ids is None:
        return None
    out = set()
    for g in ids:
        try:
            out.add(int(g))
        except (TypeError, ValueError):
            pass
    return out


COMEDY_EXCLUDE = (53, 27, 80)  # thriller, horror, crime: not for a plain comedy request


def _comedy_exclude(p, kind=None):
    """Genres a card must NOT have: for a plain comedy request (35 wanted, no dark/thriller/horror/crime wanted)."""
    if not p:
        return ()
    gs, _ = _genre_spec(p, kind)
    if not gs or 35 not in gs:
        return ()
    if set(p.get("genres") or []) & set(COMEDY_EXCLUDE):
        return ()
    return COMEDY_EXCLUDE


def _genre_match(ids, gs, require_all):
    if not gs or ids is None:
        return ids is None  # unknown genres are resolved by the caller; here None means "cannot tell"
    return all(g in ids for g in gs) if require_all else any(g in ids for g in gs)


def _fill_genres(items, kind):
    """Resolve genres of raw TMDB items that carry none, with one parallel batch of detail lookups."""
    missing = [m for m in items if _genre_ids_of(m) is None and m.get("id")]
    if not missing:
        return

    def one(m):
        try:
            d = tmdb("%s/%d" % (kind, int(m["id"])))
            if isinstance(d.get("genres"), list):
                m["genres"] = d["genres"]
            elif d.get("genre_ids") is not None:
                m["genre_ids"] = d["genre_ids"]
        except Exception as e:
            log("mood genre lookup fail", kind, m.get("id"), type(e).__name__)
    for f in [POOL.submit(one, m) for m in missing]:
        f.result()


def _keep_genre(items, gs, require_all, kind, what, exclude_genres=()):
    """Drop raw TMDB items whose genres do not satisfy the requested genre, or that carry an excluded genre
    (plain comedy: thriller/horror/crime). Items without genre data are checked via details; if still unknown
    they are dropped (cannot confirm the genre)."""
    if not gs:
        return items
    _fill_genres(items, kind)
    kept, dropped = [], []
    for m in items:
        ids = _genre_ids_of(m)
        if (ids is not None and _genre_match(ids, gs, require_all)
                and not (exclude_genres and ids & set(exclude_genres))):
            kept.append(m)
        else:
            dropped.append(m.get("title") or m.get("name"))
    if dropped:
        log("mood drop genre mismatch", what, gs, len(dropped), dropped[:8])
    return kept


def mood_discover(p, exclude, limit=MOOD_LIMIT):
    kind = p["kind"]
    params = {"sort_by": "popularity.desc", "include_adult": "false", "vote_count.gte": 300,
              "vote_average.gte": 6.5, "region": "RU"}
    if p["genres"]:
        gs = [TV_GENRES.get(g, g) for g in p["genres"]] if kind == "tv" else p["genres"]
        gs = list(dict.fromkeys(gs))
        # alternatives are OR ("|"); family + animation («мультфильм для всей семьи») must both match ("," = AND)
        joiner = "," if (10751 in gs and 16 in gs) else "|"
        params["with_genres"] = joiner.join(str(g) for g in gs)
    if p.get("runtime_lte") and kind == "movie":
        params["with_runtime.lte"] = p["runtime_lte"]
    if kind == "movie":
        params["with_release_type"] = "4|5"
    params.update(_fresh_bounds(p.get("fresh"), kind))
    gs, require_all = _genre_spec(p, kind)
    excl = _comedy_exclude(p, kind)
    if excl and kind == "movie":
        params["without_genres"] = ",".join(str(g) for g in excl)
    res = []
    for page in (1, 2, 3):
        params["page"] = page
        d = tmdb("discover/" + kind, **params)
        for m in d.get("results", []):
            if _mood_ok(m, kind, exclude) and all(m.get("id") != r.get("id") for r in res):
                res.append(m)
        # with_genres is only a request to the API/mirror: re-check genre_ids of what actually came back
        res = _keep_genre(res, gs, require_all, kind, "discover", excl)
        if len(res) >= limit or page >= d.get("total_pages", 1):
            break
    return [film_card(m, kind) for m in res[:limit]]


def _date_ok(m, fresh):
    if not fresh:
        return True
    date = m.get("release_date") or m.get("first_air_date") or ""
    if not date:
        return False
    if fresh == "new":
        return date >= _fresh_bounds("new", "movie")["primary_release_date.gte"]
    return date <= "2000-12-31"


def mood_like(p, exclude, limit=MOOD_LIMIT):
    """«как X»: find X (movie, then tv), take TMDB recommendations. Returns (cards, found_title)."""
    x = p["like"]
    src, kind = None, "movie"
    order = ("tv", "movie") if p["kind"] == "tv" else ("movie", "tv")
    for k in order:
        r = tmdb("search/" + k, query=x).get("results", [])
        if r:
            src, kind = r[0], k
            break
    if not src:
        return [], x
    exclude = set(exclude) | {src.get("id")}
    res = []
    for page in (1, 2):
        d = tmdb("%s/%d/recommendations" % (kind, src["id"]), page=page)
        for m in d.get("results", []):
            if _mood_ok(m, kind, exclude) and _date_ok(m, p.get("fresh")) and all(m.get("id") != r.get("id") for r in res):
                res.append(m)
        if len(res) >= limit or page >= d.get("total_pages", 1):
            break
    gs, require_all = _genre_spec(p, kind)
    res = _keep_genre(res, gs, require_all, kind, "like", _comedy_exclude(p, kind))
    title = src.get("title") or src.get("name") or x
    return [film_card(m, kind) for m in res[:limit]], title


def mood_reply(p, like_title=None):
    tail = []
    if p.get("fresh") == "new":
        tail.append("посвежее")
    elif p.get("fresh") == "old":
        tail.append("из старых")
    if like_title:
        return "Похожее на «%s»%s:" % (like_title, (", " + ", ".join(tail)) if tail else "")
    label = p.get("genre_label")
    if p.get("light") and label == "комедии":
        label = "лёгкие комедии"
    what = label or ("сериалы" if p["kind"] == "tv" else "фильмы")
    if p["kind"] == "tv" and label and "сериал" not in label:
        what = "сериалы: " + label
    s = "Подобрал " + what
    if p.get("runtime_label"):
        s += " " + p["runtime_label"]
    if tail:
        s += ", " + ", ".join(tail)
    return s + ":"


def _ctx_lines(ctx):
    parts = []
    for key, lab in (("watched", "Уже смотрел"), ("watchlist", "Уже в списке «что посмотреть»"),
                     ("recent_titles", "Недавно смотрел")):
        n = [str(it["title"]) for it in (ctx or {}).get(key) or [] if isinstance(it, dict) and it.get("title")][:40]
        if n:
            parts.append("%s: %s." % (lab, "; ".join(n)))
    return " ".join(parts)


MOOD_PROMPT = """Ты подбираешь фильмы и сериалы для голосового ассистента ТВ-приставки. Сегодня {today}.
Пользователь сказал: «{text}». {ctx}
Ничего не выполняй и не используй инструменты. Подбери 8 реальных подходящих фильмов или сериалов (не предлагай то, что уже смотрели или что уже в списке).
Ответь ТОЛЬКО строгим JSON без markdown и пояснений:
{{"items":[{{"title":"<русское название>","year":<год>,"type":"movie|tv"}}],"reply":"<коротко по-русски, например: Подобрал для вас:>"}}"""


def parse_mood_items(out):
    d = extract_json(out)
    if isinstance(d, list):
        d = {"items": d}
    if not isinstance(d, dict):
        raise ValueError("agent JSON is not an object")
    items = []
    for it in (d.get("items") or d.get("candidates") or [])[:8]:
        if isinstance(it, str):
            it = {"title": it}
        if not isinstance(it, dict):
            continue
        title = str(it.get("title") or it.get("title_ru") or "").strip()
        if not title:
            continue
        typ = str(it.get("type") or it.get("kind") or "movie").lower()
        items.append({"title": title, "year": _year(it.get("year")),
                      "type": "tv" if typ in ("tv", "series", "serial", "сериал") else "movie"})
    return items, str(d.get("reply") or "").strip()


def _card_id(card):
    m = re.match(r"^seena://\w+/(\d+)/", card.get("openUrl") or "")
    return int(m.group(1)) if m else None


def mood_agent(text, ctx, exclude, p=None):
    set_progress(MOOD_PROGRESS)
    prompt = MOOD_PROMPT.format(today=datetime.date.today().isoformat(), text=text.replace("»", "").replace("«", ""),
                                ctx=_ctx_lines(ctx))
    gs_movie, all_movie = _genre_spec(p) if p else (None, False)
    # a genre was asked for: fetch discover candidates for it in parallel with the agent, to top up after filtering
    topup = POOL.submit(mood_discover, p, exclude) if gs_movie else None
    items, reply = parse_mood_items(run_agent_raw(prompt, MOOD_TIMEOUT))
    raw = {} if gs_movie else None
    cards = (tmdb_titles(items, MOOD_LIMIT, raw=raw) if raw is not None else tmdb_titles(items, MOOD_LIMIT)) if items else []
    cards = [c for c in cards if _card_id(c) not in exclude]
    if gs_movie and cards:
        cards = _agent_genre_filter(cards, raw, p)
    if topup is not None and len(cards) < MOOD_LIMIT:
        try:
            have = {_card_id(c) for c in cards}
            cards += [c for c in topup.result() if _card_id(c) not in have and _card_id(c) not in exclude]
        except Exception as e:
            log("mood topup fail", type(e).__name__)
    cards = cards[:MOOD_LIMIT]
    if gs_movie and cards:
        return mood_reply(p), cards
    return ((reply or "Подобрал для вас:") if cards else "Не нашёл, что посоветовать. Попробуйте сказать иначе."), cards


def _agent_genre_filter(cards, raw, p):
    """Keep agent-suggested cards whose TMDB genres satisfy the requested genre."""
    kept = []
    by_kind = {}
    for c in cards:
        info = raw.get(c.get("openUrl"))
        if info is None:
            # titles resolved by a replacement tmdb_titles (tests) or unknown: look the id up directly
            cid = _card_id(c)
            kind = "tv" if "/tv/" in (c.get("openUrl") or "") else "movie"
            info = ({"id": cid}, kind) if cid else None
        if info is None:
            continue
        by_kind.setdefault(info[1], []).append(info[0])
    ok = set()
    for kind, ms in by_kind.items():
        gs, require_all = _genre_spec(p, kind)
        for m in _keep_genre(ms, gs, require_all, kind, "agent", _comedy_exclude(p, kind)):
            ok.add((kind, m.get("id")))
    for c in cards:
        cid = _card_id(c)
        kind = "tv" if "/tv/" in (c.get("openUrl") or "") else "movie"
        if (kind, cid) in ok:
            kept.append(c)
    return kept


def mood_search(text, ctx=None):
    p = extract_mood(text)
    exclude = context_ids(ctx)
    if p["like"]:
        try:
            cards, title = mood_like(p, exclude)
        except Exception as e:
            log("mood like fail", type(e).__name__)
            cards, title = [], p["like"]
        if cards:
            return mood_reply(p, title), cards
        if not (p["genres"] or p["runtime_lte"]):
            return mood_agent(text, ctx, exclude, p)
    if p["genres"] or p["runtime_lte"]:
        cards = mood_discover(p, exclude)
        if cards:
            return mood_reply(p), cards
        return "Не нашёл подходящих вариантов.", []
    return mood_agent(text, ctx, exclude, p)


# ---------------------------------------------------------------- watchlist intents the app did not catch
# The app handles its own watchlist, but speech variants («виш-лист», «вишнист», no «в») can slip past its
# phrase parser and reach the bridge. The bridge cannot change the list, so it must not pretend it did.
LIST_CMD_HINT = "Не понял команду списка. Скажите: добавь <название> в список"
_LIST_VARIANT = re.compile(r"\b(?:виш|вишь|виж|вотч|watch|wish)\s*-?\s*(?:лист|лыст)\w*|\bвишлис\w*|\bвишн[ие]ст\w*|"
                           r"\bвотчлист\w*|\bwishlist\w*|\bwatchlist\w*")
_LIST_WORD = re.compile(r"\b(?:вишлист\w*|список|списке|списка|списку|списки)\b|\bсписок\w* посмотреть позже\b|"
                        r"\bпосмотреть позже\b")
_LIST_ADD = re.compile(r"\b(?:добав\w*|занеси|занести|запиши|записать|сохрани|сохранить|отложи|отложить|внеси|внести)\b")
_LIST_REMOVE = re.compile(r"\b(?:убери|убрать|удали|удалить|вычеркни|вычеркнуть|исключи|исключить|очисти|очистить)\b")
_LIST_QUESTION = re.compile(r"\b(?:как(?:ой|ая|ое|ие)|что|чего|покажи|показать|открой|зачитай|прочитай|перечисли|"
                            r"назови|есть ли|сколько)\b")
_LIST_MINE = re.compile(r"\b(?:у меня|мой|моя|моем|моём|мне|наш)\b")


def _list_norm(text):
    t = (text or "").lower().replace("ё", "е")
    t = _LIST_VARIANT.sub(" вишлист ", t)
    t = "".join(ch if (ch.isalnum() or ch.isspace()) else " " for ch in t)
    return re.sub(r"\s+", " ", t).strip()


# «удали фильм Книга Илая» / «убери сериал …»: a remove verb followed by a type word and a title, with no
# list word. The app 1.2.4 forwards this to the bridge, which used to answer with YouTube results.
_LIST_REMOVE_TYPED = re.compile(r"^(?:пожалуйста )?(?:убери|убрать|удали|удалить|вычеркни|исключи)\s+"
                               r"(?:этот |эту |это )?(?:фильм|фильма|сериал|сериала|мультфильм|кино|видео)\s+\S+")
_HISTORY_WORD = re.compile(r"\bистори\w*")


def list_intent(text):
    """'add' / 'remove' for a watchlist change, 'show' for a question about my list, else None."""
    t = _list_norm(text)
    if t and not _LIST_WORD.search(t) and _LIST_REMOVE_TYPED.search(t) and not _HISTORY_WORD.search(t):
        return "remove"
    if not t or not _LIST_WORD.search(t):
        return None
    if _LIST_ADD.search(t):
        return "add"
    if _LIST_REMOVE.search(t):
        return "remove"
    if "вишлист" in t or _LIST_MINE.search(t) or re.search(r"\bспис(?:ок|ке|ка)\b.*\bпосмотреть\b", t):
        if _LIST_QUESTION.search(t) or _LIST_MINE.search(t) or t in ("вишлист", "мой вишлист", "список"):
            return "show"
    return None


def list_intent_answer(intent, context):
    if intent in ("add", "remove"):
        return LIST_CMD_HINT, []
    items = (context or {}).get("watchlist") or []
    titles = []
    for it in items:
        title = (it.get("title") if isinstance(it, dict) else str(it)) or ""
        title = title.strip()
        if title and title not in titles:
            titles.append(title)
    if not titles:
        return "Список пуст.", []
    return "В вашем списке: %s." % ", ".join("«%s»" % x for x in titles), []


# ---------------------------------------------------------------- player commands the app handles itself
# v1.2.5 backstop: player phrases that slipped past the app parser («продолжить просмотр», «сделай
# погромче», «перемотай …») must not be searched as titles in the apps. The bridge cannot control the
# player, so it answers without cards.
PLAYER_CMD_REPLY = "Это команда плеера. Если плеер не отреагировал, повторите команду короче: «продолжи», «пауза», «громче»."
_PC_POLITE = r"(?:(?:пожалуйста|можно|давай|а|ну|слушай)\s+)*"
_PC_TAIL = r"(?:\s+(?:пожалуйста|плиз))?"
_PLAYER_CMD = re.compile(
    "^" + _PC_POLITE + "(?:"
    r"(?:продолжи|продолжить|продолжай|возобнови|возобновить)(?:\s+(?:просмотр|смотреть|воспроизведение|видео|фильм|сериал))?"
    r"|продолж\w*\s+(?:просмотр|смотреть)"
    r"|(?:играй|играть|воспроизведи)(?:\s+дальше)?"
    r"|(?:сними|снять)\s+(?:с\s+)?паузу|play|resume|continue"
    r"|(?:поставь\s+|поставить\s+)?(?:на\s+)?пауз[ауе]|pause"
    r"|стоп|stop|останов(?:и|ись|ить|ите)(?:\s+(?:видео|фильм|воспроизведение))?"
    r"|(?:сделай|сделать|прибавь|прибавить|добавь|убавь|убавить)?\s*(?:звук\s+)?(?:по)?(?:громче|тише)(?:\s+звук)?"
    r"|(?:сделай|сделать)\s+звук\s+(?:по)?(?:громче|тише)"
    r"|(?:прибавь|убавь|увеличь|уменьши)\s+(?:звук|громкость)"
    r"|(?:выключи|включи)\s+звук"
    r"|перемотай\b.*|перемотать\b.*|промотай\b.*|промотать\b.*|отмотай\b.*|мотай\b.*|перемотка\b.*"
    r"|(?:следующая|следующую|предыдущая|предыдущую|прошлая|прошлую)\s+(?:серия|серию)"
    r"|сколько\s+(?:осталось|уже\s+идет|идет)(?:\s+времени)?"
    r")" + _PC_TAIL + "$")


def player_command_phrase(text):
    t = (text or "").lower().replace("ё", "е")
    t = "".join(ch if (ch.isalnum() or ch.isspace()) else " " for ch in t)
    t = re.sub(r"\s+", " ", t).strip()
    return bool(t) and bool(_PLAYER_CMD.match(t))


# ---------------------------------------------------------------- English titles -> Russian via TMDB
_LATIN_TITLE = re.compile(r"^[A-Za-z0-9 .:'&,!?\-]+$")
_EN_STOP = {"the", "a", "an", "of", "and"}


def english_title_ru(q):
    """If q is a Latin-script title, return its Russian TMDB title (e.g. Interstellar -> Интерстеллар), else None."""
    q = (q or "").strip()
    if not q or not _LATIN_TITLE.match(q) or not re.search(r"[A-Za-z]", q):
        return None
    want = norm(q)
    try:
        cands = [m for m in _tmdb_candidates(q) if m.get("media_type") in (None, "movie", "tv")]
    except Exception as e:
        log("english title tmdb fail", q, type(e).__name__)
        return None
    best, best_key = None, None
    for m in cands:
        names = [m.get("original_title"), m.get("original_name"), m.get("title"), m.get("name")]
        sim = max((_sim(want, n) for n in names if n), default=0.0)
        if sim < 0.8:
            continue
        orig = norm(m.get("original_title") or m.get("original_name") or "")
        key = (1 if abs(sim - 1.0) < 1e-9 else 0, 1 if orig == want else 0, m.get("popularity") or 0)
        if best_key is None or key > best_key:
            best, best_key = m, key
    if best is None:
        return None
    ru = (best.get("title") or best.get("name") or "").strip()
    if not ru or not re.search(r"[А-Яа-яЁё]", ru) or norm(ru) == want:
        return None
    log("english title", q, "->", ru, "tmdb=%s" % best.get("id"))
    return ru


# ---------------------------------------------------------------- routing
YT_RE = re.compile(r"\b(на |в |с )?(ютуб\w*|ютьюб\w*|youtube|you tube)\b", re.I)
FILLER_RE = re.compile(r"^(пожалуйста\s+)?(найди|найти|поищи|покажи|включи|открой|хочу посмотреть|давай|поиск)(\s+мне)?\s+", re.I)
COLL_RE = re.compile(r"(подборк|лучш|топ[ -]?\d*|посоветуй|что посмотреть|новинк|собери|составь|рекоменд|популярн|самые)", re.I)
MONTHS = {"месяц": 31, "недел": 7, "полгода": 183, "квартал": 92}


def clean_query(t):
    t = t.strip().strip(".!?")
    t = FILLER_RE.sub("", t)
    t = YT_RE.sub(" ", t)
    t = re.sub(r"\s+", " ", t).strip(" ,.")
    return t


def heuristic_collection(t):
    low = t.lower()
    today = datetime.date.today()
    p = {"kind": "tv" if re.search(r"сериал", low) else "movie"}
    genres = []
    for k, g in GENRES.items():
        if k in low and g not in genres:
            genres.append(g)
    if p["kind"] == "tv":
        genres = [TV_GENRES.get(g, g) for g in genres]
    p["genres"] = genres
    m = re.search(r"\b(19\d\d|20\d\d)\b", low)
    if m:
        p["year"] = int(m.group(1))
    elif re.search(r"(этого|этом|текущего|нынешнего) год", low):
        p["year"] = today.year
    elif re.search(r"прошл\w* год", low):
        p["year"] = today.year - 1
    for k, days in MONTHS.items():
        if re.search(r"(последн\w*|прошл\w*|за)\s+(\w+\s+)?" + k, low):
            p["date_from"] = (today - datetime.timedelta(days=days)).isoformat()
            p["date_to"] = today.isoformat()
            p.pop("year", None)
    p["sort"] = "popularity.desc" if re.search(r"(популярн|новинк|нов\w+ фильм)", low) else "vote_average.desc"
    p["quality"] = True
    return p


GENRE_NAMES = {53: "триллеров", 27: "ужасов", 35: "комедий", 28: "боевиков", 878: "фантастики", 18: "драм", 16: "мультфильмов",
               9648: "детективов", 80: "криминальных фильмов", 12: "приключений", 10749: "мелодрам", 99: "документальных фильмов",
               10751: "семейных фильмов", 10752: "военных фильмов", 14: "фэнтези", 36: "исторических фильмов"}


def describe_collection(p, n):
    what = "сериалов" if p.get("kind") == "tv" else "фильмов"
    if p.get("genres") and p.get("kind") != "tv":
        what = ", ".join(GENRE_NAMES.get(g, "") for g in p["genres"] if g in GENRE_NAMES) or what
    when = ""
    if p.get("year"):
        when = " за %s год" % p["year"]
    elif p.get("date_from"):
        when = " с %s" % ".".join(reversed(p["date_from"].split("-")))
    q = ", которые уже вышли в цифре (4K / WEB-DL)" if p.get("quality") and p.get("kind") != "tv" else ""
    return "Лучшее из %s%s%s — %d по рейтингу TMDB." % (what, when, q, n) if n else "Не нашёл подходящих %s%s." % (what, when)


AGENT_PROMPT = """Ты планировщик голосового ассистента ТВ-приставки. Сегодня {today}. Пользователь сказал: «{text}».
Ничего не выполняй и не используй инструменты. Ответь ОДНОЙ строкой строгого JSON без markdown, один из вариантов:
{{"kind":"youtube","query":"<поисковый запрос для YouTube>","reply":"<коротко по-русски>"}}
{{"kind":"apps","query":"<точное название фильма/сериала>","reply":"..."}}
{{"kind":"tmdb_discover","type":"movie|tv","genres":[<id жанров TMDB>],"year":<год или null>,"date_from":"YYYY-MM-DD|null","date_to":"YYYY-MM-DD|null","sort":"vote_average.desc|popularity.desc","quality":true,"reply":"..."}}
{{"kind":"tmdb_titles","items":[{{"title":"<название>","year":<год>,"type":"movie|tv"}}],"reply":"..."}}  (до 12 реальных тайтлов, для запросов вида «похожие на…», «с актёром…», «экранизации…»)
{{"kind":"answer","reply":"<короткий ответ по-русски>"}}
Список «что посмотреть» (вишлист) хранится только в приложении, ты не можешь его менять. Никогда не пиши, что добавил, добавляешь, убрал или удалил что-то в списке/вишлисте. Если спрашивают, что в списке, используй context.watchlist из запроса.{ctx}"""


def run_agent(text, context=None):
    c = conf()
    items = (context or {}).get("watchlist") if isinstance(context, dict) else None
    if items is None:
        ctx_line = ""
    else:
        titles = [str(it.get("title")).strip() for it in items if isinstance(it, dict) and it.get("title")]
        ctx_line = " context.watchlist: %s." % ("; ".join(titles) if titles else "пусто")
    prompt = AGENT_PROMPT.format(today=datetime.date.today().isoformat(), text=text.replace("»", "").replace("«", ""),
                                 ctx=ctx_line)
    os.makedirs("/root/vb-agent", exist_ok=True)
    t0 = time.time()
    p = subprocess.run(["cursor-agent", "-p", prompt, "--model", c["model"], "--output-format", "text", "--trust"],
                       cwd="/root/vb-agent", capture_output=True, text=True, timeout=c["agent_timeout"])
    out = p.stdout.strip()
    log("agent %.1fs rc=%s out=%s" % (time.time() - t0, p.returncode, out[:300].replace("\n", " ")))
    m = re.search(r"\{.*\}", out, re.S)
    if not m:
        raise ValueError("agent returned no JSON")
    return json.loads(m.group(0))



# ---------------------------------------------------------------- descriptive search ("не помню название")
DESC_TIMEOUT = 30  # seconds for the identification call to cursor-agent
PROGRESS_TEXT = "Вспоминаю название…"
CURRENT_JOB = threading.local()  # job id of the request being processed in this thread (for interim progress)

_D_MEDIA = r"(фильм\w*|кино|киношк\w*|сериал\w*|мультик\w*|мультфильм\w*|мульт|аниме|ролик\w*|видео|клип\w*|передач\w*|кинолент\w*)"
_D_FORGOT = re.compile(
    r"(не помню|не помним|не могу вспомнить|не вспомню|забыл\w*|вылетело из головы|вылетело из памяти|"
    r"как (же )?(он |она |оно |это |там )?(называ\w+)|название (вылетело|забыл\w*))")
_D_NAME_Q = re.compile(r"\bкак (же )?(называ\w+)\b.*\b" + _D_MEDIA + r"\b|\b" + _D_MEDIA + r"\b.*\bкак (же )?(называ\w+)\b")
_D_WHERE = re.compile(r"\b" + _D_MEDIA + r"\b.*\b(где|в котором|в которой|в которых|котор\w+)")
_D_THAT = re.compile(r"\b(тот|та|то|этот|эта|такой|такая) " + _D_MEDIA + r"\b.*(\bс \w+|\bсо \w+|\bгде\b|\bпро\b|\bкотор)")
_D_ABOUT = re.compile(r"\b(мультик\w*|мультфильм\w*|мульт|аниме|фильм\w*|сериал\w*|кино)\s+(про|о|об)\s+(.+)")
_D_COLL = re.compile(r"(подборк|лучш|топ[ -]?\d*|посоветуй|что посмотреть|новинк|собери|составь|рекоменд|популярн|самые|"
                     r"список|похож\w* на)")
_D_YT_MEDIA = re.compile(r"\b(ролик\w*|видео|клип\w*|ютуб\w*|ютьюб\w*|youtube)\b")

def _dnorm(text):
    t = (text or "").lower().replace("ё", "е")
    t = re.sub(r"[,.!?;:\"«»()]+", " ", t)
    return re.sub(r"\s+", " ", t).strip()


def is_descriptive(text):
    """True for phrases that describe a film/series/cartoon/video whose title the user forgot, e.g.
    «фильм где Киану киллер мстит за собаку», «мультик про крысу-повара», «как называется сериал …»,
    «ролик на ютубе где кот падает в аквариум». Plain titles, plain YouTube searches and collections are False."""
    t = _dnorm(text)
    if not t:
        return False
    forgot = bool(_D_FORGOT.search(t))
    if _D_COLL.search(t) and not forgot:
        return False  # collections stay on the TMDB route
    has_media = bool(re.search(r"\b" + _D_MEDIA + r"\b", t))
    if forgot:
        # needs something to identify; a bare «не помню» is not enough
        return has_media or bool(_D_YT_MEDIA.search(t)) or len(t.split()) >= 4
    if _D_NAME_Q.search(t):
        return True
    if _D_WHERE.search(t) and len(t.split()) >= 4:
        return True
    if _D_THAT.search(t):
        return True
    m = _D_ABOUT.search(t)
    if m:
        rest = m.group(3).split()
        cartoon = bool(re.match(r"(мультик|мультфильм|мульт|аниме)", m.group(1)))
        # «мультик про крысу-повара»: a described character/plot; a single generic topic word is not enough
        if len(rest) >= 2 or (rest and "-" in rest[0]) or (cartoon and rest):
            return True
    return False


def descriptive_is_youtube(text):
    return bool(_D_YT_MEDIA.search(_dnorm(text)))


DESC_PROMPT = """Ты помогаешь найти фильм, сериал, мультфильм или ролик YouTube по описанию, когда человек не помнит название.
Сегодня {today}. Человек сказал: «{text}».
Ничего не выполняй и не используй инструменты. Вспомни, о чём речь, и ответь ТОЛЬКО строгим JSON без markdown и без пояснений:
{{"kind":"film|series|cartoon|youtube","candidates":[{{"title_ru":"<русское название>","title_orig":"<оригинальное название>","year":<год или null>,"confidence":<0.0-1.0>,"youtube_query":"<поисковый запрос для YouTube или пусто>"}}]}}
Правила: не больше 3 кандидатов, от самого вероятного к менее вероятному. kind=youtube, если речь о ролике/клипе/видео на YouTube;
тогда в youtube_query дай лучший поисковый запрос, а в title_ru — название ролика или канал, если знаешь (иначе пусто).
Для фильмов/сериалов/мультфильмов title_ru — название, под которым тайтл известен в России. Если ничего не вспомнил, верни {{"kind":"film","candidates":[]}}."""


def extract_json(out):
    """Parse the first JSON object from agent output; tolerate markdown code fences and surrounding text."""
    s = (out or "").strip()
    s = re.sub(r"`{3}(?:json|JSON)?", "", s).strip()
    try:
        return json.loads(s)
    except ValueError:
        pass
    starts = [i for i in (s.find("{"), s.find("[")) if i != -1]
    if starts and s[min(starts)] == "[":
        try:
            return json.loads(s[min(starts):s.rfind("]") + 1])
        except ValueError:
            pass
    start = s.find("{")
    while start != -1:
        depth, in_str, esc = 0, False, False
        for i in range(start, len(s)):
            ch = s[i]
            if in_str:
                if esc:
                    esc = False
                elif ch == "\\":
                    esc = True
                elif ch == '"':
                    in_str = False
                continue
            if ch == '"':
                in_str = True
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    try:
                        return json.loads(s[start:i + 1])
                    except ValueError:
                        break
        start = s.find("{", start + 1)
    raise ValueError("agent returned no JSON")


def _year(v):
    try:
        y = int(str(v)[:4])
        return y if 1880 <= y <= 2100 else None
    except (TypeError, ValueError):
        return None


def parse_descriptive(out):
    """Normalize the agent answer to {"kind", "candidates": [<=3 dicts]}."""
    d = extract_json(out)
    if isinstance(d, list):
        d = {"candidates": d}
    if not isinstance(d, dict):
        raise ValueError("agent JSON is not an object")
    kind = str(d.get("kind") or "").lower().strip()
    kind = {"movie": "film", "tv": "series", "serial": "series", "show": "series", "animation": "cartoon",
            "video": "youtube", "clip": "youtube", "yt": "youtube"}.get(kind, kind)
    cands = []
    for c in (d.get("candidates") or [])[:3]:
        if isinstance(c, str):
            c = {"title_ru": c}
        if not isinstance(c, dict):
            continue
        title_ru = str(c.get("title_ru") or c.get("title") or "").strip()
        title_orig = str(c.get("title_orig") or "").strip()
        yq = str(c.get("youtube_query") or "").strip()
        if not (title_ru or title_orig or yq):
            continue
        try:
            conf_ = float(c.get("confidence", 0.5))
        except (TypeError, ValueError):
            conf_ = 0.5
        cands.append({"title_ru": title_ru, "title_orig": title_orig, "year": _year(c.get("year")),
                      "confidence": max(0.0, min(1.0, conf_)), "youtube_query": yq})
    if kind not in ("film", "series", "cartoon", "youtube"):
        kind = "youtube" if (cands and cands[0]["youtube_query"] and not cands[0]["title_ru"]) else "film"
    return {"kind": kind, "candidates": cands}


def run_agent_raw(prompt, timeout):
    """Same cursor-agent invocation and model as run_agent(), with a caller-chosen timeout."""
    c = conf()
    os.makedirs("/root/vb-agent", exist_ok=True)
    t0 = time.time()
    p = subprocess.run(["cursor-agent", "-p", prompt, "--model", c["model"], "--output-format", "text", "--trust"],
                       cwd="/root/vb-agent", capture_output=True, text=True, timeout=timeout)
    out = p.stdout.strip()
    log("agent %.1fs rc=%s out=%s" % (time.time() - t0, p.returncode, out[:300].replace("\n", " ")))
    return out


def identify_descriptive(text):
    c = conf()
    timeout = float(c.get("descriptive_timeout", DESC_TIMEOUT))
    prompt = DESC_PROMPT.format(today=datetime.date.today().isoformat(), text=text.replace("»", "").replace("«", ""))
    return parse_descriptive(run_agent_raw(prompt, timeout))


def set_progress(text):
    """Interim status stored in the pending job. The 1.1.6 app ignores 'text' while status=pending, so this is
    harmless for it and available to a future app version / GET polling clients."""
    job_id = getattr(CURRENT_JOB, "id", None)
    if not job_id:
        return
    with JOBS_LOCK:
        job = JOBS.get(job_id)
        if job is not None and job.get("status") == "pending":
            job["text"] = text
            job["progress"] = text


def tmdb_lookup(title, year=None, kind="movie"):
    """Best TMDB hit for a title (poster/year), or None. Never raises."""
    ykey = "year" if kind == "movie" else "first_air_date_year"
    try:
        p = {"query": title}
        if year:
            p[ykey] = year
        r = [m for m in tmdb("search/" + kind, **p).get("results", []) if m.get("poster_path")]
        if not r and year:
            p.pop(ykey, None)
            r = [m for m in tmdb("search/" + kind, **p).get("results", []) if m.get("poster_path")]
        return film_card(r[0], kind) if r else None
    except Exception as e:
        log("tmdb lookup fail", title, type(e).__name__)
        return None


def _cand_name(c):
    return c["title_ru"] or c["title_orig"]


def _label(c, year=None):
    y = year or c.get("year")
    return "«%s»%s" % (_cand_name(c), " (%s)" % y if y else "")


def descriptive_search(text, max_cards):
    set_progress(PROGRESS_TEXT)
    res = identify_descriptive(text)
    kind, cands = res["kind"], res["candidates"]
    if descriptive_is_youtube(text) and kind != "youtube" and not any(_cand_name(c) for c in cands):
        kind = "youtube"
    if not cands:
        if kind == "youtube" or descriptive_is_youtube(text):
            q = clean_query(text)
            try:
                cards = youtube(q, max_cards) if q else []
            except Exception as e:
                log("youtube fail", type(e).__name__)
                cards = []
            return ("Не вспомнил точный ролик, вот что нашлось на YouTube по описанию." if cards
                    else "Не смог вспомнить, что это за ролик. Попробуйте описать иначе."), cards
        return "Не смог вспомнить название по описанию. Попробуйте описать иначе.", []

    if kind == "youtube":
        top = cands[0]
        q = top["youtube_query"] or _cand_name(top)
        cards = youtube(q, max_cards) if q else []
        name = _cand_name(top)
        named = [c for c in cands if _cand_name(c)]
        if len(named) > 1 and top["confidence"] < 0.7:
            reply = "Возможно: %s." % ", ".join(_label(c) for c in named)
        elif name:
            reply = "Похоже, это %s." % _label(top)
        else:
            reply = "Вот что нашлось на YouTube по описанию."
        return (reply if cards else reply + " На YouTube ничего не нашлось."), cards

    # films / series / cartoons
    tkind = "tv" if kind == "series" else "movie"
    use = [cands[0]] + ([cands[1]] if len(cands) > 1 and cands[0]["confidence"] < 0.7 else [])
    multi = len(cands) > 1 and cands[0]["confidence"] < 0.7

    def look(c):
        name = _cand_name(c)
        films, found_in = [], []
        for qq in [name] + ([c["title_orig"]] if c["title_orig"] and norm(c["title_orig"]) != norm(name) else []):
            try:
                f, _, fi = apps_search(qq)
            except Exception as e:
                log("apps_search fail", qq, type(e).__name__)
                f, fi = [], []
            if f:
                films, found_in = f, fi
                break
        tm = tmdb_lookup(name, c.get("year"), tkind)
        if not tm and c["title_orig"] and c["title_orig"] != name:
            tm = tmdb_lookup(c["title_orig"], c.get("year"), tkind)
        return c, films, found_in, tm

    # Parallel lookups; collect every future with its candidate index, then order by (index, title) so the
    # merged card order never depends on which lookup finishes first.
    futs = [(i, POOL.submit(look, c)) for i, c in enumerate(use)]
    done = [(i, f.result()) for i, f in futs]
    results = [r for _, r in sorted(done, key=lambda ir: (ir[0], norm(_cand_name(ir[1][0]))))]
    cards, found_all, year0 = [], [], None
    for i, (c, films, found_in, tm) in enumerate(results):
        if i == 0 and tm and tm.get("subtitle"):
            m = re.match(r"(\d{4})", tm["subtitle"])
            year0 = int(m.group(1)) if m else None
        # Same-title films of another year (Zona lists a 1965 «Марсианин» next to The Martian 2015): drop them
        # when the TMDB year of the identified title is known and other cards remain.
        ty = None
        if tm and tm.get("subtitle"):
            m = re.match(r"(\d{4})", tm["subtitle"])
            ty = int(m.group(1)) if m else None
        ty = ty or (c.get("year") if isinstance(c.get("year"), int) else None)
        if films and ty:
            def other_year(f):
                ys = [int(y) for y in re.findall(r"(?<!\d)((?:19|20)\d\d)(?!\d)", f.get("subtitle") or "")]
                return bool(ys) and relevant(_cand_name(c), f.get("title")) and all(abs(y - ty) > 1 for y in ys)
            kept = [f for f in films if not other_year(f)]
            if kept and len(kept) < len(films):
                log("descriptive drop other-year", _cand_name(c), ty, len(films) - len(kept))
                films = kept
        if films:
            if tm and tm.get("imageUrl"):  # fill missing posters from TMDB
                for f in films:
                    if not f.get("imageUrl") and relevant(_cand_name(c), f.get("title")):
                        f["imageUrl"] = tm["imageUrl"]
            cards += films
            for x in found_in:
                if x != "SmartTube" and x not in found_all:
                    found_all.append(x)
        elif tm:
            cards.append(tm)
    uniq, seen = [], set()
    for cd in cards:
        k = (norm(cd.get("title")), cd.get("openUrl"))
        if k not in seen:
            seen.add(k)
            uniq.append(cd)
    cards = uniq[:max_cards]
    if multi:
        reply = "Возможно: %s." % ", ".join(_label(c, year0 if c is cands[0] else None) for c in cands)
        if found_all:
            reply += " Нашёл в: %s." % ", ".join(found_all)
    else:
        reply = "Похоже, это %s." % _label(cands[0], year0)
        if found_all:
            reply += " Нашёл в: %s." % ", ".join(found_all)
        elif cards:
            reply += " В приложениях не нашлось, вот карточка TMDB."
        if len(cands) > 1:
            reply += " Ещё варианты: %s." % ", ".join(_label(c) for c in cands[1:])
    if not cards:
        reply += " Ни в приложениях, ни в TMDB ничего не нашлось."
    return reply, cards


def answer(text, context=None):
    t = text.strip()
    low = t.lower()
    if not t:
        return "Не расслышал запрос.", []
    max_cards = conf()["max_cards"]
    # watchlist intents that the app failed to handle locally: never let the planner claim it changed the list
    li = list_intent(t)
    if li:
        log("list intent", li, t)
        return list_intent_answer(li, context)
    # 0. descriptive search (title forgotten): agent identifies the title, then the usual fast search
    if is_descriptive(t):
        log("descriptive route", t)
        return descriptive_search(t, max_cards)
    # 1. YouTube
    if YT_RE.search(t):
        q = clean_query(t)
        cards = youtube(q, max_cards)
        return ("Вот что нашлось на YouTube по запросу «%s»." % q if cards else "На YouTube ничего не нашлось по «%s»." % q), cards
    # 2. collections (TMDB)
    p = None
    if COLL_RE.search(low) and re.search(r"(фильм|сериал|кино|мульт|триллер|комеди|ужас|боевик|драм|фантастик|детектив)", low):
        p = heuristic_collection(t)
        complex_ = re.search(r"(похож|как в |в стиле|с актер|с актёр|режисс|экранизац|по книг|по мотивам|про )", low)
        if complex_ or not (p["genres"] or p.get("year") or p.get("date_from") or re.search(r"(лучш|популярн|новинк|топ)", low)):
            p = None
    coll_phrase = bool(COLL_RE.search(low))
    # 2b. mood / recommendations: a mood phrase («посоветуй комедию на вечер») is not a plain collection
    mood = is_mood(t) and not coll_phrase_best(low)
    if p and not mood:
        cards = tmdb_collection(kind=p["kind"], genres=p["genres"], year=p.get("year"), date_from=p.get("date_from"),
                                date_to=p.get("date_to"), quality=p["quality"], sort=p["sort"], limit=max_cards)
        return describe_collection(p, len(cards)), cards
    # 2c. app watchlist lookup «фильм <название>» / «фильм или сериал <название>», possibly misspelled
    q0 = clean_query(t)
    if split_type_prefix(q0)[1] != q0.strip() and not coll_phrase and not mood:
        r = title_lookup(q0, max_cards)
        if r is not None:
            log("title lookup route", t)
            return r
    # 2d. player-command phrases that the app did not handle locally: never search them as titles
    if player_command_phrase(t):
        log("player command route", t)
        return PLAYER_CMD_REPLY, []
    # 3. title search across apps (short phrases, «найди …»)
    q = clean_query(t)
    if not coll_phrase and not mood:
        q = split_type_prefix(q)[1]  # «фильм Матрица» searches providers for «Матрица»
    # 2e. English title: look up the Russian title in TMDB before searching the apps
    if not coll_phrase and not mood and len(q.split()) <= 6:
        ru = english_title_ru(q)
        if ru:
            q = ru
    words = q.split()
    if not coll_phrase and not mood and (FILLER_RE.match(t) or len(words) <= 4):
        films, yts, found_in = apps_search(q)
        cards = films[:max_cards]
        if len(cards) < max_cards:
            cards += yts[: max(0, min(4, max_cards - len(cards)))]
        if films:
            return "«%s» есть в приложениях: %s." % (q, ", ".join(x for x in found_in if x != "SmartTube") or ", ".join(found_in)), cards
        if not films and not cards and len(words) <= 4:
            r = title_lookup(q, max_cards)  # misspelled bare title: TMDB fuzzy resolution
            if r is not None:
                log("title lookup route", t)
                return r
        if cards:
            return "В приложениях с фильмами «%s» не нашлось, вот ролики с YouTube." % q, cards
        # fall through to the agent (maybe it is not a title)
    # 3b. mood / recommendations (rules -> TMDB discover/recommendations; agent only if rules extract nothing)
    if mood:
        log("mood route", t)
        return mood_search(t, context)
    # 4. agent planner
    plan = run_agent(t, context) if context else run_agent(t)
    kind = plan.get("kind")
    reply = plan.get("reply") or ""
    if kind == "youtube":
        return reply or "Ролики с YouTube.", youtube(plan.get("query") or q, max_cards)
    if kind == "apps":
        films, yts, found_in = apps_search(plan.get("query") or q)
        return (reply or "Нашлось в приложениях: " + ", ".join(found_in)), (films + yts[:3])[:max_cards]
    if kind == "tmdb_discover":
        cards = tmdb_collection(kind="tv" if plan.get("type") == "tv" else "movie", genres=plan.get("genres") or [],
                                year=plan.get("year"), date_from=plan.get("date_from"), date_to=plan.get("date_to"),
                                quality=plan.get("quality", True), sort=plan.get("sort") or "vote_average.desc", limit=max_cards)
        return reply or "Подборка.", cards
    if kind == "tmdb_titles":
        return reply or "Подборка.", tmdb_titles(plan.get("items") or [], max_cards)
    return reply or "Не понял запрос.", []


BEST_COLL_RE = re.compile(r"(лучш|популярн|новинк|топ|подборк|составь|собери)", re.I)


def coll_phrase_best(low):
    """Classic 'best of' collections («подборка лучших комедий») stay on the collection route."""
    return bool(BEST_COLL_RE.search(low))


def process(job_id, text):
    t0 = time.time()
    CURRENT_JOB.id = job_id
    context = JOB_CONTEXT.get(job_id)
    try:
        reply, cards = answer(text, context) if context else answer(text)
        res = {"id": job_id, "status": "done", "text": reply, "cards": cards}
    except subprocess.TimeoutExpired:
        res = {"id": job_id, "status": "done", "text": "Не успел разобрать запрос, попробуйте сказать проще.", "cards": []}
    except Exception as e:
        log("ERROR", job_id, text, traceback.format_exc().replace("\n", " | "))
        res = {"id": job_id, "status": "error", "error": "Не получилось выполнить поиск: %s" % type(e).__name__, "cards": []}
    res["ms"] = int((time.time() - t0) * 1000)
    log("done id=%s ms=%d cards=%d text=%r" % (job_id, res["ms"], len(res.get("cards", [])), text))
    with JOBS_LOCK:
        JOBS[job_id] = res
        # keep memory small
        if len(JOBS) > 200:
            for k in list(JOBS)[:50]:
                JOBS.pop(k, None)
                JOB_CONTEXT.pop(k, None)


class H(BaseHTTPRequestHandler):
    server_version = "voiceBot-bridge/1.0"

    def log_message(self, *a):
        pass

    def send(self, code, obj):
        b = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        path = self.path.split("?")[0].rstrip("/")
        if path in ("/health", ""):
            return self.send(200, {"ok": True})
        if path == "/v1/tv/status":
            try:
                ids = parse_tv_ids(self.path.split("?", 1)[1] if "?" in self.path else "")
            except ValueError:
                return self.send(400, {"error": "Некорректный список ids (числа через запятую, не больше 50)"})
            try:
                return self.send(200, tv_status(ids))
            except Exception as e:
                log("tv status error", traceback.format_exc().replace("\n", " | "))
                return self.send(500, {"error": "Не получилось получить статус: %s" % type(e).__name__})
        m = re.match(r"^/v1/messages/([^/]+)$", path)
        if not m:
            return self.send(404, {"error": "not found"})
        with JOBS_LOCK:
            job = JOBS.get(m.group(1))
        if job is None:
            return self.send(404, {"id": m.group(1), "status": "error", "error": "Неизвестное сообщение"})
        self.send(200, {k: v for k, v in job.items() if k != "ms"})

    def do_POST(self):
        if self.path.split("?")[0].rstrip("/") != "/v1/messages":
            return self.send(404, {"error": "not found"})
        try:
            n = int(self.headers.get("Content-Length") or 0)
            msg = json.loads(self.rfile.read(min(n, 65536)).decode("utf-8"))
            job_id, text = str(msg["id"]), str(msg["text"])[:500]
            if not ID_RE.match(job_id):
                raise ValueError("bad id")
        except Exception:
            return self.send(400, {"id": "invalid", "status": "error", "error": "Некорректный запрос"})
        try:
            context = normalize_context(msg.get("context")) if isinstance(msg, dict) else None
        except Exception:
            context = None  # a malformed context never fails the request
        with JOBS_LOCK:
            known = job_id in JOBS
            if not known:
                JOBS[job_id] = {"id": job_id, "status": "pending", "cards": []}
                if context:
                    JOB_CONTEXT[job_id] = context
        if not known:
            log("recv id=%s text=%r" % (job_id, text))
            POOL.submit(process, job_id, text)
        # answer inline if the fast path finishes quickly
        for _ in range(30):
            with JOBS_LOCK:
                job = JOBS[job_id]
            if job["status"] != "pending":
                break
            time.sleep(0.1)
        self.send(200, {k: v for k, v in job.items() if k != "ms"})


def main():
    c = conf()
    if len(sys.argv) > 1 and sys.argv[1] == "ask":  # CLI test: bridge.py ask "фраза"
        t0 = time.time()
        reply, cards = answer(" ".join(sys.argv[2:]))
        print(json.dumps({"text": reply, "cards": cards, "s": round(time.time() - t0, 1)}, ensure_ascii=False, indent=1))
        return
    srv = ThreadingHTTPServer(("127.0.0.1", int(c["port"])), H)
    srv.daemon_threads = True
    log("bridge listening on 127.0.0.1:%s" % c["port"])
    srv.serve_forever()


if __name__ == "__main__":
    main()
