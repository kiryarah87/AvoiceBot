import unittest
from unittest import mock
import bridge

SAMPLE_HIST = {
    "ok": True,
    "active_smarttube_account": "Кирилл Рахно",
    "youtube": [
        {"kind": "youtube", "app": "SmartTube", "package": "org.smarttube.stable",
         "video_id": "JzdOAHB9QtM", "title": "Что будет, если удалить из Windows 11 почти всё?",
         "position_ms": 18589, "duration_ms": 1166454, "percent": 1.6,
         "open_url": "https://www.youtube.com/watch?v=JzdOAHB9QtM"},
        {"kind": "youtube", "app": "SmartTube", "package": "org.smarttube.stable",
         "video_id": "-IJoYfVnz8I", "title": "HP Z2 Mini G9 + Intel Arc Pro B50",
         "position_ms": 107619, "duration_ms": 655104, "percent": 16.4,
         "open_url": "https://www.youtube.com/watch?v=-IJoYfVnz8I"},
    ],
    "films": [
        {"kind": "film", "app": "Zona", "package": "mobi.zona", "id": "5927239",
         "title": "Голодные игры: Рассвет Жатвы (2026)", "year": "2026",
         "position_ms": 2115677, "open_url": "https://mobi.zona/movie/5927239"},
        {"kind": "film", "app": "Zona", "package": "mobi.zona", "id": "7708133",
         "title": "Как ограбить банк (2026)", "year": "2026",
         "position_ms": 535713, "open_url": "https://mobi.zona/movie/7708133"},
        {"kind": "film", "app": "NUM", "package": "ru.yourok.num", "tmdb_id": 1263337,
         "title": "Сердце зверя (2026)", "year": "2026",
         "open_url": "seena://movie/1263337/movie"},
        {"kind": "film", "app": "HDRezka", "package": "ru.astroapps.hdrezka",
         "title": "HDRezka #82707", "position_ms": -1},
    ],
}


class TestVoi26(unittest.TestCase):
    def test_detector(self):
        for q in [
            "продолжить фильм",
            "продолжи фильм",
            "продолжить видео на ютуб",
            "продолжить видео на ютубе",
            "продолжить на ютубе",
            "продолжи ролик",
            "досмотри голодные игры",
            "какой последний фильм я смотрел",
            "Какой последний ролик Я смотрел",
            "что я смотрел недавно",
        ]:
            self.assertTrue(bridge.is_history_or_resume_query(q), q)
        for q in ["продолжи", "продолжить", "найди на ютубе собак", "включи фильм Матрица", "пауза"]:
            self.assertFalse(bridge.is_history_or_resume_query(q), q)

    def test_resume_films_only(self):
        idx, text = bridge._history_index(SAMPLE_HIST)
        self.assertIn("Кирилл Рахно", text)
        self.assertIn("f0: Голодные игры", text)
        self.assertIn("yt0: Что будет", text)
        self.assertNotIn("HDRezka #", text)
        reply, cards = bridge.build_resume_answer(
            {"action": "resume", "media": "film", "ids": ["f0", "f1", "yt0"], "reply": "Продолжить фильмы:"},
            SAMPLE_HIST, idx, 10,
        )
        self.assertEqual(reply, "Продолжить фильмы:")
        self.assertEqual(len(cards), 2)
        self.assertTrue(all(c["type"] == "film" for c in cards))
        self.assertTrue(cards[0]["openUrl"].startswith("intent://mobi.zona/movie/5927239#Intent;scheme=https;"))
        self.assertEqual(cards[0]["sourcePackage"], "mobi.zona")

    def test_resume_youtube_only(self):
        idx, _ = bridge._history_index(SAMPLE_HIST)
        reply, cards = bridge.build_resume_answer(
            {"action": "resume", "media": "youtube", "ids": ["yt0", "yt1", "f0"], "reply": "Продолжить на YouTube:"},
            SAMPLE_HIST, idx, 10,
        )
        self.assertEqual(len(cards), 2)
        self.assertTrue(all(c["type"] == "youtube" for c in cards))
        self.assertEqual(cards[0]["videoId"], "JzdOAHB9QtM")
        self.assertEqual(cards[0]["sourcePackage"], "org.smarttube.stable")

    def test_route_bypasses_yt_and_apps_search(self):
        idx, _ = bridge._history_index(SAMPLE_HIST)
        fake_plan = {"action": "resume", "media": "youtube", "ids": ["yt0"], "reply": "Продолжить на YouTube:",
                     "_hist": SAMPLE_HIST, "_idx": idx}
        with mock.patch.object(bridge, "conf", return_value={"max_cards": 12}), \
             mock.patch.object(bridge, "run_agent", return_value=fake_plan) as ra, \
             mock.patch.object(bridge, "youtube", side_effect=AssertionError("must not call youtube()")), \
             mock.patch.object(bridge, "apps_search", side_effect=AssertionError("must not call apps_search()")):
            reply, cards = bridge.answer_routed("продолжить видео на ютуб", None, None)
            self.assertEqual(ra.call_count, 1)
            self.assertEqual(len(cards), 1)
            self.assertEqual(cards[0]["videoId"], "JzdOAHB9QtM")


if __name__ == "__main__":
    unittest.main()
