#!/usr/bin/env python3
"""Self-test for the descriptive ("не помню название") route in bridge.py.
Run: python3 tests_descriptive.py   (no cursor-agent / VbSearch / TMDB / yt-dlp needed: they are mocked)"""
import json, os, subprocess, sys, threading, time, unittest, urllib.request
from http.server import ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import bridge  # noqa: E402

bridge.LOG = "/tmp/voicebot-bridge-test.log"
bridge.CONF_DIR = "/tmp/voicebot-test-conf"  # never touch the real root-only config/key

POSITIVE = [
    "фильм где Киану киллер мстит за собаку",
    "Найди фильм про ограбление казино, не помню название",
    "как называется фильм про сон во сне",
    "как называется мультик про рыбку, которая потерялась",
    "тот фильм с Брюсом Уиллисом где он призрак",
    "ролик на ютубе, где кот падает в аквариум",
    "клип где девушка танцует под дождём",
    "мультик про крысу-повара",
    "сериал в котором мальчик попадает в изнанку",
    "видео где мужик чинит машину молотком",
    "забыл название фильма про парня который живёт один день снова и снова",
    "фильм, в котором человек застрял на Марсе",
    "не помню как называется сериал про химика который варит мет",
]
NEGATIVE = [
    "Матрица",
    "найди на ютубе смешных собак",
    "смешные собаки на ютубе",
    "лучшие фильмы 2026",
    "составь подборку лучших фильмов за этот год",
    "Открой матрицу",
    "открой лампу",
    "Интерстеллар",
    "найди фильм Матрица",
    "подборка лучших сериалов",
    "включи ютуб",
    "Джон Уик 4",
]


class TestDetect(unittest.TestCase):
    def test_positive(self):
        for p in POSITIVE:
            with self.subTest(p=p):
                self.assertTrue(bridge.is_descriptive(p))

    def test_negative(self):
        for p in NEGATIVE:
            with self.subTest(p=p):
                self.assertFalse(bridge.is_descriptive(p))

    def test_empty(self):
        self.assertFalse(bridge.is_descriptive(""))
        self.assertFalse(bridge.is_descriptive(None))


JW = {"kind": "film", "candidates": [
    {"title_ru": "Джон Уик", "title_orig": "John Wick", "year": 2014, "confidence": 0.93, "youtube_query": ""}]}
TWO = {"kind": "film", "candidates": [
    {"title_ru": "День сурка", "title_orig": "Groundhog Day", "year": 1993, "confidence": 0.55, "youtube_query": ""},
    {"title_ru": "Исходный код", "title_orig": "Source Code", "year": 2011, "confidence": 0.3, "youtube_query": ""},
    {"title_ru": "Палм-Спрингс", "title_orig": "Palm Springs", "year": 2020, "confidence": 0.1, "youtube_query": ""},
    {"title_ru": "Лишний", "confidence": 0.05}]}


class TestParser(unittest.TestCase):
    def test_plain(self):
        r = bridge.parse_descriptive(json.dumps(JW, ensure_ascii=False))
        self.assertEqual(r["kind"], "film")
        self.assertEqual(r["candidates"][0]["title_ru"], "Джон Уик")
        self.assertEqual(r["candidates"][0]["year"], 2014)

    def test_fenced(self):
        out = "\u0060\u0060\u0060json\n" + json.dumps(JW, ensure_ascii=False) + "\n\u0060\u0060\u0060"
        self.assertEqual(bridge.parse_descriptive(out)["candidates"][0]["title_orig"], "John Wick")

    def test_prose_around(self):
        out = 'Вот ответ: {"kind":"cartoon","candidates":[{"title_ru":"Рататуй","title_orig":"Ratatouille",' \
              '"year":"2007","confidence":"0.9"}]} Надеюсь, помог.'
        r = bridge.parse_descriptive(out)
        self.assertEqual(r["kind"], "cartoon")
        self.assertEqual(r["candidates"][0]["year"], 2007)
        self.assertAlmostEqual(r["candidates"][0]["confidence"], 0.9)

    def test_braces_in_strings(self):
        out = "Ответ: " + json.dumps({"kind": "youtube", "candidates": [{"title_ru": "Кот {смешной}", "youtube_query": "q"}]}, ensure_ascii=False) + " (готово)"
        r = bridge.parse_descriptive(out)
        self.assertEqual(r["candidates"][0]["title_ru"], "Кот {смешной}")

    def test_max_three_and_aliases(self):
        r = bridge.parse_descriptive(json.dumps(TWO, ensure_ascii=False))
        self.assertEqual(len(r["candidates"]), 3)
        self.assertEqual(bridge.parse_descriptive('{"kind":"movie","candidates":["Матрица"]}')["kind"], "film")
        self.assertEqual(bridge.parse_descriptive('{"kind":"tv","candidates":[]}')["kind"], "series")

    def test_bad(self):
        for bad in ["", "не знаю", "{broken json", None]:
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    bridge.parse_descriptive(bad)


