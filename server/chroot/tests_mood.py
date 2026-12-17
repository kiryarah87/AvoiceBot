#!/usr/bin/env python3
"""Self-test for bridge 1.2.0: mood/recommendation route, GET /v1/tv/status, optional POST context.
Run: python3 tests_mood.py   (TMDB HTTP, cursor-agent, VbSearch and yt-dlp are mocked; no key needed)"""
import datetime, json, os, sys, threading, time, unittest, urllib.error, urllib.parse, urllib.request
from http.server import ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import bridge  # noqa: E402

bridge.LOG = "/tmp/voicebot-bridge-test.log"
bridge.CONF_DIR = "/tmp/voicebot-test-conf"
FENCE = "\u0060" * 3
TODAY = datetime.date.today()
CUTOFF = TODAY.replace(year=TODAY.year - 3).isoformat()


def movie(i, title=None, year=2019, q="WEB-DL", **kw):
    m = {"id": i, "title": title or "Фильм %d" % i, "release_date": "%d-05-01" % year, "vote_average": 7.2,
         "poster_path": "/p%d.jpg" % i, "release_quality": q}
    m.update(kw)
    return m


class FakeTmdb:
    def __init__(self):
        self.calls = []
        self.discover = [movie(i) for i in range(1, 15)]
        self.tv = {}
        self.fail = set()
        self.delay = 0
        self.active = 0
        self.max_active = 0
        self.lock = threading.Lock()
        self.search = {}
        self.recs = {}

    def __call__(self, path, timeout=10, **params):
        self.calls.append((path, timeout, dict(params)))
        if path.startswith("tv/") and path.count("/") == 1:
            tid = int(path.split("/")[1])
            with self.lock:
                self.active += 1
                self.max_active = max(self.max_active, self.active)
            try:
                time.sleep(self.delay)
                if tid in self.fail:
                    raise OSError("boom")
                return self.tv.get(tid, {"name": "Сериал %d" % tid, "status": "Returning Series"})
            finally:
                with self.lock:
                    self.active -= 1
        if path.startswith("discover/"):
            return {"results": list(self.discover), "total_pages": 1}
        if path.startswith("search/"):
            return {"results": self.search.get((path.split("/")[1], params.get("query")), [])}
        if path.endswith("/recommendations"):
            return {"results": self.recs.get(path, []), "total_pages": 1}
        raise AssertionError("unexpected TMDB path " + path)


class Base(unittest.TestCase):
    def setUp(self):
        self.fake = FakeTmdb()
        self.saved = {k: getattr(bridge, k) for k in ("tmdb", "run_agent_raw", "run_agent", "apps_search", "youtube")}
        bridge.tmdb = self.fake
        self.agent_calls = []
        self.planner_calls = []
        self.apps_calls = []
        self.agent_out = '{"items":[]}'

        def agent(prompt, timeout):
            self.agent_calls.append((prompt, timeout))
            return self.agent_out

        def planner(text):
            self.planner_calls.append(text)
            return {"kind": "answer", "reply": "planner"}

        def apps(q, apps=None, limit_per_app=6):
            self.apps_calls.append(q)
            return [], [], []
        bridge.run_agent_raw, bridge.run_agent, bridge.apps_search = agent, planner, apps
        bridge.youtube = lambda q, n=10: []
        bridge.TV_STATUS_CACHE.clear()

    def tearDown(self):
        for k, v in self.saved.items():
            setattr(bridge, k, v)

    def discover_params(self):
        ds = [c for c in self.fake.calls if c[0].startswith("discover/")]
        self.assertTrue(ds, "discover was not called")
        return ds[0][0], ds[0][2]


