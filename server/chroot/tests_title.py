#!/usr/bin/env python3
"""Self-test for bridge 1.2.3: watchlist lookup «фильм <название>» with a misspelled title.
Run: python3 tests_title.py   (TMDB and VbSearch are mocked; no key needed)"""
import os, sys, unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import bridge  # noqa: E402

bridge.LOG = "/tmp/voicebot-bridge-test.log"
bridge.CONF_DIR = "/tmp/voicebot-test-conf"

ELI = {"id": 20504, "title": "Книга Илая", "original_title": "The Book of Eli", "release_date": "2010-01-14",
       "poster_path": "/eli.jpg", "vote_average": 6.9, "popularity": 20.0, "media_type": "movie"}
ELLA = {"id": 1, "title": "Заколдованная Элла", "original_title": "Ella Enchanted", "release_date": "2004-04-09",
        "poster_path": "/ella.jpg", "popularity": 10.0, "media_type": "movie"}


def film(title, year, app="Zona", url=None):
    return {"type": "film", "title": title, "subtitle": "%s · %d" % (app, year), "imageUrl": "https://img/%s.jpg" % title,
            "openUrl": url or "intent://x/%s#Intent;component=mobi.zona/.Main;end" % title}


class T(unittest.TestCase):
    def setUp(self):
        self.saved = {k: getattr(bridge, k) for k in ("apps_search", "tmdb", "run_agent")}
        self.app_calls, self.tmdb_calls = [], []
        self.providers = {}
        self.tmdb_results = {}

        def apps(query, apps=None, limit_per_app=6):
            self.app_calls.append(query)
            f = list(self.providers.get(bridge.norm(query), []))
            yt = [{"type": "youtube", "title": "yt " + query, "videoId": "abcdefghijk"}] if not f else []
            return f, yt, (["Zona"] if f else [])

        def tmdb(path, timeout=10, **p):
            self.tmdb_calls.append((path, p.get("query")))
            return {"results": list(self.tmdb_results.get((path, bridge.norm(p.get("query"))), []))}

        def agent(text, context=None):
            raise AssertionError("agent must not be called for a title lookup")

        bridge.apps_search, bridge.tmdb, bridge.run_agent = apps, tmdb, agent

    def tearDown(self):
        for k, v in self.saved.items():
            setattr(bridge, k, v)

    def test_prefix_split(self):
        self.assertEqual(bridge.split_type_prefix("фильм Книга эллая"), ("movie", "Книга эллая"))
        self.assertEqual(bridge.split_type_prefix("фильм или сериал Книгу илая"), (None, "Книгу илая"))
        self.assertEqual(bridge.split_type_prefix("сериал Во все тяжкие"), ("tv", "Во все тяжкие"))
        self.assertEqual(bridge.split_type_prefix("мультфильм Шрек"), ("movie", "Шрек"))
        self.assertEqual(bridge.split_type_prefix("Книга Илая"), (None, "Книга Илая"))
        self.assertEqual(bridge.split_type_prefix("фильм"), (None, "фильм"))

    def test_misspelled_prefixed_resolves_via_tmdb(self):
        self.providers[bridge.norm("Книга Илая")] = [film("Книга Илая", 2010), film("Колыбельная", 2010, "NUM")]
        self.tmdb_results[("search/movie", "книга эллая")] = [ELLA, ELI]
        reply, cards = bridge.answer("фильм Книга эллая")
        self.assertIn("Книга эллая", self.app_calls)
        self.assertNotIn("фильм Книга эллая", self.app_calls)
        self.assertIn("Книга Илая", self.app_calls)
        titles = [c["title"] for c in cards]
        self.assertEqual(titles[0], "Книга Илая")
        tmdb_cards = [c for c in cards if (c.get("openUrl") or "").startswith("seena://movie/20504")]
        self.assertTrue(tmdb_cards, cards)
        self.assertTrue(tmdb_cards[0]["subtitle"].startswith("2010"))
        self.assertIn("Книга Илая", reply)

    def test_app_lookup_phrase_film_or_series(self):
        self.providers[bridge.norm("Книга Илая")] = [film("Книга Илая", 2010)]
        self.tmdb_results[("search/multi", "книга эллая")] = [ELI]
        _, cards = bridge.answer("фильм или сериал Книга эллая")
        self.assertEqual(cards[0]["title"], "Книга Илая")

    def test_fuzzy_by_longest_word(self):
        self.providers[bridge.norm("Книга Илая")] = [film("Книга Илая", 2010)]
        self.tmdb_results[("search/movie", "книга")] = [ELLA, ELI]  # full phrase finds nothing
        _, cards = bridge.answer("фильм Книга эллая")
        self.assertIn(("search/movie", "книга"), self.tmdb_calls)
        self.assertEqual(cards[0]["title"], "Книга Илая")

    def test_exact_provider_hit_keeps_cards(self):
        self.providers[bridge.norm("Матрица")] = [film("Матрица", 1999)]
        reply, cards = bridge.answer("фильм Матрица")
        self.assertEqual([c["title"] for c in cards], ["Матрица"])
        self.assertFalse(self.app_calls[1:], self.app_calls)  # no re-query needed

    def test_tmdb_only_when_providers_empty(self):
        self.tmdb_results[("search/movie", "книга эллая")] = [ELI]
        _, cards = bridge.answer("фильм Книга эллая")
        self.assertEqual(len(cards), 1)
        self.assertEqual(cards[0]["openUrl"], "seena://movie/20504/movie")

    def test_low_similarity_not_accepted(self):
        self.tmdb_results[("search/movie", "книга эллая")] = [ELLA]
        self.tmdb_results[("search/movie", "книга")] = [ELLA]
        self.tmdb_results[("search/movie", "эллая")] = []
        saved = bridge.run_agent
        bridge.run_agent = lambda text, context=None: {"kind": "answer", "reply": "?"}
        try:
            reply, cards = bridge.answer("фильм Книга эллая")
        finally:
            bridge.run_agent = saved
        self.assertFalse(any((c.get("openUrl") or "").startswith("seena://movie/1/") for c in cards))

    def test_other_year_dropped(self):
        self.providers[bridge.norm("Книга Илая")] = [film("Книга Илая", 2010), film("Книга Илая", 1965, "NUM")]
        self.tmdb_results[("search/movie", "книга эллая")] = [ELI]
        _, cards = bridge.answer("фильм Книга эллая")
        self.assertFalse(any("1965" in (c.get("subtitle") or "") for c in cards))

    def test_plain_title_route_unchanged(self):
        self.providers[bridge.norm("Матрица")] = [film("Матрица", 1999)]
        reply, cards = bridge.answer("Матрица")
        self.assertEqual([c["title"] for c in cards], ["Матрица"])
        self.assertFalse(self.app_calls[1:], self.app_calls)  # no re-query needed


if __name__ == "__main__":
    unittest.main(verbosity=1)