CALLS = {"agent": [], "apps": [], "yt": [], "tmdb": []}


def fake_apps(query, apps=None, limit_per_app=6):
    CALLS["apps"].append(query)
    db = {
        "Матрица": ([{"type": "film", "title": "Матрица", "subtitle": "Seena", "imageUrl": "m.jpg", "openUrl": "x"}], [], ["Seena"]),
        "Джон Уик": ([{"type": "film", "title": "Джон Уик", "subtitle": "Seena · 2014", "imageUrl": None,
                      "openUrl": "seena://movie/245891/movie"},
                     {"type": "film", "title": "Джон Уик", "subtitle": "Zona · 2014", "imageUrl": "z.jpg",
                      "openUrl": "intent:zona"}], [], ["Seena", "Zona"]),
        "День сурка": ([{"type": "film", "title": "День сурка", "subtitle": "NUM", "imageUrl": "d.jpg",
                         "openUrl": "intent:num"}], [], ["NUM"]),
    }
    return db.get(query, ([], [], []))


def fake_tmdb(title, year=None, kind="movie"):
    CALLS["tmdb"].append(title)
    if title in ("Джон Уик", "John Wick"):
        return {"type": "film", "title": "Джон Уик", "subtitle": "2014 · ★ 7.4", "imageUrl": "poster.jpg",
                "openUrl": "seena://movie/245891/movie"}
    if title == "Исходный код":
        return {"type": "film", "title": "Исходный код", "subtitle": "2011", "imageUrl": "s.jpg",
                "openUrl": "seena://movie/1/movie"}
    return None


def fake_youtube(query, n=10):
    CALLS["yt"].append(query)
    return [{"type": "youtube", "title": "Кот падает в аквариум", "subtitle": "Cats", "imageUrl": "t.jpg",
             "openUrl": "https://www.youtube.com/watch?v=abc123", "videoId": "abc123"}]


AGENT_OUT = {"value": ""}


def fake_agent(prompt, timeout):
    CALLS["agent"].append((prompt, timeout))
    return AGENT_OUT["value"]


class Base(unittest.TestCase):
    def setUp(self):
        for v in CALLS.values():
            v.clear()
        self.saved = {k: getattr(bridge, k) for k in ("apps_search", "tmdb_lookup", "youtube", "run_agent_raw")}
        bridge.apps_search, bridge.tmdb_lookup = fake_apps, fake_tmdb
        bridge.youtube, bridge.run_agent_raw = fake_youtube, fake_agent

    def tearDown(self):
        for k, v in self.saved.items():
            setattr(bridge, k, v)


class TestRoute(Base):
    def test_film_single(self):
        AGENT_OUT["value"] = "\u0060\u0060\u0060json\n" + json.dumps(JW, ensure_ascii=False) + "\n\u0060\u0060\u0060"
        reply, cards = bridge.answer("фильм где Киану киллер мстит за собаку")
        self.assertEqual(reply, "Похоже, это «Джон Уик» (2014). Нашёл в: Seena, Zona.")
        self.assertEqual(len(cards), 2)
        self.assertEqual(cards[0]["imageUrl"], "poster.jpg")  # poster filled from TMDB
        self.assertEqual(CALLS["apps"], ["Джон Уик"])
        self.assertEqual(len(CALLS["agent"]), 1)
        self.assertEqual(CALLS["agent"][0][1], 30)
        self.assertIn("фильм где Киану", CALLS["agent"][0][0])

    def test_film_multi(self):
        AGENT_OUT["value"] = json.dumps(TWO, ensure_ascii=False)
        reply, cards = bridge.answer("фильм про парня который проживает один день снова, не помню название")
        self.assertTrue(reply.startswith("Возможно: «День сурка» (1993), «Исходный код» (2011), «Палм-Спрингс» (2020)."), reply)
        calls = CALLS["apps"]
        # parallel candidates may interleave, so compare the set of calls, not the global order
        self.assertEqual(set(calls), {"День сурка", "Исходный код", "Source Code"})  # 2nd candidate searched, with orig-title fallback
        self.assertEqual(len(calls), 3)
        self.assertLess(calls.index("Исходный код"), calls.index("Source Code"))  # Russian name before fallback, per candidate
        self.assertEqual([c["title"] for c in cards], ["День сурка", "Исходный код"])  # TMDB fallback card for 2nd

    def test_youtube(self):
        AGENT_OUT["value"] = json.dumps({"kind": "youtube", "candidates": [
            {"title_ru": "", "youtube_query": "кот падает в аквариум", "confidence": 0.8}]}, ensure_ascii=False)
        reply, cards = bridge.answer("ролик на ютубе, где кот падает в аквариум")
        self.assertEqual(CALLS["yt"], ["кот падает в аквариум"])
        self.assertEqual(cards[0]["type"], "youtube")
        self.assertEqual(CALLS["apps"], [])

    def test_no_candidates(self):
        AGENT_OUT["value"] = '{"kind":"film","candidates":[]}'
        reply, cards = bridge.answer("фильм где что-то непонятное происходит совсем")
        self.assertIn("Не смог вспомнить", reply)
        self.assertEqual(cards, [])

    def test_existing_routes_untouched(self):
        bridge.answer("Матрица")
        self.assertEqual(CALLS["agent"], [])
        self.assertIn("Матрица", CALLS["apps"])
        bridge.answer("найди на ютубе смешных собак")
        self.assertEqual(CALLS["yt"], ["смешных собак"])
        self.assertEqual(CALLS["agent"], [])