PHRASES = [
    ("что-нибудь лёгкое на полтора часа", {"genres": [35], "runtime_lte": 100, "kind": "movie", "light": True}),
    ("посоветуй комедию на вечер", {"genres": [35], "runtime_lte": None, "evening": True}),
    ("хочу что-то как Интерстеллар, только посвежее", {"like": "интерстеллар", "fresh": "new"}),
    ("что посмотреть с женой, чтобы не скучно", {"genres": [10749, 35]}),
    ("мрачный триллер на вечер", {"genres": [53, 80]}),
    ("подбери мультфильм для всей семьи", {"genres": [10751, 16]}),
    ("что-нибудь доброе", {"genres": [10751]}),
    ("страшное на ночь", {"genres": [27]}),
    ("что-нибудь короткое весёлое", {"genres": [35], "runtime_lte": 95}),
    ("посоветуй что-нибудь романтичное", {"genres": [10749, 35]}),
    ("хочу что-нибудь умное, чтобы подумать", {"genres": [18, 878]}),
    ("подбери боевик посвежее", {"genres": [28], "fresh": "new"}),
    ("посоветуй старую комедию", {"genres": [35], "fresh": "old"}),
    ("посоветуй сериал как Во все тяжкие", {"kind": "tv", "like": "во все тяжкие"}),
    ("что-нибудь посмотреть на вечер", {"genres": [], "runtime_lte": None, "like": None}),
]
NOT_MOOD = ["Матрица", "найди фильм Матрица", "Джон Уик 4", "лучшие фильмы 2026",
            "составь подборку лучших фильмов за этот год", "подборка лучших сериалов", "найди на ютубе смешных собак",
            "смешные собаки на ютубе", "Интерстеллар", "открой лампу"]


class TestExtract(unittest.TestCase):
    def test_phrases(self):
        self.assertGreaterEqual(len(PHRASES), 12)
        for p, exp in PHRASES:
            with self.subTest(p=p):
                r = bridge.extract_mood(p)
                self.assertIsNotNone(r, p)
                for k, v in exp.items():
                    self.assertEqual(r[k], v, "%s: %s" % (p, k))

    def test_not_mood(self):
        for p in NOT_MOOD:
            with self.subTest(p=p):
                self.assertFalse(bridge.is_mood(p) and not bridge.coll_phrase_best(p.lower()), p)

    def test_replies(self):
        self.assertEqual(bridge.mood_reply(bridge.extract_mood("что-нибудь лёгкое на полтора часа")),
                         "Подобрал лёгкие комедии до 1 ч 40 мин:")
        self.assertEqual(bridge.mood_reply(bridge.extract_mood("хочу что-то как Интерстеллар, только посвежее"), "Интерстеллар"),
                         "Похожее на «Интерстеллар», посвежее:")


