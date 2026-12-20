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
    "use_acp": True,  # persistent background cursor-agent acp worker (falls back to one-shot cursor-agent)
    "prefetch": True,  # VOI-22: pre-fetch facts of the item on screen in the background
    # VOI-22: ACP model. Without the parameterized picker ACP ignores --model and runs the persisted
    # selection (gpt-5.3-codex reasoning=medium). With it, model + parameters can be set per session.
    "acp_model": "glm-5p3-flash",
    "acp_model_params": {},  # GLM 5.3 Flash: option is "reasoning" (default high); reasoning_effort is rejected
}
LOG = "/var/log/voicebot-bridge.log"
_V21_UNSET = object()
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
            # lang=ru: ask YouTube for Russian titles instead of auto-translated English ones
            _ydl = yt_dlp.YoutubeDL({"quiet": True, "no_warnings": True, "extract_flat": "in_playlist",
                                     "skip_download": True, "socket_timeout": 10,
                                     "extractor_args": {"youtube": {"lang": ["ru"]}}})
        ydl = _ydl
    try:
        info = ydl.extract_info("ytsearch%d:%s" % (n, query), download=False)
    except Exception as e:
        # VOI-24: YouTube may answer yt-dlp's Innertube search with HTTP 403 ("automated queries" block).
        # Fall back to the public results page, which is still served normally.
        log("youtube yt-dlp fail", type(e).__name__, repr(query), "-> html fallback")
        return youtube_html(query, n)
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



# VOI-24: HTML fallback for YouTube search
YT_UNAVAILABLE = "YouTube сейчас не отвечает на поиск, попробуйте позже."
_YT_LATEST_RE = re.compile(r"\b(?:последн\w*|свеж\w*|новейш\w*|недавн\w*|нов(?:ый|ые|ых|ое|ая|еньк\w*)|latest|newest|recent)", re.I)
_YT_INIT_RE = re.compile(r"(?:var\s+ytInitialData|window\[\"ytInitialData\"\])\s*=\s*")


class YouTubeUnavailable(Exception):
    """Both yt-dlp search and the HTML fallback failed."""


def _yt_text(o):
    if not isinstance(o, dict):
        return ""
    if o.get("simpleText"):
        return str(o["simpleText"]).strip()
    return "".join(str(r.get("text") or "") for r in o.get("runs") or []).strip()


def yt_wants_latest(query):
    """The phrase asks for the latest/new/fresh videos (checked on the query and on the original phrase)."""
    phrase = getattr(CURRENT_JOB, "text", "") or ""
    return bool(_YT_LATEST_RE.search(query or "") or _YT_LATEST_RE.search(phrase))


def _yt_initial_data(page):
    m = _YT_INIT_RE.search(page)
    if not m:
        raise ValueError("ytInitialData not found")
    data, _ = json.JSONDecoder().raw_decode(page[m.end():])
    return data


def _yt_renderers(o, out):
    if isinstance(o, dict):
        v = o.get("videoRenderer")
        if isinstance(v, dict):
            out.append(v)
        for k, val in o.items():
            if k != "videoRenderer":
                _yt_renderers(val, out)
    elif isinstance(o, list):
        for val in o:
            _yt_renderers(val, out)
    return out


def youtube_html(query, n=10, latest=None):
    """Search YouTube via https://www.youtube.com/results and return cards in the youtube() shape.
    latest=True adds the upload-date sort (sp=CAI%3D). Raises YouTubeUnavailable on failure."""
    if latest is None:
        latest = yt_wants_latest(query)
    url = "https://www.youtube.com/results?search_query=" + urllib.parse.quote_plus(query) + "&hl=ru"
    if latest:
        url += "&sp=CAI%3D"
    t0 = time.time()
    try:
        req = urllib.request.Request(url, headers={
            "User-Agent": "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36",
            "Accept-Language": "ru-RU,ru;q=0.9",
            "Cookie": "PREF=hl%3Dru; CONSENT=YES+"})
        with urllib.request.urlopen(req, timeout=12) as r:
            page = r.read().decode("utf-8", "replace")
        renderers = _yt_renderers(_yt_initial_data(page), [])
    except Exception as e:
        log("youtube html fallback fail", type(e).__name__, repr(query))
        raise YouTubeUnavailable(YT_UNAVAILABLE) from e
    cards, seen = [], set()
    for v in renderers:
        vid = str(v.get("videoId") or "")
        if not re.fullmatch(r"[A-Za-z0-9_-]{11}", vid) or vid in seen:
            continue
        seen.add(vid)
        bits = [_yt_text(v.get("ownerText")) or _yt_text(v.get("longBylineText")),
                _yt_text(v.get("lengthText")),
                _yt_text(v.get("viewCountText")) or _yt_text(v.get("shortViewCountText"))]
        cards.append({"type": "youtube", "title": _yt_text(v.get("title")) or vid,
                      "subtitle": " · ".join(b for b in bits if b) or None,
                      "imageUrl": "https://i.ytimg.com/vi/%s/hqdefault.jpg" % vid,
                      "openUrl": "https://www.youtube.com/watch?v=" + vid, "videoId": vid})
        if len(cards) >= n:
            break
    log("youtube html fallback", repr(query), "latest=%s" % bool(latest), "%d cards" % len(cards),
        "%.1fs" % (time.time() - t0))
    return cards


# ---------------------------------------------------------------- latest upload of a channel (v1.2.7)
# «Включи последний коджи подкаст на ютубе»: plain ytsearch ranks by relevance and treats «последний» as a
# keyword, so it returned an older episode. Here we detect the "latest upload" intent, resolve the channel and
# read the first entries of its /videos tab (newest first, no Shorts).
_ydl_tab = None

_L_ADJ = (r"(?:сам(?:ый|ое|ая|ые)\s+)?(?:последн(?:ий|ее|яя|ие)|свеж(?:ий|ее|ая|ие)|нов(?:ый|ое|ая|ые)|"
          r"новейш(?:ий|ее|ая)|недавн(?:ий|ее|яя))")
_L_MEDIA = (r"(?:ролик\w*|видео|выпуск\w*|эпизод\w*|сери(?:я|ю|и)|подкаст\w*|стрим\w*|эфир\w*|трансляци\w*|"
            r"интервью|обзор\w*|влог\w*)")
_LATEST_RE = re.compile(
    r"^(?:пожалуйста\s+)?(?:(?:включи|включить|запусти|запустить|поставь|поставить|открой|открыть|покажи|показать|"
    r"найди|найти)(?:\s+мне)?\s+)?(?:мне\s+)?" + _L_ADJ + r"\s+(?:(?P<media>" + _L_MEDIA + r")\s+)?"
    r"(?:(?:на\s+)?канал[аеу]?\s+|шоу\s+)?(?P<name>.+?)\s*$", re.I)
_L_TOPIC = re.compile(r"^(?:про|о|об|обо|с|со|для|по)\s|\b(?:про|где|котор\w*)\b", re.I)
_L_GENERIC = re.compile(
    r"^(?:новост\w*|фильм\w*|кино|сериал\w*|мультик\w*|мультфильм\w*|музык\w*|песн\w*|клип\w*|трек\w*|прикол\w*|"
    r"смешн\w*|юмор\w*|игр\w*|трейлер\w*|обзор\w*|рецепт\w*|выпуск\w*|ролик\w*|видео|подкаст\w*|стрим\w*|"
    r"шоу|передач\w*|блогер\w*|канал\w*)$", re.I)
_L_SIDE_CHANNEL = re.compile(r"shorts|шортс|нарезк|\bfan\b|фан\b|клипы|лучшее|moments|момент", re.I)


def latest_intent(text):
    """Channel/show name when a YouTube phrase asks for the latest upload of a channel, else None.
    Topic phrases («последние новости», «новые ролики про собак») return None."""
    t = (text or "").strip().strip(".!?")
    t = YT_RE.sub(" ", t)
    t = re.sub(r"\s+", " ", t).strip(" ,.")
    m = _LATEST_RE.match(t)
    if not m:
        return None
    name = m.group("name").strip(" ,.")
    name = re.sub(r"^(?:канал[аеу]?|шоу|подкаста|блога|блогера)\s+", "", name, flags=re.I).strip(" ,.")
    if not name or _L_TOPIC.search(name):
        return None
    words = norm(name).split()
    if all(_L_GENERIC.match(w) for w in words):
        return None
    if not m.group("media") and len(words) > 5:
        return None
    return name


def _yt_tab():
    """yt-dlp instance for channel tabs: Russian titles, only the first 10 entries (fast, no full listing)."""
    global _ydl_tab
    with _ydl_lock:
        if _ydl_tab is None:
            sys.path.insert(0, "/usr/local/bin/yt-dlp")
            import yt_dlp
            _ydl_tab = yt_dlp.YoutubeDL({"quiet": True, "no_warnings": True, "extract_flat": "in_playlist",
                                         "skip_download": True, "socket_timeout": 10, "playlistend": 10,
                                         "extractor_args": {"youtube": {"lang": ["ru"]}}})
        return _ydl_tab


def _yt_extract(ydl, url):
    # serialize calls on one YoutubeDL instance
    with _ydl_lock:
        return ydl.extract_info(url, download=False)


def find_channel(name):
    """Resolve a spoken channel/show name to (channel_id, title). YouTube channel search ranked first, boosted by
    the channels that own the top video results (robust to speech-recognition spelling like «коджи»)."""
    def chan_search():
        out = []
        try:
            url = "https://www.youtube.com/results?search_query=%s&sp=EgIQAg%%3D%%3D" % urllib.parse.quote(name)
            for i, e in enumerate((_yt_extract(_yt_tab(), url).get("entries") or [])[:6]):
                if (e.get("id") or "").startswith("UC"):
                    out.append((e["id"], e.get("title") or e.get("channel") or "", i))
        except Exception as ex:
            log("channel search fail", type(ex).__name__)
        return out

    def video_votes():
        votes = {}
        try:
            youtube(name, 1)  # make sure the shared instance exists
            info = _yt_extract(_ydl, "ytsearch12:%s" % name)
            for e in info.get("entries") or []:
                cid = e.get("channel_id")
                if cid:
                    v = votes.setdefault(cid, [0, e.get("channel") or ""])
                    v[0] += 1
        except Exception as ex:
            log("video search fail", type(ex).__name__)
        return votes

    fc = POOL.submit(chan_search)
    fv = POOL.submit(video_votes)
    cands, votes = fc.result(), fv.result()
    wants_side = bool(_L_SIDE_CHANNEL.search(name))
    best, best_s = None, 0.0
    for cid, title, i in cands:
        s = 1.0 - 0.05 * i + 0.3 * min(votes.get(cid, [0])[0], 3) / 3.0
        if _L_SIDE_CHANNEL.search(title) and not wants_side:
            s -= 0.4
        if s > best_s:
            best, best_s = (cid, title), s
    if best is None and votes:  # channel search failed: most frequent channel among video results
        cid, (n, title) = max(votes.items(), key=lambda kv: kv[1][0])
        best = (cid, title)
    return best