class TestHttpProgress(Base):
    def test_pending_progress_and_done(self):
        gate = threading.Event()

        def slow_agent(prompt, timeout):
            gate.wait(5)
            return json.dumps(JW, ensure_ascii=False)
        bridge.run_agent_raw = slow_agent
        srv = ThreadingHTTPServer(("127.0.0.1", 0), bridge.H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        base = "http://127.0.0.1:%d" % srv.server_address[1]
        try:
            req = urllib.request.Request(base + "/v1/messages", data=json.dumps(
                {"id": "t-desc-1", "text": "фильм где Киану киллер мстит за собаку"}).encode(), method="POST")
            first = json.loads(urllib.request.urlopen(req, timeout=10).read())
            self.assertEqual(first["status"], "pending")
            time.sleep(0.3)
            mid = json.loads(urllib.request.urlopen(base + "/v1/messages/t-desc-1", timeout=5).read())
            self.assertEqual(mid["status"], "pending")
            self.assertEqual(mid.get("text"), "Вспоминаю название…")
            gate.set()
            for _ in range(50):
                done = json.loads(urllib.request.urlopen(base + "/v1/messages/t-desc-1", timeout=5).read())
                if done["status"] != "pending":
                    break
                time.sleep(0.1)
            self.assertEqual(done["status"], "done")
            self.assertIn("Джон Уик", done["text"])
            self.assertEqual(len(done["cards"]), 2)
        finally:
            srv.shutdown()


if __name__ == "__main__":
    unittest.main(verbosity=2)


class TestOtherYear(Base):
    def test_descriptive_drops_same_title_other_year(self):
        AGENT_OUT["value"] = json.dumps({"kind": "film", "candidates": [
            {"title_ru": "Марсианин", "title_orig": "The Martian", "year": 2015, "confidence": 0.95,
             "youtube_query": ""}]}, ensure_ascii=False)
        saved = bridge.apps_search, bridge.tmdb_lookup

        def apps(query, apps=None, limit_per_app=6):
            CALLS["apps"].append(query)
            if query != "Марсианин":
                return [], [], []
            return ([{"type": "film", "title": "Марсианин", "subtitle": "Zona · 1965", "imageUrl": None, "openUrl": "z1965"},
                     {"type": "film", "title": "Марсианин", "subtitle": "Seena · 2015 · Фильм", "imageUrl": "s.jpg", "openUrl": "s2015"},
                     {"type": "film", "title": "Марсианин", "subtitle": "Zona · 2015", "imageUrl": "z.jpg", "openUrl": "z2015"},
                     {"type": "film", "title": "Марсианин", "subtitle": "LazyMedia · ZONA", "imageUrl": "l.jpg", "openUrl": "l"}],
                    [], ["Zona", "Seena"])

        def tmdb(title, year=None, kind="movie"):
            CALLS["tmdb"].append(title)
            return {"type": "film", "title": "Марсианин", "subtitle": "2015 · ★ 7.8", "imageUrl": "p.jpg", "openUrl": "t"}
        bridge.apps_search, bridge.tmdb_lookup = apps, tmdb
        try:
            reply, cards = bridge.answer("фильм где мужик застрял на марсе и выращивал картошку")
        finally:
            bridge.apps_search, bridge.tmdb_lookup = saved
        self.assertIn("(2015)", reply)
        self.assertEqual([c["openUrl"] for c in cards], ["s2015", "z2015", "l"])

    def test_descriptive_keeps_cards_when_all_other_year(self):
        AGENT_OUT["value"] = json.dumps({"kind": "film", "candidates": [
            {"title_ru": "Марсианин", "title_orig": "The Martian", "year": 2015, "confidence": 0.95,
             "youtube_query": ""}]}, ensure_ascii=False)
        saved = bridge.apps_search

        def apps(query, apps=None, limit_per_app=6):
            return ([{"type": "film", "title": "Марсианин", "subtitle": "Zona · 1965", "imageUrl": None, "openUrl": "z1965"}],
                    [], ["Zona"])
        bridge.apps_search = apps
        try:
            reply, cards = bridge.answer("фильм где мужик застрял на марсе и выращивал картошку")
        finally:
            bridge.apps_search = saved
        self.assertEqual([c["openUrl"] for c in cards], ["z1965"])