class TestMoodRoute(Base):
    def test_light_short(self):
        reply, cards = bridge.answer("что-нибудь лёгкое на полтора часа")
        self.assertEqual(reply, "Подобрал лёгкие комедии до 1 ч 40 мин:")
        path, p = self.discover_params()
        self.assertEqual(path, "discover/movie")
        self.assertEqual(p["with_genres"], "35")
        self.assertEqual(p["with_runtime.lte"], 100)
        self.assertEqual(p["sort_by"], "popularity.desc")
        self.assertEqual(p["vote_count.gte"], 300)
        self.assertEqual(p["vote_average.gte"], 6.5)
        self.assertEqual(p["region"], "RU")
        self.assertEqual(len(cards), 8)
        self.assertEqual(self.agent_calls + self.planner_calls, [])

    def test_card_shape_same_as_collection(self):
        _, cards = bridge.answer("посоветуй комедию на вечер")
        c = cards[0]
        self.assertEqual(set(c), {"type", "title", "subtitle", "imageUrl", "openUrl"})
        self.assertEqual(c["type"], "film")
        self.assertEqual(c["subtitle"], "2019 · ★ 7.2 · WEB-DL")
        self.assertEqual(c["openUrl"], "seena://movie/1/movie")
        self.assertTrue(c["imageUrl"].endswith("/p1.jpg"))
        _, p = self.discover_params()
        self.assertNotIn("with_runtime.lte", p)

    def test_family_cartoon_and(self):
        reply, _ = bridge.answer("подбери мультфильм для всей семьи")
        _, p = self.discover_params()
        self.assertEqual(p["with_genres"], "10751,16")
        self.assertTrue(reply.startswith("Подобрал мультфильмы"), reply)

    def test_fresh_and_old(self):
        bridge.answer("подбери боевик посвежее")
        _, p = self.discover_params()
        self.assertEqual(p["primary_release_date.gte"], CUTOFF)
        self.fake.calls.clear()
        bridge.answer("посоветуй старую комедию")
        _, p = self.discover_params()
        self.assertEqual(p["primary_release_date.lte"], "2000-12-31")

    def test_filters_quality_poster_and_context(self):
        self.fake.discover = [movie(1), movie(2, q="CAMRip"), movie(3, poster_path=None), movie(4), movie(5)] + \
            [movie(i) for i in range(6, 14)]
        ctx = bridge.normalize_context({"watched": [{"tmdb_id": 1, "kind": "movie", "title": "Фильм 1"}],
                                        "watchlist": [{"tmdb_id": "5", "kind": "movie", "title": "Фильм 5"}]})
        _, cards = bridge.answer("страшное на ночь", ctx)
        ids = [bridge._card_id(c) for c in cards]
        self.assertNotIn(1, ids)
        self.assertNotIn(5, ids)
        self.assertNotIn(2, ids)
        self.assertNotIn(3, ids)
        self.assertEqual(len(cards), 8)

    def test_like(self):
        self.fake.search[("movie", "интерстеллар")] = [{"id": 157336, "title": "Интерстеллар"}]
        self.fake.recs["movie/157336/recommendations"] = [
            movie(157336, "Интерстеллар", 2014), movie(20, "Старый", 1999), movie(21, "Новый", TODAY.year - 1),
            movie(22, "Свежий", TODAY.year - 2), movie(23, "Позавчерашний", TODAY.year - 5)]
        reply, cards = bridge.answer("хочу что-то как Интерстеллар, только посвежее")
        self.assertEqual(reply, "Похожее на «Интерстеллар», посвежее:")
        self.assertEqual([c["title"] for c in cards], ["Новый", "Свежий"])
        self.assertEqual(self.agent_calls, [])

    def test_like_falls_back_to_tv(self):
        self.fake.search[("tv", "во все тяжкие")] = [{"id": 1396, "name": "Во все тяжкие"}]
        self.fake.recs["tv/1396/recommendations"] = [dict(movie(30, year=2015), title=None, name="Лучше звоните Солу",
                                                          release_date=None, first_air_date="2015-02-08")]
        reply, cards = bridge.answer("посоветуй сериал как Во все тяжкие")
        self.assertEqual(reply, "Похожее на «Во все тяжкие»:")
        self.assertEqual(cards[0]["openUrl"], "seena://tv/30/tv")
        paths = [c[0] for c in self.fake.calls]
        self.assertEqual(paths[0], "search/tv")

    def test_series_discover(self):
        bridge.answer("посоветуй мрачный сериал на вечер")
        path, p = self.discover_params()
        self.assertEqual(path, "discover/tv")
        self.assertEqual(p["with_genres"], "9648|80")  # TV: thriller 53 -> 9648, crime 80 stays
        self.assertNotIn("with_release_type", p)

    def test_agent_fallback(self):
        self.agent_out = FENCE + 'json\n' + json.dumps({"items": [
            {"title": "Фильм %d" % i, "year": 2020, "type": "movie"} for i in range(1, 10)],
            "reply": "Вот что подойдёт на вечер:"}, ensure_ascii=False) + '\n' + FENCE
        search = {("movie", "Фильм %d" % i): [movie(100 + i, "Фильм %d" % i)] for i in range(1, 10)}
        orig = bridge.tmdb_titles

        def titles(items, limit=12):
            out = []
            for it in items[:limit]:
                r = search.get(("movie", it["title"]))
                if r:
                    out.append(bridge.film_card(r[0]))
            return out
        bridge.tmdb_titles = titles
        try:
            ctx = bridge.normalize_context({"watched": [{"tmdb_id": 101, "title": "Фильм 1"}],
                                            "watchlist": [{"tmdb_id": 102, "title": "В списке"}]})
            reply, cards = bridge.answer("что-нибудь посмотреть на вечер", ctx)
        finally:
            bridge.tmdb_titles = orig
        self.assertEqual(len(self.agent_calls), 1)
        self.assertEqual(self.agent_calls[0][1], 60)
        self.assertIn("Фильм 1", self.agent_calls[0][0])
        self.assertIn("В списке", self.agent_calls[0][0])
        self.assertEqual(reply, "Вот что подойдёт на вечер:")
        self.assertNotIn(101, [bridge._card_id(c) for c in cards])
        self.assertLessEqual(len(cards), 8)
        self.assertEqual(self.planner_calls, [])

    def test_existing_routes_keep_priority(self):
        bridge.answer("найди на ютубе смешных собак")
        bridge.apps_search = lambda q, apps=None, limit_per_app=6: (
            [{"type": "film", "title": "Матрица", "subtitle": "Seena", "imageUrl": None, "openUrl": "x"}], [], ["Seena"])
        reply, _ = bridge.answer("Матрица")
        self.assertIn("Матрица", reply)
        saved = bridge.tmdb_collection
        bridge.tmdb_collection = lambda **kw: [{"type": "film", "title": "К"}]
        try:
            reply, _ = bridge.answer("лучшие фильмы 2026")
            self.assertTrue(reply.startswith("Лучшее из"), reply)
            reply, _ = bridge.answer("подборка комедий")
            self.assertTrue(reply.startswith("Лучшее из"), reply)
        finally:
            bridge.tmdb_collection = saved
        self.assertFalse(any(c[0].startswith("discover/") and c[2].get("vote_average.gte") == 6.5 for c in self.fake.calls))
        self.assertEqual(self.agent_calls, [])

    def test_short_mood_not_swallowed_by_title_search(self):
        bridge.apps_search = lambda q, apps=None, limit_per_app=6: (
            [{"type": "film", "title": "Что-нибудь доброе", "subtitle": "Seena", "imageUrl": None, "openUrl": "x"}], [], ["Seena"])
        reply, cards = bridge.answer("что-нибудь доброе")
        self.assertEqual(reply, "Подобрал добрые семейные фильмы:")
        self.assertEqual(self.apps_calls, [])