def channel_latest(cid, n=10, streams=False):
    """Newest uploads from the channel's /videos tab (no Shorts) or /streams tab, newest first, Russian titles.
    Returns (channel_title, cards). View counts from channel tabs are left out."""
    tab = "streams" if streams else "videos"
    try:
        info = _yt_extract(_yt_tab(), "https://www.youtube.com/channel/%s/%s" % (cid, tab))
        entries = list(info.get("entries") or [])
    except Exception as ex:
        log("channel tab fail", tab, type(ex).__name__)
        info, entries = {}, []
    ch_title = info.get("channel") or ""
    if not ch_title:
        ch_title = re.sub(r"\s+-\s+(Videos|Видео|Live|Прямые трансляции)$", "", info.get("title") or "")
    cards = []
    for e in entries:
        vid = e.get("id")
        if not vid or not re.match(r"^[A-Za-z0-9_-]{6,20}$", vid):
            continue
        dur = e.get("duration")
        if not streams and dur and int(dur) <= 60:
            continue  # belt and braces against Shorts
        if e.get("live_status") == "is_upcoming":
            continue
        bits = [ch_title]
        if dur:
            dur = int(dur)
            bits.append("%d:%02d:%02d" % (dur // 3600, dur % 3600 // 60, dur % 60) if dur >= 3600
                        else "%d:%02d" % (dur // 60, dur % 60))
        cards.append({"type": "youtube", "title": e.get("title") or vid, "subtitle": " · ".join(b for b in bits if b) or None,
                      "imageUrl": "https://i.ytimg.com/vi/%s/hqdefault.jpg" % vid,
                      "openUrl": "https://www.youtube.com/watch?v=" + vid, "videoId": vid})
        if len(cards) >= n:
            break
    return ch_title, cards


def latest_answer(name, max_cards, text=""):
    """(reply, cards) with the channel's newest uploads first, or None to fall back to the normal YouTube search."""
    try:
        ch = find_channel(name)
        if not ch:
            return None
        streams = bool(re.search(r"стрим|эфир|трансляц", text, re.I))
        title, cards = channel_latest(ch[0], max_cards, streams)
        if not cards and streams:
            streams = False
            title, cards = channel_latest(ch[0], max_cards, False)
    except Exception as ex:
        log("latest route fail", name, type(ex).__name__)
        return None
    if not cards:
        return None
    title = title or ch[1]
    log("latest route", name, "->", ch[0], title, cards[0]["videoId"])
    what = "Последняя трансляция" if streams else "Последнее видео"
    return "%s на канале «%s»: «%s»." % (what, title, cards[0]["title"]), cards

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


# ---------------------------------------------------------------- persistent cursor-agent ACP worker (VOI-19)
import atexit, queue, signal

ACP_CWD = "/root/vb-agent"
ACP_START_TIMEOUT = 60  # cold start (spawn + initialize + first session/new) budget


class AcpError(Exception):
    pass


class AcpTimeout(AcpError):
    pass


def _acp_preexec():
    # die together with bridge.py even if it is killed hard; own session so the whole group can be killed
    try:
        os.setsid()
    except OSError:
        pass
    try:
        import ctypes
        ctypes.CDLL(None, use_errno=True).prctl(1, signal.SIGTERM, 0, 0, 0)  # PR_SET_PDEATHSIG
    except Exception:
        pass


class _AcpSpawner:
    """Spawns ACP processes from one thread that lives as long as bridge.py, so PR_SET_PDEATHSIG
    (which fires when the *thread* that forked the child exits) only triggers when bridge.py itself dies."""

    def __init__(self):
        self.req = queue.Queue()
        self.thread = None
        self.tlock = threading.Lock()

    def _loop(self):
        while True:
            cmd, reply = self.req.get()
            try:
                reply.put(subprocess.Popen(cmd, cwd=ACP_CWD, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                           stderr=subprocess.PIPE, text=True, bufsize=1, preexec_fn=_acp_preexec))
            except Exception as e:
                reply.put(e)

    def popen(self, cmd):
        with self.tlock:
            if self.thread is None or not self.thread.is_alive():
                self.thread = threading.Thread(target=self._loop, name="acp-spawner", daemon=True)
                self.thread.start()
        reply = queue.Queue()
        self.req.put((cmd, reply))
        r = reply.get(timeout=30)
        if isinstance(r, Exception):
            raise r
        return r


_ACP_SPAWNER = _AcpSpawner()


def _acp_popen(cmd):
    return _ACP_SPAWNER.popen(cmd)


def _acp_config_values(result):
    out = {}
    for o in (result or {}).get("configOptions") or []:
        if isinstance(o, dict) and o.get("id"):
            out[o["id"]] = o.get("currentValue")
    return out


def _acp_model_id(result):
    result = result or {}
    cfg = _acp_config_values(result)
    models = result.get("models")
    mid = models.get("currentModelId") if isinstance(models, dict) else None
    mid = mid or cfg.get("model")
    if not mid:
        return None
    params = ["%s=%s" % (k, v) for k, v in cfg.items() if k not in ("model", "mode")]
    if params and "[" not in str(mid):
        return "%s[%s]" % (mid, ",".join(params))
    return mid


class AcpWorker:
    """One long-lived 'cursor-agent --model <model> acp' process speaking line-delimited JSON-RPC 2.0.
    Every ask() uses a fresh session (no context leaks between voice commands); the next session is
    pre-created in the background right after each answer, so session/new costs ~0 s."""

    def __init__(self):
        self.lock = threading.RLock()
        self.proc = None
        self.q = None
        self.model = None
        self.initialized = False
        self.ready_session_id = None
        self.current_model_id = None
        self.next_id = 0
        self.closed = False
        self.bg_running = False
        self.failures = 0
        self.retry_after = 0.0
        self.model_cfg_failed = None  # (model, params) that ACP rejected; don't retry every session

    # ---- process management
    def alive(self):
        return self.proc is not None and self.proc.poll() is None

    def _spawn_locked(self, model):
        os.makedirs(ACP_CWD, exist_ok=True)
        t0 = time.time()
        p = _acp_popen(["cursor-agent", "--model", model, "acp"])
        q = queue.Queue()

        def reader(stdout=p.stdout, q=q):
            try:
                for line in stdout:
                    q.put(line)
            except Exception:
                pass
            q.put(None)

        def ereader(stderr=p.stderr):
            try:
                for line in stderr:
                    line = line.strip()
                    if line:
                        log("acp stderr:", line[:300])
            except Exception:
                pass

        threading.Thread(target=reader, name="acp-reader", daemon=True).start()
        threading.Thread(target=ereader, name="acp-stderr", daemon=True).start()
        self.proc, self.q, self.model = p, q, model
        self.initialized = False
        self.ready_session_id = None
        self.next_id = 0
        log("acp spawned pid=%d model=%s" % (p.pid, model))
        return t0

    def kill(self, reason=""):
        p = self.proc
        self.proc = None
        self.q = None
        self.initialized = False
        self.ready_session_id = None
        if p is None:
            return
        try:
            p.stdin.close()
        except Exception:
            pass
        try:
            pgid = os.getpgid(p.pid)
        except Exception:
            pgid = None
        for sig, wait_s in ((signal.SIGTERM, 3), (signal.SIGKILL, 3)):
            if p.poll() is not None and not self._group_alive(pgid):
                break
            try:
                if pgid and pgid != os.getpgid(0):
                    os.killpg(pgid, sig)
                else:
                    p.send_signal(sig)
            except Exception:
                pass
            try:
                p.wait(timeout=wait_s)
            except Exception:
                pass
        try:
            p.wait(timeout=1)
        except Exception:
            pass
        for s in (p.stdout, p.stderr):
            try:
                s.close()
            except Exception:
                pass
        log("acp stopped pid=%d rc=%s %s" % (p.pid, p.returncode, reason))

    @staticmethod
    def _group_alive(pgid):
        if not pgid:
            return False
        try:
            os.killpg(pgid, 0)
            return True
        except Exception:
            return False

    # ---- JSON-RPC
    def _write(self, msg):
        if self.proc is None or self.proc.stdin is None:
            raise AcpError("acp not running")
        try:
            self.proc.stdin.write(json.dumps(msg, ensure_ascii=False) + "\n")
            self.proc.stdin.flush()
        except (BrokenPipeError, OSError, ValueError) as e:
            raise AcpError("acp write failed: %s" % type(e).__name__)

    def _handle_server_request(self, m):
        meth = m.get("method")
        if meth == "session/request_permission":
            opts = (m.get("params") or {}).get("options") or []
            pick = next((o for o in opts if "reject" in str(o.get("kind", ""))), None)
            outcome = {"outcome": "selected", "optionId": pick["optionId"]} if pick else {"outcome": "cancelled"}
            log("acp rejected permission request")
            self._write({"jsonrpc": "2.0", "id": m["id"], "result": {"outcome": outcome}})
        else:
            log("acp unsupported server request", meth)
            self._write({"jsonrpc": "2.0", "id": m["id"], "error": {"code": -32601, "message": "not supported"}})

    def _rpc_locked(self, method, params, deadline, sid=None):
        """Send a request and wait for its response until deadline. Returns (result, collected_text)."""
        self.next_id += 1
        rid = self.next_id
        self._write({"jsonrpc": "2.0", "id": rid, "method": method, "params": params})
        text = []
        q = self.q
        while True:
            remaining = deadline - time.time()
            if remaining <= 0:
                raise AcpTimeout("%s timed out" % method)
            try:
                line = q.get(timeout=remaining)
            except queue.Empty:
                raise AcpTimeout("%s timed out" % method)
            if line is None:
                raise AcpError("acp exited during %s" % method)
            line = line.strip()
            if not line:
                continue
            try:
                m = json.loads(line)
            except ValueError:
                continue
            if not isinstance(m, dict):
                continue
            if "method" in m and "id" in m:
                self._handle_server_request(m)
                continue
            if m.get("method") == "session/update":
                prm = m.get("params") or {}
                if sid is not None and prm.get("sessionId") not in (None, sid):
                    continue
                u = prm.get("update") or {}
                if u.get("sessionUpdate") == "agent_message_chunk":
                    content = u.get("content") or {}
                    if isinstance(content, dict) and content.get("type", "text") == "text":
                        text.append(content.get("text") or "")
                continue
            if "method" in m:
                continue  # other notifications
            if m.get("id") == rid:
                if "error" in m:
                    raise AcpError("%s error: %s" % (method, json.dumps(m["error"], ensure_ascii=False)[:200]))
                return m.get("result"), "".join(text)
            # stale response to an earlier request: ignore

    def _new_session_locked(self, deadline):
        res, _ = self._rpc_locked("session/new", {"cwd": ACP_CWD, "mcpServers": []}, deadline)
        sid = (res or {}).get("sessionId")
        if not sid:
            raise AcpError("session/new returned no sessionId")
        res = self._apply_model_locked(sid, res, deadline)
        mid = _acp_model_id(res)
        if mid:
            self.current_model_id = mid
        return sid

    def _apply_model_locked(self, sid, res, deadline):
        """VOI-22: set the configured model and its parameters (reasoning/effort/thinking/fast) on a new session.
        Returns the latest session/config result. Never raises: on failure the session keeps its model."""
        c = conf()
        want = c.get("acp_model")
        params = c.get("acp_model_params") or {}
        if not want or not isinstance(params, dict):
            return res
        sig = (want, json.dumps(params, sort_keys=True))
        if self.model_cfg_failed == sig:
            return res
        try:
            cur = _acp_config_values(res)
            if cur.get("model") != want:
                r, _ = self._rpc_locked("session/set_config_option",
                                        {"sessionId": sid, "configId": "model", "value": want}, deadline)
                res = r or res
                cur = _acp_config_values(res)
            for k, v in params.items():
                v = str(v).lower() if isinstance(v, bool) else str(v)
                if k in cur and str(cur.get(k)) == v:
                    continue
                r, _ = self._rpc_locked("session/set_config_option",
                                        {"sessionId": sid, "configId": k, "value": v}, deadline)
                res = r or res
            cur = _acp_config_values(res)
            bad = {k: cur.get(k) for k, v in params.items()
                   if k in cur and str(cur.get(k)) != (str(v).lower() if isinstance(v, bool) else str(v))}
            if cur.get("model") != want or bad:
                log("acp model config mismatch: want %s %s got %s" % (want, params, cur))
        except AcpTimeout:
            raise
        except Exception as e:
            self.model_cfg_failed = sig
            log("acp model config failed (%s: %s); keeping session model" % (type(e).__name__, str(e)[:200]))
        return res

    def _ensure_ready_locked(self, deadline):
        model = conf()["model"]
        if self.alive() and self.model != model:
            self.kill("model changed")
        if not self.alive():
            if self.proc is not None:
                self.kill("dead")
            t0 = self._spawn_locked(model)
            start_deadline = min(deadline, t0 + ACP_START_TIMEOUT)
            self._rpc_locked("initialize", {"protocolVersion": 1,
                                            "clientCapabilities": {"_meta": {"parameterizedModelPicker": True}},
                                            "clientInfo": {"name": "voicebot-bridge", "version": "1"}},
                            start_deadline)
            self.initialized = True
            self.ready_session_id = self._new_session_locked(start_deadline)
            log("acp ready in %.1fs pid=%d currentModelId=%s" % (time.time() - t0, self.proc.pid, self.current_model_id))
        elif not self.initialized:
            raise AcpError("acp not initialized")

    # ---- public API
    def ask(self, prompt, timeout):
        """Returns the answer text, or None if ACP is unavailable (caller falls back to one-shot).
        Raises subprocess.TimeoutExpired if the answer did not arrive within timeout."""
        if self.closed:
            return None
        timeout = float(timeout)
        t_start = time.time()
        deadline = t_start + timeout
        if not self.lock.acquire(timeout=timeout):
            log("acp busy for %.1fs, fallback to one-shot" % timeout)
            return None
        try:
            if self.closed:
                return None
            try:
                self._ensure_ready_locked(deadline)
                sid = self.ready_session_id
                self.ready_session_id = None
                if not sid:
                    sid = self._new_session_locked(deadline)
                t0 = time.time()
                res, text = self._rpc_locked("session/prompt",
                                             {"sessionId": sid, "prompt": [{"type": "text", "text": prompt}]},
                                             deadline, sid=sid)
                out = text.strip()
                stop = (res or {}).get("stopReason") if isinstance(res, dict) else None
                log("acp %.1fs model=%s stop=%s out=%s" % (time.time() - t0, self.current_model_id, stop,
                                                         out[:300].replace("\n", " ")))
                if not out:
                    raise AcpError("empty answer (stop=%s)" % stop)
                self.failures = 0
                self._schedule_bg_locked(prewarm=True)
                return out
            except AcpTimeout as e:
                log("acp timeout after %.1fs: %s; fallback" % (time.time() - t_start, e))
                self.kill("timeout")
                self._schedule_bg_locked(prewarm=False)
                raise subprocess.TimeoutExpired("cursor-agent acp", timeout)
            except Exception as e:
                self.failures += 1
                log("acp failed (%s: %s), fallback to one-shot" % (type(e).__name__, str(e)[:200]))
                self.kill("error")
                self._schedule_bg_locked(prewarm=False)
                return None
        finally:
            self.lock.release()

    def _schedule_bg_locked(self, prewarm):
        if self.closed or self.bg_running:
            return
        self.bg_running = True
        threading.Thread(target=self._background, args=(prewarm,), name="acp-bg", daemon=True).start()

    def _background(self, prewarm):
        retry = False
        try:
            if not prewarm and self.failures > 1:
                time.sleep(min(60, 2 ** min(self.failures, 6)))  # back off after repeated failures
            with self.lock:
                if self.closed:
                    return
                try:
                    self._ensure_ready_locked(time.time() + ACP_START_TIMEOUT)
                    if not self.ready_session_id:
                        t0 = time.time()
                        self.ready_session_id = self._new_session_locked(t0 + ACP_START_TIMEOUT)
                        log("acp prewarmed next session in %.1fs" % (time.time() - t0))
                    self.failures = 0
                except Exception as e:
                    self.failures += 1
                    log("acp background %s failed: %s: %s" % ("prewarm" if prewarm else "respawn",
                                                            type(e).__name__, str(e)[:200]))
                    self.kill("background failure")
                    retry = not prewarm and self.failures <= 8
        finally:
            with self.lock:
                if retry and not self.closed:
                    threading.Thread(target=self._background, args=(False,), name="acp-bg", daemon=True).start()
                else:
                    self.bg_running = False

    def start_background(self):
        with self.lock:
            self._schedule_bg_locked(prewarm=True)

    def shutdown(self):
        self.closed = True
        got = self.lock.acquire(timeout=2)
        try:
            self.kill("shutdown")
        finally:
            if got:
                self.lock.release()


ACP = AcpWorker()


def _acp_on_signal(signum, frame):
    try:
        ACP.shutdown()
    finally:
        os._exit(0)


def acp_agent(prompt, timeout):
    """Ask the persistent ACP worker; fall back to the classic one-shot cursor-agent run if it is unavailable.
    Returns stripped stdout-equivalent text."""
    c = conf()
    if c.get("use_acp", True):
        out = ACP.ask(prompt, timeout)
        if out is not None:
            return out
        if ACP.closed:
            raise RuntimeError("bridge is shutting down")
    os.makedirs(ACP_CWD, exist_ok=True)
    t0 = time.time()
    p = subprocess.run(["cursor-agent", "-p", prompt, "--model", c["model"], "--output-format", "text", "--trust"],
                       cwd=ACP_CWD, capture_output=True, text=True, timeout=timeout)
    out = p.stdout.strip()
    log("agent %.1fs rc=%s out=%s" % (time.time() - t0, p.returncode, out[:300].replace("\n", " ")))
    return out




# ---------------------------------------------------------------- VOI-26: unified watch history across all TV apps
_APPS_HIST_CACHE = {"ts": 0.0, "data": None}
_APPS_HIST_TTL = 12.0
_TMDB_TITLE_CACHE = {}  # (media_type, tmdb_id) -> (title, year)

_HISTORY_RESUME_RE = re.compile(
    r"(?:"
    r"\b(?:продолж(?:и|ить|ай|им|ать)|досмотр(?:и|еть|им)|вернись\s+к)\b.*"
    r"\b(?:фильм\w*|кино\w*|сериал\w*|мульт\w*|ролик\w*|видео|ютуб\w*|ютьюб\w*|youtube|смарттьюб\w*|smarttube|зон\w*|zona|резк\w*|hdrezka|нам\w*|num|син\w*|seena|ламп\w*|lampa|последн\w*)\b"
    r"|\b(?:продолж(?:и|ить|ай)|досмотр(?:и|еть))\s+(?!смотреть$)(?!просмотр$)[а-яёa-z0-9]{3,}"
    r"|\b(?:истори\w*\s+просмотр\w*|что\s+(?:я|мы)\s+(?:недавно\s+)?смотрел\w*|какой\s+последн\w*\s+(?:фильм|сериал|ролик|видео|кино)|какое\s+последн\w*\s+(?:видео|кино)|что\s+(?:я|мы)\s+не\s+досмотрел\w*|недосмотрен\w*)"
    r")",
    re.I,
)


def is_history_or_resume_query(text):
    t = _dnorm(text)
    if not t:
        return False
    return bool(_HISTORY_RESUME_RE.search(t))


def _fmt_pos(ms):
    try:
        ms = int(ms)
    except (TypeError, ValueError):
        return ""
    if ms <= 0:
        return ""
    s = ms // 1000
    h, rem = divmod(s, 3600)
    m, sec = divmod(rem, 60)
    return ("%d:%02d:%02d" % (h, m, sec)) if h else ("%d:%02d" % (m, sec))


def _tmdb_title_cached(media_type, tmdb_id):
    key = (media_type, int(tmdb_id))
    if key in _TMDB_TITLE_CACHE:
        return _TMDB_TITLE_CACHE[key]
    try:
        mt = "tv" if media_type == "tv" else "movie"
        d = tmdb_get("/%s/%d" % (mt, int(tmdb_id)), {"language": "ru-RU"})
        if isinstance(d, dict):
            title = (d.get("title") or d.get("name") or d.get("original_title") or d.get("original_name") or "").strip()
            rd = str(d.get("release_date") or d.get("first_air_date") or "")
            yr = rd[:4] if len(rd) >= 4 else ""
            if title:
                _TMDB_TITLE_CACHE[key] = (title, yr)
                return title, yr
    except Exception:
        pass
    _TMDB_TITLE_CACHE[key] = ("", "")
    return "", ""


def get_apps_history(force=False):
    now = time.time()
    if not force and _APPS_HIST_CACHE["data"] is not None and (now - _APPS_HIST_CACHE["ts"]) < _APPS_HIST_TTL:
        return _APPS_HIST_CACHE["data"]
    url = conf()["search_url"].rstrip("/") + "/history/apps"
    try:
        req = urllib.request.Request(url, headers={"Accept": "application/json"})
        with urllib.request.urlopen(req, timeout=3.5) as resp:
            data = json.loads(resp.read().decode("utf-8", "replace"))
    except Exception as e:
        log("history/apps fail", type(e).__name__)
        return _APPS_HIST_CACHE["data"] or {"ok": False, "active_smarttube_account": None, "youtube": [], "films": []}
    if not isinstance(data, dict):
        return {"ok": False, "active_smarttube_account": None, "youtube": [], "films": []}
    # Resolve missing titles for NUM / Seena items via cached TMDB lookup (bounded time/count)
    lookups = 0
    t_start = time.time()
    for f in data.get("films") or []:
        if not isinstance(f, dict):
            continue
        if not (f.get("title") or "").strip() and f.get("tmdb_id") and lookups < 8 and (time.time() - t_start) < 2.0:
            mt = f.get("media_type") or "movie"
            t_ru, yr = _tmdb_title_cached(mt, f["tmdb_id"])
            lookups += 1
            if t_ru:
                f["title"] = t_ru + (" (%s)" % yr if yr and yr not in t_ru else "")
                if yr and not f.get("year"):
                    f["year"] = yr
    _APPS_HIST_CACHE["ts"] = now
    _APPS_HIST_CACHE["data"] = data
    return data


def _zona_intent_url(zona_id):
    return (
        "intent://mobi.zona/movie/%s#Intent;scheme=https;action=android.intent.action.VIEW;"
        "package=mobi.zona;component=mobi.zona/ru.zona.app.android.MainActivity;end" % zona_id
    )


def _history_index(hist):
    """Build deterministic id->item map (yt0.., f0..) and compact prompt text for run_agent."""
    idx = {}
    yt_lines = []
    for i, it in enumerate((hist.get("youtube") or [])[:12]):
        if not isinstance(it, dict) or not it.get("title"):
            continue
        k = "yt%d" % i
        idx[k] = it
        pos = _fmt_pos(it.get("position_ms"))
        pct = it.get("percent")
        meta = []
        if pos:
            meta.append(pos)
        if isinstance(pct, (int, float)) and pct >= 0:
            meta.append("%d%%" % int(round(pct)))
        yt_lines.append("%s: %s%s" % (k, it["title"], (" (%s)" % ", ".join(meta)) if meta else ""))

    film_lines = []
    seen_titles = set()
    f_num = 0
    for it in (hist.get("films") or []):
        if not isinstance(it, dict):
            continue
        title = (it.get("title") or "").strip()
        if not title or title.startswith("HDRezka #"):
            continue
        nt = norm(title)
        app = it.get("app") or ""
        if (nt, app) in seen_titles:
            continue
        seen_titles.add((nt, app))
        k = "f%d" % f_num
        f_num += 1
        idx[k] = it
        pos = _fmt_pos(it.get("position_ms"))
        ep = it.get("episode") or ""
        meta = [x for x in (app, ep, pos) if x]
        film_lines.append("%s: %s [%s]" % (k, title, " · ".join(meta)))
        if f_num >= 16:
            break

    acct = hist.get("active_smarttube_account") or "неизвестен"
    parts = [" watch_history (активный аккаунт SmartTube: %s):" % acct]
    parts.append(" films(новые сверху): " + ("; ".join(film_lines) if film_lines else "пусто") + ".")
    parts.append(" youtube(новые сверху): " + ("; ".join(yt_lines) if yt_lines else "пусто") + ".")
    return idx, "".join(parts)


def _history_item_to_card(it, num_by_title=None):
    kind = it.get("kind")
    if kind == "youtube":
        vid = str(it.get("video_id") or "").strip()
        if not vid:
            return None
        pos = _fmt_pos(it.get("position_ms"))
        return {
            "type": "youtube",
            "title": it.get("title") or vid,
            "subtitle": "SmartTube" + (" · " + pos if pos else ""),
            "imageUrl": "https://i.ytimg.com/vi/%s/hqdefault.jpg" % vid,
            "openUrl": "https://www.youtube.com/watch?v=" + vid,
            "videoId": vid,
            "sourcePackage": "org.smarttube.stable",
        }
    pkg = it.get("package") or ""
    app = it.get("app") or ""
    title = (it.get("title") or "").strip()
    if not title:
        return None
    pos = _fmt_pos(it.get("position_ms"))
    ep = it.get("episode") or ""
    sub = " · ".join(x for x in (app, ep, pos) if x)
    open_url = it.get("open_url")
    img = None
    if pkg == "mobi.zona":
        zid = str(it.get("id") or "").strip()
        if not zid and open_url and "/movie/" in open_url:
            zid = open_url.rstrip("/").rsplit("/", 1)[-1]
        if zid.isdigit():
            open_url = _zona_intent_url(zid)
            prefix = zid[:-3] if len(zid) > 3 else "0"
            img = "https://imgr1.imgzona.video/images/film_240/%s/%s.jpg" % (prefix, zid)
    if not open_url and num_by_title:
        m = num_by_title.get(norm(re.sub(r"\s*\(\d{4}\)\s*$", "", title)))
        if m and m.get("open_url"):
            open_url = m["open_url"]
    card = {
        "type": "film",
        "title": title,
        "subtitle": sub,
        "openUrl": open_url or "",
        "sourcePackage": pkg or None,
    }
    if img:
        card["imageUrl"] = img
    return card


def build_resume_answer(plan, hist, idx, max_cards):
    media = str(plan.get("media") or "all").strip().lower()
    if media in ("movie", "movies", "tv", "series", "films", "кино", "фильм", "сериал"):
        media = "film"
    elif media in ("yt", "video", "videos", "smarttube", "ютуб", "ролик"):
        media = "youtube"
    app_filter = norm(str(plan.get("app") or ""))
    title_filter = norm(str(plan.get("title") or plan.get("query") or ""))
    latest_only = bool(plan.get("latest_only"))
    want_ids = plan.get("ids") if isinstance(plan.get("ids"), list) else []

    # Map NUM/Seena playable urls by normalized title for GTVBox items that lack open_url
    num_by_title = {}
    for f in (hist.get("films") or []):
        if isinstance(f, dict) and f.get("open_url") and f.get("title"):
            k = norm(re.sub(r"\s*\(\d{4}\)\s*$", "", f["title"]))
            if k and k not in num_by_title:
                num_by_title[k] = f

    chosen = []
    seen_keys = set()

    def _accept(it):
        if media == "film" and it.get("kind") != "film":
            return False
        if media == "youtube" and it.get("kind") != "youtube":
            return False
        if app_filter and app_filter not in norm(str(it.get("app") or "")) and app_filter not in norm(str(it.get("package") or "")):
            return False
        if title_filter and title_filter not in norm(str(it.get("title") or "")):
            return False
        return True

    for raw_id in want_ids:
        it = idx.get(str(raw_id).strip())
        if it and _accept(it):
            ck = (it.get("kind"), it.get("video_id") or it.get("id") or it.get("tmdb_id") or norm(it.get("title") or ""))
            if ck not in seen_keys:
                seen_keys.add(ck)
                chosen.append(it)

    if not chosen:
        pool = []
        if media in ("film", "all"):
            pool += [it for k, it in idx.items() if k.startswith("f")]
        if media in ("youtube", "all"):
            pool += [it for k, it in idx.items() if k.startswith("yt")]
        for it in pool:
            if _accept(it):
                ck = (it.get("kind"), it.get("video_id") or it.get("id") or it.get("tmdb_id") or norm(it.get("title") or ""))
                if ck not in seen_keys:
                    seen_keys.add(ck)
                    chosen.append(it)

    if latest_only and chosen:
        chosen = chosen[:1]

    cards = []
    for it in chosen:
        c = _history_item_to_card(it, num_by_title)
        if c and c.get("openUrl"):
            cards.append(c)
        if len(cards) >= max_cards:
            break

    reply = (plan.get("reply") or "").strip()
    if not cards:
        if media == "film":
            return reply or "Не нашёл фильмов в истории просмотров, которые можно продолжить.", []
        if media == "youtube":
            return reply or "В истории активного аккаунта SmartTube нет роликов для продолжения.", []
        return reply or "В истории просмотров пока нечего продолжать.", []
    if not reply:
        if media == "film":
            reply = "Продолжить фильмы:"
        elif media == "youtube":
            reply = "Продолжить на YouTube:"
        else:
            reply = "Продолжить просмотр:"
    return reply, cards


AGENT_PROMPT = """Ты маршрутизатор голосового ассистента ТВ-приставки (voiceBot). Сегодня {today}. Пользователь сказал: «{text}».
Фраза получена через распознавание русской речи (STT) и может содержать фонетические ошибки и опечатки: «а чем» = «о чём», «пра что» = «про что», «кинцо» = «кино», «ив бокс» = «тв бокс», «куджи» = «Kuji», «ютуб/ютьюб» = YouTube и т.п. Пойми настоящее намерение и исправь очевидные ошибки STT в поисковых запросах и названиях.
Ничего не выполняй и не используй инструменты. Ответь ОДНОЙ строкой строгого JSON без markdown, один из вариантов:
{{"action":"about_current","question":"<вопрос пользователя о том, что сейчас на экране>"}}  (вопрос про текущий ролик/фильм/сериал: о чём он, стоит ли смотреть, в чём сюжет, кто играет, какой год/рейтинг и т.п.; только если что-то воспроизводится или на паузе)
{{"action":"control","command":"play|pause|stop|next|previous|vol_up|vol_down|mute|unmute|seek_forward|seek_back|seek_start","seconds":<для перемотки, иначе опусти>,"steps":<для громкости, иначе опусти>}}  (управление плеером/звуком: продолжить, пауза, тише/громче, перемотка, следующая серия и т.п.)
{{"kind":"youtube","query":"<поисковый запрос для YouTube>","reply":"<коротко по-русски>"}}
{{"kind":"apps","query":"<точное название фильма/сериала>","reply":"..."}}
{{"kind":"tmdb_discover","type":"movie|tv","genres":[<id жанров TMDB>],"year":<год или null>,"date_from":"YYYY-MM-DD|null","date_to":"YYYY-MM-DD|null","sort":"vote_average.desc|popularity.desc","quality":true,"reply":"..."}}
{{"kind":"tmdb_titles","items":[{{"title":"<название>","year":<год>,"type":"movie|tv"}}],"reply":"..."}}  (до 12 реальных тайтлов, для запросов вида «похожие на…», «с актёром…», «экранизации…»)
{{"action":"resume","media":"film|youtube|all","app":null,"title":null,"latest_only":false,"ids":["f0","f1"],"reply":"<коротко по-русски>"}}  (продолжить/досмотреть фильм, сериал или ролик на YouTube из watch_history; строго фильтруй media: "film" только для фильмов/сериалов из кинозалов, "youtube" только для роликов SmartTube, "all" если не уточнили)
{{"kind":"answer","reply":"<короткий ответ по-русски>"}}
Если сейчас что-то воспроизводится или стоит на паузе, вопросы и просьбы без явного названия, относящиеся к просмотру («а это вообще стоит смотреть», «в чём тут вообще замес», «пра что кинцо», «давай посмотрим дальше», «можешь чуток убавить звук»), — это about_current или control, а НЕ поиск. Поиск (youtube/apps) выбирай только если пользователь явно хочет найти или включить что-то другое.
Список «что посмотреть» (вишлист) хранится только в приложении, ты не можешь его менять. Никогда не пиши, что добавил, добавляешь, убрал или удалил что-то в списке/вишлисте. Если спрашивают, что в списке, используй context.watchlist из запроса.{ctx}
Если в context есть now_playing, это то, что сейчас открыто/играет на экране: вопросы вроде «кто ведущий?», «какого года этот фильм?», «найди похожее на этот фильм» относятся к нему. Если просят похожее на текущее, используй kind tmdb_titles или youtube с названием из now_playing.
У тебя ЕСТЬ доступ к реальной истории просмотров пользователя на ТВ-приставке в блоке watch_history (активный аккаунт SmartTube + все установленные кинозалы: Zona, Vimu/GTVBox, NUM, Seena, HDRezka, LazyMedia Deluxe, Lampa). НИКОГДА не говори «У меня нет доступа к истории просмотров».
На вопросы «какой последний фильм/ролик я смотрел», «что я смотрел недавно/вчера» отвечай точно по watch_history (kind: "answer"), строго различая films и youtube.
На команды «продолжить фильм», «продолжить видео на ютуб», «продолжи ролик», «досмотри <название>» возвращай action: "resume" со строгим media и списком ids из watch_history (например ["f0","f1"] для фильмов или ["yt0","yt1"] для YouTube)."""


def run_agent(text, context=None, np_=_V21_UNSET):
    c = conf()
    items = (context or {}).get("watchlist") if isinstance(context, dict) else None
    if items is None:
        ctx_line = ""
    else:
        titles = [str(it.get("title")).strip() for it in items if isinstance(it, dict) and it.get("title")]
        ctx_line = " context.watchlist: %s." % ("; ".join(titles) if titles else "пусто")
    hist = None
    idx = {}
    try:
        hist = get_apps_history()
        idx, hist_line = _history_index(hist)
        ctx_line += hist_line
    except Exception as e:
        log("history ctx fail", type(e).__name__)
    try:
        if np_ is _V21_UNSET:
            np_ = get_now_playing()
        ctx_line += now_playing_line(np_)
        if not np_:
            ctx_line += " now_playing: ничего не воспроизводится."
    except Exception as e:
        log("now playing ctx fail", type(e).__name__)
    prompt = AGENT_PROMPT.format(today=datetime.date.today().isoformat(), text=text.replace("»", "").replace("«", ""),
                                 ctx=ctx_line)
    out = acp_agent(prompt, c["agent_timeout"])
    m = re.search(r"\{.*\}", out, re.S)
    if not m:
        raise ValueError("agent returned no JSON")
    plan = json.loads(m.group(0))
    if isinstance(plan, dict) and hist is not None:
        plan["_hist"] = hist
        plan["_idx"] = idx
    return plan



# ---------------------------------------------------------------- descriptive search ("не помню название")
DESC_TIMEOUT = 30  # seconds for the identification call to cursor-agent
PROGRESS_TEXT = "Вспоминаю название…"
REQ_NP = threading.local()  # VOI-21: per-request now-playing snapshot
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
    return acp_agent(prompt, timeout)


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



# ---------------------------------------------------------------- now playing ("о чём этот ролик?")  VOI-20
# VbSearch knows the active media session (GET /control?action=status). Questions about the video on screen are
# answered from real facts: YouTube description/chapters/subtitles via yt-dlp, films/series via TMDB (+credits).
import html as _html

NP_TIMEOUT = 1.5
NP_NOTHING = "Сейчас ничего не воспроизводится — включите ролик или фильм, и я расскажу, о чём он."
NP_PROGRESS = "Смотрю информацию о «%s»…"
NP_YT_PKGS = ("youtube", "smarttube", "liskovsoft", "vanced", "newpipe", "freetube")
NP_SUB_TIMEOUT = 4
NP_SUB_CAP = 3200
NP_DESC_CAP = 1500
NP_AGENT_TIMEOUT = 30


def _np_mmss(ms):
    try:
        ms = int(ms)
    except (TypeError, ValueError):
        return "?"
    if ms < 0:
        return "?"
    s = ms // 1000
    if s >= 3600:
        return "%d:%02d:%02d" % (s // 3600, s % 3600 // 60, s % 60)
    return "%d:%02d" % (s // 60, s % 60)


def get_now_playing(timeout=NP_TIMEOUT):
    """Active media on screen: {state, package, title, artist, position_ms, duration_ms}, or None. Never raises."""
    try:
        d = http_json(conf()["search_url"] + "/control?action=status", timeout=timeout)
    except Exception as e:
        log("now playing status fail", type(e).__name__)
        return None
    if not isinstance(d, dict):
        return None
    state = str(d.get("state") or "none").lower()
    title = str(d.get("title") or "").strip()
    vid = str(d.get("video_id") or "").strip()
    if not re.fullmatch(r"[A-Za-z0-9_-]{11}", vid):
        vid = ""
    package = str(d.get("package") or "").strip()
    if state in ("playing", "paused") and package and not (title or vid):
        # VOI-24: a player is active but did not report its title; keep that fact for about_current_media
        return {"state": state, "package": package, "title": "", "video_id": "", "artist": "",
                "position_ms": d.get("position_ms", -1), "duration_ms": d.get("duration_ms", -1),
                "untitled": True}
    if state in ("none", "") or not (title or vid):
        return None
    artist = str(d.get("artist") or d.get("author") or d.get("channel") or "").strip()
    if not re.search(r"[^\W\d_]", artist):
        artist = ""  # numeric junk (e.g. SmartTube history field "0")
    return {"state": state, "package": str(d.get("package") or ""), "title": title, "video_id": vid,
            "artist": artist, "position_ms": d.get("position_ms", -1),
            "duration_ms": d.get("duration_ms", -1)}


_NP_BOGUS = re.compile(r"^(?:ok|okay|null|none|unknown|video|untitled|без названия|playing|media)$", re.I)


def np_bogus_title(title):
    """Placeholder/bogus media-session titles such as SmartTube's «OK», or 1–2 char generic tokens."""
    t = (title or "").strip()
    if not t:
        return True
    if _NP_BOGUS.match(t):
        return True
    return len(re.sub(r"\W+", "", t)) <= 2


def now_playing_line(np_):
    if not np_:
        return ""
    if np_untitled_active(np_):
        return " now_playing: в приложении %s что-то %s, но название неизвестно." % (
            np_app_label(np_.get("package")), "на паузе" if np_.get("state") == "paused" else "воспроизводится")
    bits = []
    if np_.get("artist"):
        bits.append("канал/автор: \"%s\"" % np_["artist"])
    if np_.get("package"):
        bits.append("приложение: %s" % np_["package"])
    bits.append("позиция: %s/%s" % (_np_mmss(np_.get("position_ms")), _np_mmss(np_.get("duration_ms"))))
    if np_.get("state") == "paused":
        bits.append("на паузе")
    return " now_playing: \"%s\" (%s)." % (np_["title"].replace('"', "'"), ", ".join(bits))


_NP_MEDIA = (r"(?:ролик\w*|видео|выпуск\w*|подкаст\w*|фильм\w*|кино|киношк\w*|сериал\w*|мультик\w*|мультфильм\w*|"
             r"мульт|аниме|сери[яию]|серии|эпизод\w*|канал\w*|клип\w*|передач\w*|стрим\w*|шоу|интервью)")
_NP_DEM = r"(?:этот|эта|это|эту|этого|этой|этом|данн\w*|текущ\w*)"
_NP_PRE = r"^(?:(?:а|ну|и|слушай|так|пожалуйста|бот|эй)\s+)*"
_NP_ABOUT_RE = re.compile(
    _NP_PRE + r"(?:(?:кратко|вкратце|коротко|в двух словах)\s+)?(?:(?:о|а)\s+чем|про что)\s+(?:\S+\s+){0,2}?" + _NP_DEM +
    r"(?:\s+" + _NP_MEDIA + r")?\b")
_NP_ABOUT2_RE = re.compile(r"\b" + _NP_DEM + r"\s+" + _NP_MEDIA + r"\s+(?:(?:о|а)\s+чем|про что)\b")
_NP_WHATIS_RE = re.compile(_NP_PRE + r"что (?:это|же это) за\s+" + _NP_MEDIA + r"\b")
_NP_WHO_RE = re.compile(
    r"\bкто\s+(?:тут|здесь)\s+(?:игра\w*|снима\w*|ведущ\w*|гост\w*|режиссер\w*|"
    r"актер\w*|актрис\w*|говор\w*|поет|выступа\w*|участ\w*|автор\w*)\b"
    r"|\bкто\s+(?:играет|играют|снимается|снимаются|режиссер|ведущий|ведущая)\s+(?:тут|здесь)\b")
_NP_RETELL_RE = re.compile(
    r"\b(?:перескажи|пересказ\w*|кратк\w* пересказ|вкратце|кратко|коротко)\b.{0,30}?\b" + _NP_DEM + r"\s+" + _NP_MEDIA + r"\b")
_NP_TELL_RE = re.compile(
    r"\b(?:расскажи|расскажите|опиши|опишите|поведай)\b\s+(?:\S+\s+){0,1}?(?:про|о|об)\s+" + _NP_DEM + r"\s+" + _NP_MEDIA + r"\b")
_NP_NOW_RE = re.compile(
    r"\bчто (?:сейчас |тут |здесь )?(?:играет|идет|показывают|крутят|воспроизводится)\b"
    r"|\bчто (?:я |мы )?(?:сейчас )?смотр(?:ю|им)\b")
_NP_SEARCH_RE = re.compile(
    r"^(?:пожалуйста\s+)?(?:найди|найти|поищи|поискать|подбери|включи|включить|открой|запусти|поставь|"
    r"покажи|показать|составь|собери)\b")


def is_about_current(text):
    """True for questions about the video/film currently on screen («о чём этот ролик посмотри»,
    «что это за фильм», «кто здесь играет», «перескажи этот выпуск», «что сейчас играет»).
    Search commands («найди на ютубе ролик о чём говорят мужчины») and descriptive searches are False."""
    t = _dnorm(text)
    if not t:
        return False
    if _NP_SEARCH_RE.search(t):
        return False
    if re.search(r"\bпохож\w*\b|\bнайди\b|\bпоищи\b", t):
        return False
    if _NP_ABOUT_RE.search(t) or _NP_ABOUT2_RE.search(t) or _NP_WHATIS_RE.search(t) or _NP_WHO_RE.search(t):
        return True
    if _NP_RETELL_RE.search(t) or _NP_TELL_RE.search(t):
        return True
    if _NP_NOW_RE.search(t) and len(t.split()) <= 6:
        # «что сейчас играет» only; «что идёт в кинотеатрах» / «что посмотреть» are not about the screen
        if re.search(r"\bкинотеатр|\bзавтра\b|\bпосмотреть\b", t):
            return False
        if re.search(r"\bсмотрю\b|\bсмотрим\b", t) or re.search(r"\b(?:сейчас|тут|здесь)\b", t):
            return True
    return False


_NP_M = (r"(?:ролик\w*|видео|выпуск\w*|подкаст\w*|фильм\w*|кино|сериал\w*|мультик\w*|мультфильм\w*|сери[яию]|"
         r"эпизод\w*|передач\w*|клип\w*)")
_NP_LOOSE_RE = re.compile(
    r"^(?:(?:а|ну|и|слушай|так|пожалуйста)\s+)*"
    r"(?:(?:расскажи|расскажите|скажи|объясни|поясни)(?:\s+мне)?\s+)?"
    r"(?:"
    r"(?:про\s+что|(?:о|а)\s+чем|обо\s+что)\s+(?:же\s+)?" + _NP_M +
    r"|про\s+" + _NP_M +
    r"|что\s+за\s+" + _NP_M +
    r"|(?:(?:о|а)\s+чем|про\s+что)\s+(?:тут|здесь|сейчас|идет\s+речь)"
    r")"
    r"(?:\s+(?:пожалуйста|плиз|посмотри|скажи|расскажи|мне|кратко|коротко|вкратце|идет|сейчас))*"
    r"$")


def is_about_current_loose(text):
    """Questions about the current video that omit «этот»: «Расскажи про что ролик», «про что ролик»,
    «о чём фильм», «расскажи про ролик», «что за ролик». Only meaningful while something is on screen;
    «ролик про собак» and search commands are False."""
    t = _dnorm(text)
    if not t or _NP_SEARCH_RE.search(t) or re.search(r"\bпохож\w*\b|\bнайди\b|\bпоищи\b", t):
        return False
    return bool(_NP_LOOSE_RE.match(t))


_NP_FOLLOW_RE = re.compile(
    r"^(?:(?:а|ну|и|слушай|так)\s+)?(?:"
    r"кто\s+(?:тут\s+|здесь\s+|там\s+)?(?:режиссер\w*|ведущ\w*|автор\w*|гост\w*|в главных ролях|играет главную роль|"
    r"исполняет главную роль|актер\w*|актрис\w*|создател\w*|продюсер\w*|поет|исполнител\w*)"
    r"|кто\s+(?:режиссер\w*|ведущ\w*|автор\w*)\s+(?:этого|этой|у этого|у этой)\b.*"
    r"|(?:какого|в каком)\s+год\w*\s+(?:вышел|вышла|вышло|снят|сняли|был|была|этот|эта|это)?\s*.*"
    r"|какой\s+(?:рейтинг|год)\b.*"
    r"|сколько\s+(?:сезонов|серий|длится|идет)\b.*"
    r"|(?:какой|что за)\s+(?:жанр|канал)\b.*"
    r")$")
_NP_FOLLOW_REF = re.compile(r"\b(?:этот|эта|это|этого|этой|этом|тут|здесь|сейчас)\b")
_NP_FOLLOW_OTHER = re.compile(r"\bкто\s+(?:такой|такая|такие)\b|\bпрезидент|\bпогод")


def is_current_followup(text):
    """Short follow-up questions that only make sense about what is on screen («кто ведущий?», «кто режиссёр»,
    «какого года этот фильм?», «какой рейтинг у этого фильма»). Routed to about_current_media only while
    something is actually playing/paused, so with nothing on screen the old routing is unchanged."""
    t = _dnorm(text)
    if not t or len(t.split()) > 7 or _NP_FOLLOW_OTHER.search(t):
        return False
    if not _NP_FOLLOW_RE.search(t):
        return False
    # bare «кто режиссёр» / «кто ведущий» ok; year/rating questions need a reference to the current item
    if re.search(r"^(?:(?:а|ну|и)\s+)?кто\b", t) and not re.search(r"\b(?:ведущ\w*|режиссер\w*|гост\w*|автор\w*|главн\w*|актер\w*|создател\w*)\b", t):
        return False
    if not t.startswith("кто") and not re.search(r"^(?:(?:а|ну|и)\s+)?кто\b", t) and not _NP_FOLLOW_REF.search(t):
        return False
    return True


def np_is_youtube(np_):
    pkg = (np_.get("package") or "").lower()
    return any(k in pkg for k in NP_YT_PKGS)


# ---------------- YouTube facts
def _np_ydl(flat):
    sys.path.insert(0, "/usr/local/bin/yt-dlp")
    import yt_dlp
    opts = {"quiet": True, "no_warnings": True, "skip_download": True, "socket_timeout": 8,
            "writesubtitles": False, "writeautomaticsub": False, "noplaylist": True,
            "extractor_args": {"youtube": {"lang": ["ru"]}}}
    if flat:
        opts["extract_flat"] = "in_playlist"
    return yt_dlp.YoutubeDL(opts)


def _np_tokens(s):
    return set(w for w in norm(s).split() if len(w) > 1)


def np_pick_youtube(entries, title, artist=""):
    want_t, want_a = _np_tokens(title), _np_tokens(artist)
    nt = norm(title)
    best, best_score = None, -1.0
    for i, e in enumerate(entries or []):
        if not e or not e.get("id"):
            continue
        et = norm(e.get("title") or "")
        tt = _np_tokens(e.get("title") or "")
        score = (len(want_t & tt) / len(want_t)) if want_t else 0.0
        score += 0.5 * difflib.SequenceMatcher(None, nt, et).ratio()
        if want_a:
            at = _np_tokens((e.get("channel") or "") + " " + (e.get("uploader") or ""))
            score += 0.4 * len(want_a & at) / len(want_a)
        score -= 0.01 * i
        if score > best_score:
            best, best_score = e, score
    return best


def np_parse_subs(raw, ext=""):
    """Plain text from YouTube json3 / vtt / srv1-3 subtitles, timestamps and tags removed,
    rolling auto-caption duplicate lines collapsed."""
    raw = raw or ""
    lines = []
    s = raw.lstrip()
    if s.startswith("{") or ext == "json3":
        try:
            d = json.loads(s)
            for ev in d.get("events") or []:
                lines.append(_html.unescape("".join(seg.get("utf8", "") for seg in (ev.get("segs") or []))))
        except (ValueError, AttributeError):
            lines = []
    elif "<text" in raw or ext in ("srv1", "srv2", "srv3", "ttml"):
        for m in re.finditer(r"<(?:text|p)\b[^>]*>(.*?)</(?:text|p)>", raw, re.S):
            lines.append(_html.unescape(re.sub(r"<[^>]+>", "", m.group(1))))
    else:
        for ln in raw.splitlines():
            ln = ln.strip()
            if not ln or "-->" in ln or ln.startswith(("WEBVTT", "Kind:", "Language:", "NOTE", "STYLE")):
                continue
            if re.fullmatch(r"\d+", ln):
                continue
            lines.append(_html.unescape(re.sub(r"<[^>]+>", "", ln)))
    out = []
    for ln in lines:
        ln = re.sub(r"\s+", " ", ln).strip()
        if not ln:
            continue
        if out and ln == out[-1]:
            continue
        if out and ln.startswith(out[-1]) and len(out[-1]) > 3:
            out[-1] = ln  # rolling caption grew
            continue
        if out and out[-1].startswith(ln) and len(ln) > 3:
            continue
        out.append(ln)
    return " ".join(out)


def _np_pick_sub(info):
    """(url, ext, lang) of the best subtitle track: manual ru, manual en, auto ru, auto en."""
    c = _np_sub_candidates(info)
    return c[0] if c else None


def _np_sub_candidates(info, limit=6):
    """Ordered subtitle candidates [(url, ext, lang)]: manual ru, manual en, auto ru (incl. ru-orig), auto en.
    YouTube lists auto-translated tracks before the original ASR track and sometimes rate-limits (429) one of
    them, so several URLs are kept and tried in turn."""
    manual = info.get("subtitles") or {}
    auto = info.get("automatic_captions") or {}

    def tracks_for(tracks, lang):
        keys = [k for k in tracks if k == lang]
        keys += [k for k in tracks if k != lang and (k.startswith(lang + "-") or k.startswith(lang + "_"))]
        # original ASR track ("ru-orig") last in the list but it is the most reliable: try it right after exact key
        keys.sort(key=lambda k: (0 if k == lang else (1 if k.endswith("-orig") else 2)))
        return keys

    out = []
    for tracks, lang in ((manual, "ru"), (manual, "en"), (auto, "ru"), (auto, "en")):
        for k in tracks_for(tracks, lang):
            fmts = tracks.get(k) or []
            for ext in ("json3", "vtt", "srv1", "srv3"):
                for f in fmts:
                    if f.get("ext") == ext and f.get("url") and all(f["url"] != u for u, _, _ in out):
                        out.append((f["url"], ext, lang))
            if len(out) >= limit:
                return out[:limit]
        if out:
            return out[:limit]
    return out[:limit]


def np_transcript(info, timeout=NP_SUB_TIMEOUT):
    raw, ext = None, ""
    for url, ext_, lang in _np_sub_candidates(info):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 voiceBot-bridge/1.0"})
            with urllib.request.urlopen(req, timeout=timeout) as r:
                raw = r.read(4_000_000).decode("utf-8", "replace")
            ext = ext_
            break
        except Exception as e:
            log("now playing subs fail", type(e).__name__, getattr(e, "code", ""), ext_)
    if raw is None:
        return ""
    text = np_parse_subs(raw, ext)
    if len(text) > NP_SUB_CAP:
        head = text[: int(NP_SUB_CAP * 0.7)]
        mid_start = len(text) // 2
        mid = text[mid_start: mid_start + NP_SUB_CAP - len(head) - 5]
        text = head + " […] " + mid
    return text


def _np_youtube_facts_fetch(np_):
    """Facts about the YouTube video on screen. Never raises; returns dict (may be partial)."""
    t0 = time.time()
    facts = {"title": np_["title"], "channel": np_.get("artist") or ""}
    try:
        vid = np_.get("video_id") or ""
        if vid:
            facts["video_id"] = vid  # exact id from the player (SmartTube history): no search needed
        else:
            if np_bogus_title(np_.get("title")):
                log("now playing youtube: bogus title %r and no video id" % np_.get("title"))
                facts["bogus"] = True
                return facts
            q = (np_["title"] + " " + (np_.get("artist") or "")).strip()
            with _np_ydl(True) as ydl:
                res = ydl.extract_info("ytsearch3:" + q, download=False)
            best = np_pick_youtube(res.get("entries") or [], np_["title"], np_.get("artist") or "")
            if not best:
                return facts
            vid = best["id"]
            facts["video_id"] = vid
        with _np_ydl(False) as ydl:
            info = ydl.extract_info("https://www.youtube.com/watch?v=" + vid, download=False)
        facts["title"] = info.get("title") or np_["title"]
        facts["channel"] = info.get("channel") or info.get("uploader") or facts["channel"]
        facts["duration"] = info.get("duration")
        facts["upload_date"] = info.get("upload_date")
        facts["description"] = (info.get("description") or "")[:NP_DESC_CAP]
        facts["chapters"] = [c.get("title") for c in (info.get("chapters") or []) if c.get("title")][:30]
        facts["tags"] = (info.get("tags") or [])[:15]
        facts["transcript_excerpt"] = np_transcript(info)
    except Exception as e:
        log("now playing youtube fail", type(e).__name__, str(e)[:200])
    log("now playing youtube facts %.1fs id=%s subs=%d desc=%d" % (
        time.time() - t0, facts.get("video_id"), len(facts.get("transcript_excerpt") or ""),
        len(facts.get("description") or "")))
    return facts


# ---------------- film / series facts
_NP_EXT_RE = re.compile(r"\.(?:mkv|mp4|avi|mov|ts|m2ts|webm|mpg|mpeg|wmv|flv)$", re.I)
_NP_SE_RE = re.compile(r"\bs\d{1,2}\s*[.\-_ ]?e\d{1,3}\b|\b\d{1,2}x\d{1,3}\b|\b\d{1,2}\s*(?:сезон|season)\b|"
                       r"\b(?:сезон|season)\s*\d{1,2}\b|\b\d{1,3}\s*(?:серия|эпизод|episode)\b|"
                       r"\b(?:серия|эпизод|episode)\s*\d{1,3}\b", re.I)
_NP_NOISE_RE = re.compile(
    r"\b(?:\d{3,4}p|4k|8k|uhd|hdr10\+?|hdr|dv|dolby(?: vision)?|web[ .\-]?dl|web[ .\-]?rip|web|bd[ .\-]?rip|bdremux|bd|"
    r"blu[ .\-]?ray|hdtv|hdrip|dvdrip|dvd|remux|hevc|avc|x264|x265|h\.?264|h\.?265|aac|ac3|eac3|dts(?: hd)?|"
    r"truehd|atmos|10bit|8bit|proper|repack|extended|unrated|imax|lostfilm|hdrezka|amedia|newstudio|"
    r"dub|mvo|dvo|avo|rus|eng|multi|sub|лицензия|дубляж)\b", re.I)


_NP_REL_TAG_RE = re.compile(
    r"\d{3,4}[pi]\b|\b(?:4k|8k|uhd|hdr10\+?|hdr|sdr|dv|dovi|dolby|web[ .\-]?dl|web[ .\-]?rip|web|bd[ .\-]?rip|bdremux|"
    r"blu[ .\-]?ray|hdtv|hdrip|dvdrip|remux|hevc|avc|x264|x265|h\.?264|h\.?265|aac|ac3|dts|truehd|atmos|hd|fullhd)\b", re.I)


def _np_strip_release_tags(t):
    """Drop leading tracker/release tags («[КТ] Рокки…», «[HD] …») and a trailing « / WEB-DL 2160p SDR» part."""
    prev = None
    while prev != t:
        prev = t
        t = re.sub(r"^\s*[\[(][^\[\]()]{1,30}[\])]\s*(?=[^\s\[\]()\-/])", "", t)
    # trailing " / ..." segments that are release info (quality/source tags, no Cyrillic words), e.g.
    # «Рокки — это я (2026) / WEB-DL 2160p SDR». «… / Уроки истории / МИНАЕВ» is kept.
    while True:
        idx = t.rfind(" / ")
        if idx < 0:
            sp = None
            for sp_ in re.finditer(r"(?<!\s)\s*/\s*|\s+/\s*", t):
                sp = sp_
            if not sp:
                break
            idx = sp.start()
            sep_end = sp.end()
        else:
            sep_end = idx + 3
        tail = t[sep_end:]
        if idx <= 0 or not tail or not _NP_REL_TAG_RE.search(tail):
            break
        rest = _NP_REL_TAG_RE.sub(" ", tail)
        if re.search(r"[^\W\d_]{3,}", rest):
            break
        t = t[:idx].strip()
    return t.strip().rstrip("/").strip()


def np_clean_title(title):
    """Filename/torrent/player title -> (clean title, year or None, is_series)."""
    t = (title or "").strip()
    t = _NP_EXT_RE.sub("", t)
    t = _np_strip_release_tags(t)
    if "." in t and " " not in t:
        t = t.replace(".", " ").replace("_", " ")
    elif "_" in t and " " not in t:
        t = t.replace("_", " ")
    is_series = bool(_NP_SE_RE.search(t))
    t = _NP_SE_RE.sub(" ", t)

    def _bracket(m):
        g = m.group(0)
        if re.search(r"(?<!\d)(?:19|20)\d{2}(?!\d)", g) and not _NP_NOISE_RE.search(g):
            return " " + g + " "
        return " "

    t = re.sub(r"[\[\(\{][^\]\)\}]*[\]\)\}]", _bracket, t)
    year = None
    ym = re.search(r"(?<!\d)((?:19|20)\d{2})(?!\d)", t)
    if ym and ym.start() > 0:
        year = int(ym.group(1))
        t = t[:ym.start()] + " " + t[ym.end():]
    t = _NP_NOISE_RE.sub(" ", t)
    t = re.sub(r"[\[\]\(\)\{\}]", " ", t)
    t = re.sub(r"\s+", " ", t).strip(" -–—|,.")
    return t, year, is_series


def _np_film_facts_fetch(np_):
    """TMDB facts for the film/series on screen. Never raises."""
    t0 = time.time()
    clean, year, is_series = np_clean_title(np_["title"])
    facts = {"player_title": np_["title"], "clean_title": clean, "year_in_title": year, "is_series_hint": is_series}
    if not clean:
        return facts
    try:
        cands = _tmdb_candidates(clean, "tv" if is_series else None)
        want = norm(clean)
        best, best_key = None, None
        for m in cands:
            names = [m.get("title"), m.get("name"), m.get("original_title"), m.get("original_name")]
            sim = max((_sim(want, n) for n in names if n), default=0.0)
            my = (m.get("release_date") or m.get("first_air_date") or "")[:4]
            ybonus = 0.3 if (year and my == str(year)) else (-0.2 if (year and my and my != str(year)) else 0)
            key = (round(sim + ybonus, 3), m.get("popularity") or 0)
            if best_key is None or key > best_key:
                best, best_key = m, key
        if best is None or best_key[0] < 0.5:
            log("now playing tmdb no match", clean)
            return facts
        kind = best.get("_kind") or ("tv" if is_series else "movie")
        facts.update({"tmdb_id": best.get("id"), "kind": kind, "title": best.get("title") or best.get("name"),
                      "original_title": best.get("original_title") or best.get("original_name"),
                      "year": (best.get("release_date") or best.get("first_air_date") or "")[:4],
                      "rating": round(best.get("vote_average") or 0, 1), "overview": best.get("overview") or ""})
        try:
            det = tmdb("%s/%d" % (kind, best["id"]), timeout=6)
            facts["genres"] = [g.get("name") for g in det.get("genres") or [] if g.get("name")]
            if not facts["overview"]:
                facts["overview"] = det.get("overview") or ""
            if kind == "tv":
                facts["creators"] = [c.get("name") for c in det.get("created_by") or [] if c.get("name")]
                facts["seasons"] = det.get("number_of_seasons")
        except Exception as e:
            log("now playing tmdb details fail", type(e).__name__)
        try:
            cr = tmdb("%s/%d/credits" % (kind, best["id"]), timeout=6)
            facts["cast"] = [c.get("name") for c in (cr.get("cast") or [])[:6] if c.get("name")]
            dirs = [c.get("name") for c in (cr.get("crew") or []) if c.get("job") == "Director" and c.get("name")]
            if dirs:
                facts["director"] = dirs[:2]
        except Exception as e:
            log("now playing tmdb credits fail", type(e).__name__)
    except Exception as e:
        log("now playing tmdb fail", type(e).__name__)
    log("now playing tmdb facts %.1fs %r -> %r" % (time.time() - t0, clean, facts.get("title")))
    return facts


# ---------------- VOI-22: now-playing facts cache + background pre-fetch
NP_CACHE_TTL = 20 * 60      # good facts live 20 min
NP_CACHE_NEG_TTL = 90       # failed/partial fetches are retried after 90 s
NP_CACHE_MAX = 30
NP_PREFETCH_INTERVAL = 6.0
NP_INFLIGHT_WAIT = 40       # max wait for a fetch started by another thread


class _NpFactsCache:
    """Thread-safe TTL cache of now-playing facts with in-flight deduplication: concurrent requests for
    the same key (user question + background pre-fetcher) share one yt-dlp/TMDB fetch."""

    def __init__(self, ttl=NP_CACHE_TTL, neg_ttl=NP_CACHE_NEG_TTL, maxsize=NP_CACHE_MAX, clock=time.time):
        self.ttl, self.neg_ttl, self.maxsize, self.clock = ttl, neg_ttl, maxsize, clock
        self.lock = threading.Lock()
        self.data = {}      # key -> (expires_at, value, stored_at)
        self.alias = {}     # secondary key (title) -> primary key (video id)
        self.inflight = {}  # key -> threading.Event
        self.hits = self.misses = self.waits = 0

    def _resolve(self, key):
        seen = 0
        while key in self.alias and seen < 4:
            key = self.alias[key]
            seen += 1
        return key

    def _get_locked(self, key):
        key = self._resolve(key)
        ent = self.data.get(key)
        if not ent:
            return None
        if ent[0] <= self.clock():
            self.data.pop(key, None)
            return None
        return ent[1]

    def get(self, key):
        with self.lock:
            v = self._get_locked(key)
            if v is not None:
                self.hits += 1
            return dict(v) if isinstance(v, dict) else v

    def has(self, key):
        with self.lock:
            return self._get_locked(key) is not None

    def put(self, key, value, ok=True):
        with self.lock:
            self._put_locked(key, value, ok)

    def _put_locked(self, key, value, ok):
        now = self.clock()
        self.data[key] = (now + (self.ttl if ok else self.neg_ttl), dict(value) if isinstance(value, dict) else value, now)
        while len(self.data) > self.maxsize:
            oldest = min(self.data, key=lambda k: self.data[k][2])
            self.data.pop(oldest, None)
            for a in [a for a, t in self.alias.items() if t == oldest]:
                self.alias.pop(a, None)

    def add_alias(self, alias_key, key):
        if alias_key and key and alias_key != key:
            with self.lock:
                self.alias[alias_key] = key

    def get_or_fetch(self, key, fetch, is_ok, aliases=()):
        """Return cached facts for key, or run fetch() once. aliases: secondary keys that were only
        resolvable after the fetch (e.g. video id found by title search) -> callable(value) -> list."""
        while True:
            with self.lock:
                v = self._get_locked(key)
                if v is not None:
                    self.hits += 1
                    return dict(v) if isinstance(v, dict) else v
                pkey = self._resolve(key)
                ev = self.inflight.get(pkey) or self.inflight.get(key)
                if ev is None:
                    ev = threading.Event()
                    self.inflight[key] = ev
                    self.misses += 1
                    owner = True
                else:
                    self.waits += 1
                    owner = False
            if owner:
                break
            ev.wait(NP_INFLIGHT_WAIT)
            with self.lock:
                v = self._get_locked(key)
            if v is not None:
                return dict(v) if isinstance(v, dict) else v
            if not ev.is_set():
                # the other fetch is still running after the wait budget: fetch ourselves
                return fetch()
            # other fetch finished without storing (exception): loop and become the owner
        try:
            value = fetch()
            try:
                ok = bool(is_ok(value))
            except Exception:
                ok = False
            with self.lock:
                self._put_locked(key, value, ok)
                if aliases:
                    try:
                        for a in aliases(value) or ():
                            if a and a != key:
                                self.alias[a] = key
                    except Exception:
                        pass
            return dict(value) if isinstance(value, dict) else value
        finally:
            with self.lock:
                self.inflight.pop(key, None)
            ev.set()

    def stats(self):
        with self.lock:
            return {"entries": len(self.data), "hits": self.hits, "misses": self.misses, "waits": self.waits,
                    "inflight": len(self.inflight)}


NP_FACTS_CACHE = _NpFactsCache()


def _np_yt_title_key(np_):
    return ("yt-title", norm(np_.get("title") or ""), norm(np_.get("artist") or ""))


NP_APP_NAMES = {"mobi.zona": "Zona", "com.seena.app": "Seena", "org.smarttube.stable": "SmartTube",
                "ru.kinopoisk.tv": "Кинопоиск", "ru.tiardev.kinotrend": "KinoTrend", "top.rootu.lampa": "Lampa",
                "ru.yourok.num": "NUM", "com.vk.tv": "VK Видео", "com.lazycatsoftware.lmd": "LazyMedia"}


def np_untitled_active(np_):
    """Active player (playing/paused) with a known package but no title and no video_id."""
    return bool(np_) and bool(np_.get("untitled")) and np_.get("state") in ("playing", "paused") \
        and bool(np_.get("package")) and not (np_.get("title") or np_.get("video_id"))


def np_app_label(pkg):
    pkg = (pkg or "").strip()
    if pkg in NP_APP_NAMES:
        return NP_APP_NAMES[pkg]
    low = pkg.lower()
    for key, label in (("smarttube", "SmartTube"), ("liskovsoft", "SmartTube"), ("zona", "Zona"), ("seena", "Seena"),
                       ("kinopoisk", "Кинопоиск"), ("kinotrend", "KinoTrend"), ("lampa", "Lampa"),
                       ("vk.tv", "VK Видео"), ("lmd", "LazyMedia")):
        if key in low:
            return label
    return pkg or "приложения"


def np_facts_key(np_):
    """Cache key for the facts of the item on screen, or None if it cannot be identified."""
    if not np_:
        return None
    if np_is_youtube(np_):
        vid = np_.get("video_id") or ""
        if vid:
            return ("yt", vid)
        if np_bogus_title(np_.get("title")):
            return None
        return _np_yt_title_key(np_)
    if not np_.get("video_id") and np_bogus_title(np_.get("title")):
        return None
    clean, year, is_series = np_clean_title(np_.get("title") or "")
    if not clean:
        return None
    return ("tmdb", norm(clean), year, bool(is_series))


def _np_yt_ok(f):
    return bool(f) and not f.get("bogus") and bool(f.get("video_id")) and bool(
        f.get("description") or f.get("transcript_excerpt") or f.get("chapters"))


def _np_film_ok(f):
    return bool(f) and bool(f.get("tmdb_id"))


def np_youtube_facts(np_):
    """Cached YouTube facts (see _np_youtube_facts_fetch)."""
    key = np_facts_key(np_)
    if key is None:
        return _np_youtube_facts_fetch(np_)
    tkey = _np_yt_title_key(np_)
    if np_.get("video_id"):
        NP_FACTS_CACHE.add_alias(tkey, key)  # same video later reported without id -> same entry

    def aliases(f):
        out = []
        if f and f.get("video_id"):
            out.append(tkey)
            out.append(("yt", f["video_id"]))
        return out

    t0 = time.time()
    before = NP_FACTS_CACHE.stats()
    f = NP_FACTS_CACHE.get_or_fetch(key, lambda: _np_youtube_facts_fetch(np_), _np_yt_ok, aliases)
    after = NP_FACTS_CACHE.stats()
    if after["misses"] == before["misses"]:
        log("now playing cache %s youtube %s %.2fs" % ("hit" if after["hits"] > before["hits"] else "wait",
                                                    key[1], time.time() - t0))
    if key[0] == "yt-title" and f and f.get("video_id"):
        NP_FACTS_CACHE.add_alias(key, ("yt", f["video_id"]))
    return f


def np_film_facts(np_):
    """Cached TMDB facts (see _np_film_facts_fetch)."""
    key = np_facts_key(np_)
    if key is None:
        return _np_film_facts_fetch(np_)
    t0 = time.time()
    before = NP_FACTS_CACHE.stats()
    f = NP_FACTS_CACHE.get_or_fetch(key, lambda: _np_film_facts_fetch(np_), _np_film_ok)
    after = NP_FACTS_CACHE.stats()
    if after["misses"] == before["misses"]:
        log("now playing cache %s tmdb %r %.2fs" % ("hit" if after["hits"] > before["hits"] else "wait",
                                                 key[1], time.time() - t0))
    return f


class NpPrefetcher:
    """Polls VbSearch status every few seconds on loopback; when a new identifiable item is playing or paused,
    fetches its YouTube/TMDB facts into NP_FACTS_CACHE ahead of the user's question."""

    def __init__(self, interval=NP_PREFETCH_INTERVAL, cache=None):
        self.interval = interval
        self.cache = cache if cache is not None else NP_FACTS_CACHE
        self.stop_event = threading.Event()
        self.thread = None
        self.last_key = None
        self.attempted = {}  # key -> time of last prefetch attempt (avoid hammering failing items)
        self.prefetched = 0

    def poll_once(self):
        np_ = get_now_playing()
        if not np_ or not np_active(np_):
            self.last_key = None
            return None
        key = np_facts_key(np_)
        if key is None:
            return None
        if self.cache.has(key):
            self.last_key = key
            return None
        now = time.time()
        if self.attempted.get(key, 0) > now - NP_CACHE_NEG_TTL:
            return None
        self.attempted[key] = now
        if len(self.attempted) > 100:
            self.attempted.clear()
        t0 = time.time()
        if np_is_youtube(np_):
            np_youtube_facts(np_)
        else:
            np_film_facts(np_)
        self.prefetched += 1
        self.last_key = key
        log("now playing prefetch %s %.1fs" % (key[1] if len(key) > 1 else key, time.time() - t0))
        return key

    def _loop(self):
        while not self.stop_event.wait(self.interval):
            try:
                self.poll_once()
            except Exception as e:
                log("now playing prefetch error", type(e).__name__, str(e)[:120])

    def start(self):
        if self.thread is None or not self.thread.is_alive():
            self.stop_event.clear()
            self.thread = threading.Thread(target=self._loop, name="np-prefetch", daemon=True)
            self.thread.start()

    def stop(self):
        self.stop_event.set()


NP_PREFETCHER = NpPrefetcher()


NP_YT_PROMPT = """Ты голосовой помощник ТВ-приставки. Пользователь спросил про ролик, который сейчас открыт на экране: «{q}».
Данные об этом ролике с YouTube:
{facts}
Ответь по-русски, естественно, 2–5 предложений, прямо на вопрос (о чём ролик, кто говорит/участвует и т.п.).
Опирайся ТОЛЬКО на данные выше; если их мало, честно скажи, что известно. Не используй markdown, списки и ссылки.
Ничего не выполняй и не используй инструменты."""

NP_FILM_PROMPT = """Ты голосовой помощник ТВ-приставки. Пользователь спросил про фильм или сериал, который сейчас открыт на экране: «{q}».
Что играет: название в плеере «{player_title}», приложение {pkg}{artist}.
Данные TMDB:
{facts}
Ответь по-русски, естественно, 2–5 предложений, прямо на вопрос (о чём, кто играет, режиссёр, год и т.п.), БЕЗ спойлеров.
Если данных TMDB нет, ответь по своим знаниям, если уверенно узнаёшь название, иначе просто скажи, что сейчас открыто.
Не используй markdown, списки и ссылки. Ничего не выполняй и не используй инструменты."""


def _np_clean_reply(out):
    s = (out or "").strip()
    s = re.sub(chr(96) + "{3}" + r"\w*", "", s).strip()
    s = re.sub(r"\*\*(.+?)\*\*", r"\1", s)
    return s.strip()


def about_current_media(text):
    """Answer a question about what is on screen. Returns (reply, []).
    Uses the now-playing status fetched once per request by answer() when available."""
    np_ = getattr(REQ_NP, "np", _V21_UNSET)
    if np_ is _V21_UNSET:
        np_ = get_now_playing()
    if np_untitled_active(np_):
        label = np_app_label(np_.get("package"))
        log("now playing: active without title", np_.get("package"), np_.get("state"), text)
        return ("Сейчас в плеере %s что-то %s, но он не сообщает название, поэтому я не могу рассказать, о чём это."
                % (label, "на паузе" if np_.get("state") == "paused" else "воспроизводится")), []
    if not np_:
        log("now playing: nothing active", text)
        return NP_NOTHING, []
    short = np_["title"] if len(np_["title"]) <= 60 else np_["title"][:57] + "…"
    set_progress(NP_PROGRESS % short)
    t0 = time.time()
    q = text.replace("»", "").replace("«", "")
    c = conf()
    timeout = float(c.get("now_playing_timeout", NP_AGENT_TIMEOUT))
    if not np_.get("video_id") and np_bogus_title(np_.get("title")) and not np_is_youtube(np_):
        log("now playing: bogus title %r" % np_.get("title"))
        return "Не могу определить, что сейчас открыто: плеер не сообщает название. Попробуйте спросить иначе.", []
    if np_is_youtube(np_):
        f = np_youtube_facts(np_)
        if f.get("bogus"):
            return "Не могу определить, какой ролик сейчас открыт: плеер не сообщает его название. Попробуйте спросить иначе.", []
        lines = ["Название: %s" % f.get("title"), "Канал: %s" % (f.get("channel") or "неизвестен")]
        if f.get("duration"):
            lines.append("Длительность: %s" % _np_mmss(int(f["duration"]) * 1000))
        if f.get("upload_date"):
            d = str(f["upload_date"])
            lines.append("Дата публикации: %s-%s-%s" % (d[:4], d[4:6], d[6:8]) if len(d) == 8 else "Дата публикации: %s" % d)
        if f.get("chapters"):
            lines.append("Главы: " + "; ".join(f["chapters"]))
        if f.get("description"):
            lines.append("Описание: " + f["description"])
        if f.get("transcript_excerpt"):
            lines.append("Фрагмент расшифровки речи: " + f["transcript_excerpt"])
        prompt = NP_YT_PROMPT.format(q=q, facts="\n".join(lines))
        branch = "youtube"
    else:
        f = np_film_facts(np_)
        if f.get("tmdb_id"):
            keep = {k: f.get(k) for k in ("kind", "title", "original_title", "year", "rating", "genres", "overview",
                                          "cast", "director", "creators", "seasons") if f.get(k)}
            facts_s = json.dumps(keep, ensure_ascii=False, indent=1)
        else:
            facts_s = "нет данных (TMDB не нашёл совпадения по названию «%s»)" % f.get("clean_title")
        prompt = NP_FILM_PROMPT.format(q=q, player_title=np_["title"].replace("»", ""), pkg=np_.get("package") or "?",
                                       artist=(", автор/канал «%s»" % np_["artist"]) if np_.get("artist") else "",
                                       facts=facts_s)
        branch = "film"
    try:
        reply = _np_clean_reply(acp_agent(prompt, timeout))
    except Exception as e:
        log("now playing agent fail", type(e).__name__)
        reply = ""
    if not reply:
        if branch == "youtube":
            reply = "Сейчас открыт ролик «%s»%s." % (f.get("title"), (" на канале %s" % f["channel"]) if f.get("channel") else "")
            if f.get("description"):
                reply += " " + re.sub(r"\s+", " ", f["description"])[:300]
        else:
            reply = "Сейчас открыто «%s»." % np_["title"]
            if f.get("overview"):
                reply += " " + f["overview"]
    log("now playing %s %.1fs title=%r" % (branch, time.time() - t0, np_["title"]))
    return reply, []



# ---------------------------------------------------------------- VOI-21: two-layer routing
# Layer 1: broad context-aware fast path (no LLM). Layer 2: the warm ACP planner as a semantic intent router
# for everything the fast rules cannot classify with confidence (conversational phrasing, STT errors).


_RU_NUM = {"ноль": 0, "один": 1, "одну": 1, "одна": 1, "два": 2, "две": 2, "три": 3, "четыре": 4, "пять": 5,
           "шесть": 6, "семь": 7, "восемь": 8, "девять": 9, "десять": 10, "пятнадцать": 15, "двадцать": 20,
           "тридцать": 30, "сорок": 40, "пятьдесят": 50, "шестьдесят": 60, "полторы": 1.5, "полтора": 1.5,
           "пару": 2, "несколько": 3}
_V21_POLITE = r"(?:(?:пожалуйста|можно|давай|давайте|а|ну|слушай|так|бот|эй|теперь|и)\s+)*"
_V21_TAIL = r"(?:\s+(?:пожалуйста|плиз|уже|же))*"
_V21_MEDIA_W = r"(?:видео|фильм\w*|ролик\w*|сериал\w*|мультик\w*|воспроизведение|просмотр|выпуск\w*|сери[яию]|кино)"


def _v21_norm(text):
    t = (text or "").lower().replace("ё", "е")
    t = re.sub(r"[^\w\s+\-]", " ", t)
    return re.sub(r"\s+", " ", t).strip()


def _v21_num(s):
    if s is None:
        return None
    s = s.strip()
    if re.fullmatch(r"\d+", s):
        return int(s)
    return _RU_NUM.get(s)


def _v21_full(body):
    return re.compile(r"^" + _V21_POLITE + "(?:" + body + ")" + _V21_TAIL + "$")


_V21_PLAY = _v21_full(
    r"(?:продолжи|продолжить|продолжай|продолжаем|продолжим|возобнови|возобновить)(?:\s+(?:просмотр|смотреть|воспроизведение|" + _V21_MEDIA_W + r"|дальше))?"
    r"|продолж\w*\s+(?:просмотр|смотреть)"
    r"|плей|плэй|play|resume|continue"
    r"|(?:играй|играть|воспроизведи|воспроизвести)(?:\s+(?:дальше|снова))?"
    r"|дальше|давай\s+дальше|давайте\s+дальше|поехали|пусть\s+играет"
    r"|(?:сними|снять|убери|убрать)\s+(?:с\s+)?пауз[уы]"
    r"|(?:запусти|включи)\s+(?:обратно|снова|дальше)"
    r"|(?:давай|давайте)\s+(?:смотрим|смотреть|посмотрим)\s+дальше|смотрим\s+дальше")
_V21_PAUSE = _v21_full(
    r"(?:поставь\s+|поставить\s+|сделай\s+)?(?:на\s+)?пауз[ауе]|pause"
    r"|подожди|подождите|погоди|секунду|секундочку|минутку"
    r"|приостанови|приостановить|притормози|тормозни|замри")
_V21_STOP = _v21_full(
    r"стоп|stop|хватит|достаточно"
    r"|останов(?:и|ись|ить|ите)(?:\s+" + _V21_MEDIA_W + r")?"
    r"|выключи\s+" + _V21_MEDIA_W)
_V21_NEXT = _v21_full(
    r"следующ(?:ий|ая|ее|ую|ие)\s+(?:ролик\w*|видео|выпуск\w*|трек|сери[яию]|эпизод\w*|серия|песн\w*|часть)"
    r"|следующ(?:ий|ая|ее)|переключи\s+дальше|пропусти(?:\s+(?:это|этот|эту|" + _V21_MEDIA_W + r"))?|некст|next")
_V21_PREV = _v21_full(
    r"предыдущ(?:ий|ая|ее|ую)\s+(?:ролик\w*|видео|выпуск\w*|трек|сери[яию]|эпизод\w*|серия|песн\w*|часть)"
    r"|предыдущ(?:ий|ая|ее)|прошл(?:ая|ую)\s+сери[яию]|верни\s+прошл\w+(?:\s+\w+)?|назад\s+на\s+сери[яию]")
_V21_NUMW = r"(?:\d+|" + "|".join(_RU_NUM) + r")"
_V21_VOL_UP = _v21_full(
    r"(?:сделай\s+|сделать\s+)?(?:звук\s+)?(?:по)?громче(?:\s+(?:звук|" + _V21_NUMW + r"(?:\s+(?:делени\w+|пункт\w+|шаг\w+|процент\w+))?))*"
    r"|(?:сделай|сделать)\s+звук\s+(?:по)?громче"
    r"|(?:прибавь|прибавить|добавь|добавить|увеличь|увеличь|подними)\s+(?:звук|громкость|громкость\s+звука)(?:\s+на\s+" + _V21_NUMW + r"(?:\s+\w+)?)?"
    r"|громкость\s+(?:выше|больше)|погромче\s+сделай")
_V21_VOL_DOWN = _v21_full(
    r"(?:сделай\s+|сделать\s+)?(?:звук\s+)?(?:по)?тише(?:\s+(?:звук|" + _V21_NUMW + r"(?:\s+(?:делени\w+|пункт\w+|шаг\w+|процент\w+))?))*"
    r"|(?:сделай|сделать)\s+звук\s+(?:по)?тише"
    r"|(?:убавь|убавить|уменьши|уменьшить|снизь|понизь)\s+(?:звук|громкость)(?:\s+на\s+" + _V21_NUMW + r"(?:\s+\w+)?)?"
    r"|громкость\s+(?:ниже|меньше)|звук\s+потише")
_V21_MUTE = _v21_full(r"без\s+звука|(?:выключи|выключить|убери|убрать|отключи)\s+звук|мьют|мут|mute|заглуши(?:\s+звук)?")
_V21_UNMUTE = _v21_full(r"(?:включи|включить|верни|вернуть)\s+звук|сними\s+мьют|unmute|со\s+звуком")
_V21_SEEK_START = _v21_full(r"(?:(?:перемотай|отмотай|верни|вернись|начни|запусти|давай)\s+)?(?:в\s+начало|сначала|с\s+начала)(?:\s+" + _V21_MEDIA_W + r")?")
_V21_SEEK = re.compile(
    r"^" + _V21_POLITE +
    r"(?:(?:перемотай|перемотать|промотай|промотать|отмотай|отмотать|мотай|перемотка|перейди|прыгни)\s+)?"
    r"(?:(?P<dir1>вперед|назад)\s*)?"
    r"(?:на\s+)?(?P<num>" + _V21_NUMW + r")?\s*(?P<unit>секунд\w*|сек|минут\w*|мин|час\w*)?\s*"
    r"(?:(?P<dir2>вперед|назад))?"
    r"(?:\s+(?:пожалуйста|плиз))?$")


def _v21_steps(t):
    m = re.search(r"\bна\s+(" + _V21_NUMW + r")\b|\b(" + _V21_NUMW + r")\s+(?:делени|пункт|шаг)", t)
    if not m:
        return 1
    n = _v21_num(m.group(1) or m.group(2))
    return max(1, min(30, int(n))) if n else 1



_V21_ROUTER_CMDS = {
    "play": "play", "resume": "play", "pause": "pause", "stop": "stop", "next": "next", "previous": "previous",
    "vol_up": "vol_up", "volume_up": "vol_up", "vol_down": "vol_down", "volume_down": "vol_down",
    "mute": "mute", "unmute": "unmute", "seek_forward": "seek", "seek_back": "seek", "seek_start": "seek_to",
}


def router_control(plan):
    """Map the Layer-2 router control JSON to an execute_control() dict, or None."""
    raw = str(plan.get("command") or plan.get("cmd") or "").strip().lower().replace("-", "_")
    cmd = _V21_ROUTER_CMDS.get(raw)
    if not cmd:
        return None
    out = {"cmd": cmd}
    if cmd == "seek":
        try:
            sec = float(plan.get("seconds") or 0)
        except Exception:
            sec = 0
        if sec <= 0:
            sec = 10
        ms = int(sec * 1000)
        out["delta_ms"] = -ms if raw == "seek_back" else ms
    elif cmd == "seek_to":
        out["to_ms"] = 0
    elif cmd in ("vol_up", "vol_down"):
        try:
            out["steps"] = max(1, min(30, int(plan.get("steps") or 1)))
        except Exception:
            out["steps"] = 1
    return out



# ---------------------------------------------------------------- VOI-27: projector power voice commands
_V27_PROJ_HPD = "/sys/class/amhdmitx/amhdmitx0/hpd_state"
_V27_PROJ_FIFO = "/tmp/projector.fifo"
_V27_PROJ_REG_DRV = "/sys/bus/platform/drivers/reg-fixed-voltage"
_V27_PROJ_REG_DEV = "fixed@hdmi5v_reg"
_V27_PROJ_GPIO_DIR = "/sys/class/gpio/gpio455"

_V27_PROJ_ON = _v21_full(
    r"(?:можешь\s+)?(?:включи|включить|запусти|запустить|разбуди|разбудить)\s+(?:мне\s+)?проектор"
    r"|проектор\s+(?:включи|включить|запусти|разбуди)")
_V27_PROJ_OFF = _v21_full(
    r"(?:можешь\s+)?(?:выключи|выключить|отключи|отключить)\s+(?:мне\s+)?(?:проектор|приставку|бокс|тв\s+бокс)"
    r"|(?:усыпи|усыпить)\s+(?:приставку|проектор|бокс)"
    r"|(?:проектор|приставку)\s+(?:выключи|выключить|отключи|отключить)")


def parse_projector_power(text):
    """Fast-path Epson projector / TV-box power voice commands -> 'on' | 'off' | None."""
    t = _v21_norm(text)
    if not t or len(t.split()) > 6:
        return None
    if _V27_PROJ_ON.match(t):
        return "on"
    if _V27_PROJ_OFF.match(t):
        return "off"
    return None


def _proj_read_hpd():
    try:
        with open(_V27_PROJ_HPD, "r") as f:
            return f.read().strip()
    except Exception:
        return "unknown"


def _proj_fifo_send(msg):
    try:
        fd = os.open(_V27_PROJ_FIFO, os.O_WRONLY | os.O_NONBLOCK)
        try:
            os.write(fd, (msg + "\n").encode("utf-8"))
        finally:
            os.close(fd)
        return True
    except Exception as e:
        log("projector fifo fail", msg, type(e).__name__, str(e))
        return False


def _proj_pulse_sysfs():
    """Fallback direct HDMI +5V pulse if host watcher FIFO is unavailable."""
    try:
        if os.path.exists(os.path.join(_V27_PROJ_REG_DRV, _V27_PROJ_REG_DEV)):
            with open(os.path.join(_V27_PROJ_REG_DRV, "unbind"), "w") as f:
                f.write(_V27_PROJ_REG_DEV)
        if not os.path.isdir(_V27_PROJ_GPIO_DIR):
            with open("/sys/class/gpio/export", "w") as f:
                f.write("455")
        with open(os.path.join(_V27_PROJ_GPIO_DIR, "direction"), "w") as f:
            f.write("low")
        time.sleep(3.5)
    except Exception as e:
        log("projector sysfs pulse fail", type(e).__name__, str(e))
    finally:
        try:
            if os.path.isdir(_V27_PROJ_GPIO_DIR):
                with open(os.path.join(_V27_PROJ_GPIO_DIR, "direction"), "w") as f:
                    f.write("high")
                with open("/sys/class/gpio/unexport", "w") as f:
                    f.write("455")
        except Exception:
            pass
        try:
            if not os.path.exists(os.path.join(_V27_PROJ_REG_DRV, _V27_PROJ_REG_DEV)):
                with open(os.path.join(_V27_PROJ_REG_DRV, "bind"), "w") as f:
                    f.write(_V27_PROJ_REG_DEV)
        except Exception:
            pass


def execute_projector_power(cmd):
    if cmd == "on":
        hpd = _proj_read_hpd()
        if hpd == "1":
            log("projector power", "on", "already_on")
            return "Проектор уже включён.", []
        ok = _proj_fifo_send("on")
        if not ok:
            threading.Thread(target=_proj_pulse_sysfs, daemon=True).start()
        log("projector power", "on", "hpd=%s" % hpd, "fifo_ok=%s" % ok)
        return "Включаю проектор.", []
    if cmd == "off":
        ok = _proj_fifo_send("off")
        log("projector power", "off", "fifo_ok=%s" % ok)
        if ok:
            return "Отправляю приставку в сон — проектор выключится сам через минуту.", []
        return "Не удалось отправить приставку в сон — сервис управления питанием не отвечает.", []
    return "Неизвестная команда питания.", []


def np_active(np_):
    """Something is on screen (playing, paused or buffering)."""
    return bool(np_)

def parse_control(text, active):
    """Layer-1 player/volume command -> dict {cmd, ...} or None.
    active: something is playing or paused. Context-dependent words (дальше, играй, подожди, хватит, …) and all
    playback commands fire only when active. Volume is context-free (system volume)."""
    t = _v21_norm(text)
    if not t or len(t.split()) > 9:
        return None
    if not active:
        return None
    if _V21_VOL_UP.match(t):
        return {"cmd": "vol_up", "steps": _v21_steps(t)}
    if _V21_VOL_DOWN.match(t):
        return {"cmd": "vol_down", "steps": _v21_steps(t)}
    if _V21_MUTE.match(t):
        return {"cmd": "mute"}
    if _V21_UNMUTE.match(t):
        return {"cmd": "unmute"}
    if _V21_PLAY.match(t):
        return {"cmd": "play"}
    if _V21_PAUSE.match(t):
        return {"cmd": "pause"}
    if _V21_STOP.match(t):
        return {"cmd": "stop"}
    if _V21_NEXT.match(t):
        return {"cmd": "next"}
    if _V21_PREV.match(t):
        return {"cmd": "previous"}
    if _V21_SEEK_START.match(t) and re.search(r"начал|сначала", t):
        return {"cmd": "seek_to", "to_ms": 0}
    m = _V21_SEEK.match(t)
    if m and (m.group("dir1") or m.group("dir2")):
        verb = re.search(r"\b(?:перемот|промот|отмот|мотай|перемотк|перейди|прыгни)", t)
        if not (verb or m.group("num") or m.group("unit")):
            return None  # bare «вперёд»/«назад» is ambiguous
        d = m.group("dir1") or m.group("dir2")
        n = _v21_num(m.group("num"))
        unit = m.group("unit") or ""
        if n is None:
            ms = 60000 if unit.startswith("мин") else 10000
        elif unit.startswith("мин"):
            ms = n * 60000
        elif unit.startswith("час"):
            ms = n * 3600000
        else:
            ms = n * 1000
        ms = int(ms)
        return {"cmd": "seek", "delta_ms": -ms if d == "назад" else ms}
    return None


_V21_CTRL_URL = {
    "play": "action=media&cmd=play", "pause": "action=media&cmd=pause", "stop": "action=media&cmd=stop",
    "next": "action=media&cmd=next", "previous": "action=media&cmd=previous",
}
_V21_CTRL_REPLY = {"play": "Продолжаю.", "pause": "Пауза.", "stop": "Остановил.", "next": "Следующее.",
                   "previous": "Предыдущее.", "vol_up": "Сделал громче.", "vol_down": "Сделал тише.",
                   "mute": "Звук выключен.", "unmute": "Звук включён.", "seek_to": "Перемотал в начало."}


def vb_control(query):
    """GET VbSearch /control?<query>. Returns parsed JSON (dict) or {"ok": False}. Never raises."""
    try:
        d = http_json(conf()["search_url"] + "/control?" + query, timeout=16)
        return d if isinstance(d, dict) else {"ok": False}
    except Exception as e:
        log("vb_control fail", query, type(e).__name__)
        return {"ok": False, "reason": type(e).__name__}


def _v21_dur(ms):
    s = abs(int(ms)) // 1000
    if s % 60 == 0 and s >= 60:
        m = s // 60
        return "%d %s" % (m, "минуту" if m == 1 else ("минуты" if m < 5 else "минут"))
    return "%d %s" % (s, "секунду" if s % 10 == 1 and s % 100 != 11 else ("секунды" if s % 10 in (2, 3, 4) and s % 100 not in (12, 13, 14) else "секунд"))


def execute_control(c):
    """Run a parsed control dict through VbSearch /control. Returns (reply, [])."""
    cmd = c.get("cmd")
    if cmd in _V21_CTRL_URL:
        q = _V21_CTRL_URL[cmd]
    elif cmd in ("vol_up", "vol_down", "mute", "unmute"):
        d = {"vol_up": "up", "vol_down": "down"}.get(cmd, cmd)
        q = "action=volume&dir=%s&steps=%d" % (d, int(c.get("steps") or 1))
    elif cmd == "seek":
        q = "action=seek&delta_ms=%d" % int(c["delta_ms"])
    elif cmd == "seek_to":
        q = "action=seek&to_ms=%d" % int(c.get("to_ms") or 0)
    else:
        return "Не понял команду плеера.", []
    r = vb_control(q)
    log("control", cmd, q, "ok=%s" % r.get("ok"))
    if not r.get("ok"):
        return "Не получилось выполнить команду плеера.", []
    if cmd == "seek":
        return "Перемотал %s на %s." % ("назад" if c["delta_ms"] < 0 else "вперёд", _v21_dur(c["delta_ms"])), []
    return _V21_CTRL_REPLY.get(cmd, "Готово."), []


# Layer 2 gate: phrases that look like a question / request / conversation rather than a bare title.
_V21_CONVO = re.compile(
    r"^(?:(?:а|ну|и|слушай|так|пожалуйста)\s+)*"
    r"(?:что|чего|чем|чём|пра|про\s+что|кто|кого|как|какой|какая|какое|какие|какого|где|куда|когда|почему|зачем|сколько|можно|"
    r"расскажи|расскажите|объясни|поясни|опиши|перескажи|скажи|подскажи|стоит|интересно|правда|"
    r"можешь|можете|сможешь|давай|давайте|хочу|хочется|мне|пусть|продолж\w*|убавь|прибавь|сделай|"
    r"поставь|убери|выключи|включи|останови|подожди|верни|перемотай|промотай|отмотай)\b"
    r"|\b(?:этот|эта|это|этого|этой|этом|тут|здесь|сейчас|вообще)\b"
    r"|\?$")
_V21_EXPLICIT = re.compile(r"^(?:пожалуйста\s+)?(?:найди|найти|поищи|поискать|поиск|покажи|показать|включи|открой|запусти)\b")


def is_conversational(text):
    """True if the phrase reads like a question/command/conversation, not a title to search."""
    raw = (text or "").strip()
    t = _dnorm(raw)
    if not t or _V21_EXPLICIT.search(t):
        return False
    return bool(_V21_CONVO.search(t)) or raw.endswith("?")


def answer(text, context=None):
    t = text.strip()
    if not t:
        return "Не расслышал запрос.", []
    try:
        np_ = get_now_playing()  # VOI-21: fetched once per request, shared by both layers
    except Exception as e:
        log("now playing fail", type(e).__name__)
        np_ = None
    REQ_NP.np = np_
    try:
        return answer_routed(t, context, np_)
    finally:
        REQ_NP.np = _V21_UNSET


def answer_routed(text, context, np_):
    t = text.strip()
    low = t.lower()
    active = np_active(np_)
    max_cards = conf()["max_cards"]
    # watchlist intents that the app failed to handle locally: never let the planner claim it changed the list
    li = list_intent(t)
    if li:
        log("list intent", li, t)
        return list_intent_answer(li, context)
    # VOI-27: projector / TV-box power voice commands (context-free fast path)
    pp = parse_projector_power(t)
    if pp:
        log("projector power route", pp, t)
        return execute_projector_power(pp)
    # 0a. questions about the video/film currently on screen («о чём этот ролик», «что это за фильм»)
    # VOI-26: history & media-specific resume queries go straight to Layer-2 agent with unified watch_history
    hist_resume = is_history_or_resume_query(t)
    # 0-ctl. VOI-21 Layer 1: player/volume commands (playback commands only while something plays or is paused)
    ctl = None if hist_resume else parse_control(t, active)
    if ctl:
        log("L1 control", ctl, "active=%s" % active, t)
        return execute_control(ctl)
    if is_about_current(t):
        log("now playing route", t)
        return about_current_media(t)
    # 0a'. «Расскажи про что ролик» / «про что фильм» / «что за ролик» (no «этот») — only while something plays
    if is_about_current_loose(t) and np_:
        log("now playing loose route", t)
        return about_current_media(t)
    # 0b. short follow-ups about the current item («кто ведущий?», «какого года этот фильм?») while something plays
    if is_current_followup(t) and np_:
        log("now playing follow-up route", t)
        return about_current_media(t)
    # 0c. «найди похожее на этот фильм»: replace the reference to the current item with its real title
    if re.search(r"\b(?:похож\w*\s+на|в стиле)\s+(?:этот|эту|это|этого)\b", _dnorm(t)):
        if np_:
            real = np_["title"]
            if not np_is_youtube(np_):
                real = np_clean_title(real)[0] or real
            t2 = re.sub(r"(похож\w*\s+на|в стиле)\s+(этот|эту|это|этого)(\s+(?:фильм\w*|сериал\w*|ролик\w*|видео|мультик\w*|кино))?",
                        lambda m: m.group(1) + " " + real, t, flags=re.I)
            if t2 != t:
                log("now playing similar route", t, "->", t2)
                t = t2
                low = t.lower()
    # 0. descriptive search (title forgotten): agent identifies the title, then the usual fast search
    if not hist_resume and is_descriptive(t):
        log("descriptive route", t)
        return descriptive_search(t, max_cards)
    # 1. YouTube
    if not hist_resume and YT_RE.search(t):
        latest = latest_intent(t)
        if latest:
            r = latest_answer(latest, max_cards, t)
            if r is not None:
                return r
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
    if not hist_resume and player_command_phrase(t):
        log("player command route", t)
        return PLAYER_CMD_REPLY, []
    # VOI-21: questions/conversation («а чем этот фильм», «пра что кинцо», «можешь чуток убавить звук») are not
    # titles: do not search them blindly in the apps, let the Layer-2 router decide.
    convo = is_conversational(t)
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
    if not hist_resume and not coll_phrase and not mood and not convo and (FILLER_RE.match(t) or len(words) <= 4):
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
    try:
        plan = run_agent(t, context, np_)
    except Exception as e:
        log("router fail", type(e).__name__, t)
        return "Не успел разобрать запрос, попробуйте сказать проще.", []
    if not isinstance(plan, dict):
        return "Не понял запрос.", []
    act = str(plan.get("action") or "").strip().lower()
    if act == "about_current":
        log("L2 router about_current", t)
        if not np_:
            return NP_NOTHING, []
        return about_current_media(str(plan.get("question") or "").strip() or t)
    if act == "resume":
        hist = plan.get("_hist") or get_apps_history()
        idx = plan.get("_idx")
        if idx is None:
            idx, _ = _history_index(hist)
        log("L2 router resume", plan.get("media"), plan.get("ids"), t)
        return build_resume_answer(plan, hist, idx, max_cards)
    if act == "control":
        c = router_control(plan)
        log("L2 router control", c, "active=%s" % active, t)
        if not c:
            return plan.get("reply") or "Не понял команду.", []
        if not active and c["cmd"] not in ("vol_up", "vol_down", "mute", "unmute"):
            return "Сейчас ничего не воспроизводится, управлять нечем.", []
        return execute_control(c)
    if act and not plan.get("kind"):
        plan["kind"] = {"search": "apps", "recommend": "tmdb_titles", "answer": "answer",
                       "open_app": "answer", "watchlist": "answer"}.get(act, act)
        if act == "search" and str(plan.get("source") or plan.get("type") or "").lower() in ("youtube", "yt"):
            plan["kind"] = "youtube"
        if act == "open_app" and not plan.get("reply"):
            plan["reply"] = "Эту команду выполняет само приложение voiceBot."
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
    CURRENT_JOB.text = text  # VOI-24: original phrase (latest/new intent for the YouTube HTML fallback)
    context = JOB_CONTEXT.get(job_id)
    try:
        reply, cards = answer(text, context) if context else answer(text)
        res = {"id": job_id, "status": "done", "text": reply, "cards": cards}
    except subprocess.TimeoutExpired:
        res = {"id": job_id, "status": "done", "text": "Не успел разобрать запрос, попробуйте сказать проще.", "cards": []}
    except YouTubeUnavailable:
        log("youtube unavailable", job_id, text)
        res = {"id": job_id, "status": "done", "text": YT_UNAVAILABLE, "cards": []}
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
    atexit.register(ACP.shutdown)
    atexit.register(NP_PREFETCHER.stop)
    signal.signal(signal.SIGTERM, _acp_on_signal)
    signal.signal(signal.SIGINT, _acp_on_signal)
    if c.get("use_acp", True):
        ACP.start_background()  # warm up the persistent cursor-agent acp process without blocking the server
    if c.get("prefetch", True):
        NP_PREFETCHER.start()  # VOI-22: background pre-fetch of now-playing facts
    srv.serve_forever()


if __name__ == "__main__":
    main()
