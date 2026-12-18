#!/usr/bin/env python3
"""Self-test for the 1.2.5 server-side bridge fixes: player-command backstop, list removal phrases,
English titles -> Russian via TMDB. TMDB and VbSearch are mocked; no key needed.
Run: python3 tests_server125.py"""
import os, sys, unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import bridge  # noqa: E402

bridge.LOG = "/tmp/voicebot-bridge-test.log"
bridge.CONF_DIR = "/tmp/voicebot-test-conf"

INTERSTELLAR_EN = {"id": 157336, "title": "Интерстеллар", "original_title": "Interstellar", "release_date": "2014-11-05",
                   "popularity": 150.0, "media_type": "movie"}
INTERSTELLAR_2018 = {"id": 9, "title": "Interstellar", "original_title": "Interstellar Ella", "release_date": "2018-01-01",
                     "popularity": 2.0, "media_type": "movie"}
MATRIX_DOC = {"id": 10, "title": "Interstellar Wars", "original_title": "Interstellar Wars", "popularity": 1.0,
              "media_type": "movie"}


class Base(unittest.TestCase):
    def setUp(self):
        self.apps_calls, self.agent_calls, self.tmdb_calls = [], [], []
        self.saved = {k: getattr(bridge, k) for k in ("apps_search", "run_agent", "youtube", "_tmdb_candidates",
                                                        "title_lookup", "resolve_title_tmdb")}
        outer = self

        def fake_apps(q, *a, **k):
            outer.apps_calls.append(q)
            if q == "Интерстеллар":
                return ([{"type": "film", "title": "Интерстеллар", "subtitle": "Seena · 2014", "openUrl": "x"}], [], ["Seena", "Zona"])
            return ([{"type": "film", "title": q, "subtitle": "Zona", "openUrl": "x"}], [], ["Zona"])

        def fake_agent(*a, **k):
            outer.agent_calls.append(a)
            return {"kind": "chat", "reply": "agent"}

        def fake_cands(query, kind=None):
            outer.tmdb_calls.append(query)
            table = {"interstellar": [INTERSTELLAR_2018, INTERSTELLAR_EN],
                     "the matrix": [{"id": 603, "title": "Матрица", "original_title": "The Matrix", "popularity": 90.0,
                                     "media_type": "movie"}]}
            return list(table.get(query.lower(), []))

        bridge.apps_search = fake_apps
        bridge.run_agent = fake_agent
        bridge.youtube = lambda q, n: []
        bridge._tmdb_candidates = fake_cands
        bridge.title_lookup = lambda q, n: None
        bridge.resolve_title_tmdb = lambda t, k=None: (None, 0.0)

    def tearDown(self):
        for k, v in self.saved.items():
            setattr(bridge, k, v)


class TestPlayerCommands(Base):
    PHRASES = ["продолжить просмотр", "продолжить смотреть", "продолжи просмотр", "продолжи смотреть", "продолжи",
               "Продолжить просмотр.", "пауза", "поставь на паузу", "стоп", "останови", "громче", "погромче",
               "сделай погромче", "тише", "потише", "сделай потише", "сделай звук потише", "прибавь звук",
               "перемотай на 10 минут вперёд", "перемотай назад на 30 секунд", "промотай вперед",
               "следующая серия", "играй дальше", "Play", "пожалуйста продолжи просмотр"]

    def test_detected(self):
        for p in self.PHRASES:
            with self.subTest(p=p):
                self.assertTrue(bridge.player_command_phrase(p), p)

    def test_not_detected(self):
        for p in ["фильм Интерстеллар", "продолжи смотреть матрицу", "лучшие комедии", "Матрица",
                  "посоветуй комедию на вечер", "останови поиск фильмов", "включи звук дождя для сна",
                  "найди на ютубе смешные ролики про собак", ""]:
            with self.subTest(p=p):
                self.assertFalse(bridge.player_command_phrase(p), p)

    def test_answer_no_cards_and_no_search(self):
        for p in ["продолжить просмотр", "продолжить смотреть", "сделай погромче", "перемотай на 10 минут вперёд", "стоп"]:
            with self.subTest(p=p):
                reply, cards = bridge.answer(p)
                self.assertEqual(cards, [])
                self.assertEqual(reply, bridge.PLAYER_CMD_REPLY)
        self.assertEqual(self.apps_calls, [])
        self.assertEqual(self.agent_calls, [])


class TestListRemove(Base):
    def test_remove_variants(self):
        for p in ["удали фильм Книга Илая", "удали из вишлиста книгу Илая", "убери Книгу Илая из списка",
                  "удали сериал Во все тяжкие", "убери фильм Дюна"]:
            with self.subTest(p=p):
                self.assertEqual(bridge.list_intent(p), "remove", p)

    def test_history_not_list(self):
        self.assertIsNone(bridge.list_intent("убери Матрицу из истории"))

    def test_answer_remove_film(self):
        reply, cards = bridge.answer("удали фильм Книга Илая")
        self.assertEqual(reply, bridge.LIST_CMD_HINT)
        self.assertEqual(cards, [])
        self.assertEqual(self.apps_calls, [])

    def test_existing_behaviour_kept(self):
        self.assertEqual(bridge.list_intent("добавь Дюну в список"), "add")
        self.assertIsNone(bridge.list_intent("фильм Интерстеллар"))
        self.assertIsNone(bridge.list_intent("удали"))


class TestEnglishTitle(Base):
    def test_interstellar(self):
        self.assertEqual(bridge.english_title_ru("Interstellar"), "Интерстеллар")

    def test_article(self):
        self.assertEqual(bridge.english_title_ru("The Matrix"), "Матрица")

    def test_cyrillic_untouched(self):
        self.assertIsNone(bridge.english_title_ru("Интерстеллар"))
        self.assertEqual(self.tmdb_calls, [])

    def test_unknown_english(self):
        self.assertIsNone(bridge.english_title_ru("Zzyzx Qwerty"))

    def test_answer_searches_russian_title(self):
        reply, cards = bridge.answer("Interstellar")
        self.assertIn("Интерстеллар", self.apps_calls)
        self.assertTrue(cards)
        self.assertEqual(cards[0]["title"], "Интерстеллар")

    def test_answer_prefixed(self):
        reply, cards = bridge.answer("фильм Interstellar")
        self.assertIn("Интерстеллар", self.apps_calls)


if __name__ == "__main__":
    unittest.main(verbosity=1)