TV = {
    1396: {"name": "Во все тяжкие", "status": "Ended",
           "last_episode_to_air": {"season_number": 5, "episode_number": 16, "air_date": "2013-09-29", "name": "Фелина"},
           "next_episode_to_air": None},
    66732: {"name": "Очень странные дела", "status": "Ended",
            "last_episode_to_air": {"season_number": 5, "episode_number": 8, "air_date": "2025-12-31", "name": "Финал"},
            "next_episode_to_air": {"season_number": 6, "episode_number": 1, "air_date": "2027-01-01", "name": ""}},
}


class Server:
    def __enter__(self):
        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), bridge.H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.base = "http://127.0.0.1:%d" % self.srv.server_address[1]
        return self

    def __exit__(self, *a):
        self.srv.shutdown()
        self.srv.server_close()

    def get(self, path):
        try:
            with urllib.request.urlopen(self.base + path, timeout=10) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def post(self, obj):
        req = urllib.request.Request(self.base + "/v1/messages", data=json.dumps(obj, ensure_ascii=False).encode(), method="POST")
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())


class TestTvStatus(Base):
    def test_shape_and_cache(self):
        self.fake.tv = TV
        with Server() as s:
            code, d = s.get("/v1/tv/status?ids=1396,66732")
            self.assertEqual(code, 200)
            self.assertEqual(d, {"items": [
                {"tmdb_id": 1396, "name": "Во все тяжкие", "status": "Ended",
                 "last_episode": {"season": 5, "episode": 16, "air_date": "2013-09-29", "name": "Фелина"},
                 "next_episode": None},
                {"tmdb_id": 66732, "name": "Очень странные дела", "status": "Ended",
                 "last_episode": {"season": 5, "episode": 8, "air_date": "2025-12-31", "name": "Финал"},
                 "next_episode": {"season": 6, "episode": 1, "air_date": "2027-01-01", "name": ""}}]})
            n = len(self.fake.calls)
            code, d2 = s.get("/v1/tv/status?ids=66732,1396")
            self.assertEqual(len(self.fake.calls), n)  # served from cache
            self.assertEqual([i["tmdb_id"] for i in d2["items"]], [66732, 1396])
        self.assertTrue(all(c[1] == 6 for c in self.fake.calls))
        self.assertTrue(all(c[0].startswith("tv/") for c in self.fake.calls))
        bridge.tv_status_one(1396, now=time.time() + 6 * 3600 + 1)  # cache expires after 6 h
        self.assertEqual(len(self.fake.calls), n + 1)

    def test_failed_ids_skipped(self):
        self.fake.tv = TV
        self.fake.fail = {42}
        with Server() as s:
            code, d = s.get("/v1/tv/status?ids=1396,42,66732")
        self.assertEqual(code, 200)
        self.assertEqual([i["tmdb_id"] for i in d["items"]], [1396, 66732])
        self.assertEqual(d["errors"], [42])
        self.assertNotIn(42, bridge.TV_STATUS_CACHE)

    def test_parallel_and_limits(self):
        self.fake.delay = 0.1
        with Server() as s:
            t0 = time.time()
            code, d = s.get("/v1/tv/status?ids=" + ",".join(str(i) for i in range(100, 112)))
            dt = time.time() - t0
            self.assertEqual(len(d["items"]), 12)
            self.assertLessEqual(self.fake.max_active, 6)
            self.assertGreaterEqual(self.fake.max_active, 2)
            self.assertLess(dt, 0.9)
            self.assertEqual(s.get("/v1/tv/status?ids=" + ",".join(str(i) for i in range(51)))[0], 400)
            self.assertEqual(s.get("/v1/tv/status?ids=1,abc")[0], 400)
            self.assertEqual(s.get("/v1/tv/status")[1], {"items": []})


class TestContext(Base):
    def test_context_stored_and_used(self):
        seen = {}

        def mood(text, ctx=None):
            seen["ctx"] = ctx
            return "ok:", []
        saved = bridge.mood_search
        bridge.mood_search = mood
        try:
            with Server() as s:
                code, d = s.post({"id": "ctx-1", "text": "страшное на ночь", "locale": "ru", "unknown": 1,
                                  "context": {"watched": [{"tmdb_id": 7, "kind": "movie", "title": "Семь", "extra": True}],
                                              "watchlist": [{"tmdb_id": 8, "title": "Восемь"}],
                                              "recent_titles": ["Девять"], "whatever": {"a": 1}}})
                self.assertEqual(code, 200)
                for _ in range(50):
                    if "ctx" in seen:
                        break
                    time.sleep(0.05)
                self.assertEqual(seen["ctx"], {"watched": [{"tmdb_id": 7, "kind": "movie", "title": "Семь"}],
                                               "watchlist": [{"tmdb_id": 8, "title": "Восемь"}],
                                               "recent_titles": [{"title": "Девять"}]})
                self.assertEqual(bridge.JOB_CONTEXT.get("ctx-1"), seen["ctx"])
                _, job = s.get("/v1/messages/ctx-1")
                self.assertNotIn("context", job)
                self.assertNotIn("watched", job)
                for i, bad in enumerate(["строка", 5, [], {"watched": "x"}, {"watched": [None, 3]}]):
                    code, d = s.post({"id": "ctx-bad-%d" % i, "text": "Матрица", "context": bad})
                    self.assertEqual(code, 200, bad)
                code, d = s.post({"id": "ctx-none", "text": "Матрица"})
                self.assertEqual(code, 200)
                self.assertNotIn("ctx-none", bridge.JOB_CONTEXT)
        finally:
            bridge.mood_search = saved

    def test_normalize(self):
        self.assertIsNone(bridge.normalize_context(None))
        self.assertIsNone(bridge.normalize_context({}))
        self.assertIsNone(bridge.normalize_context({"foo": []}))
        self.assertEqual(bridge.context_ids({"watched": [{"tmdb_id": 1}], "watchlist": [{"tmdb_id": 2}, {"title": "x"}],
                                             "recent_titles": [{"tmdb_id": 3}]}), {1, 2})


if __name__ == "__main__":
    unittest.main(verbosity=2)
