from unittest.mock import Mock
import tempfile
from pathlib import Path
import unittest

from gateway import Gateway, TelegramError
from incidents import Incidents
from test_gateway import message


def item(number, who=77, text="/list"):
    result = message(number)
    msg = result["message"]
    msg["text"] = text
    msg["from"]["id"] = who
    msg["chat"]["id"] = who
    return result


class HistoryTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.offset = Path(tmp.name) / "offset"
        self.now = 1800000000
        self.batch = []
        self.ready = False
        self.sent = []
        self.error = None
        self.start()

    def start(self):
        self.h = Incidents(self.offset.with_name("test.db"), "secret", lambda: self.now)
        self.addCleanup(self.h.db.close)
        self.bot = Gateway(self.telegram, lambda _: self.ready, self.offset, self.h, 77,
                           lambda: self.error)

    def telegram(self, method, data):
        if method == "getUpdates":
            return [u for u in self.batch if u["update_id"] >= data["offset"]]
        self.sent.append(data)

    def test_idle_heartbeat_and_recovery_with_db_down(self):
        self.bot.poll()
        self.assertIn("Запросов: 0", self.h.report())
        self.ready = True
        self.error = "PostgreSQL"
        self.bot.poll()
        self.assertEqual(self.h.current(), 1)
        self.error = None
        self.now += 70
        self.bot.poll()
        self.assertEqual(len(self.sent), 1)
        self.assertIn("00:01:10", self.sent[0]["text"])
        self.assertIn("после сбоя: —", self.h.report())
        self.start()
        self.bot.poll()
        self.assertEqual(len(self.sent), 1)
        self.batch = [item(20)]
        self.bot.poll()
        self.assertNotIn("после сбоя: —", self.h.report())

    def test_history_and_counting(self):
        self.batch = [item(1), item(2), item(3, 42)]
        self.bot.poll()
        self.start()
        self.bot.poll()
        self.assertIn("Запросов: 3 · Заглушек отправлено: 3", self.h.report())
        self.assertIn("Уникальных пользователей: 2", self.h.report())
        self.ready = True
        self.now += 300
        self.batch = [item(4)]
        self.bot.poll()
        self.assertIn("00:05:00", self.sent[-1]["text"])
        self.assertEqual(self.sent[-1]["chat_id"], 77)
        self.ready = False
        self.batch = [item(5)]
        self.bot.poll()
        self.assertIn("Предыдущие", self.h.report())
        self.assertIn("Запросов: 3", self.h.report("1"))
        self.assertIn("Запросов: 1", self.h.report("2"))

    def test_admin_private_only(self):
        self.h.failure("timeout")
        self.batch = [item(n, 77, "/incidents") for n in range(1, 5)]
        self.batch[0]["message"]["chat"]["type"] = "group"
        self.batch[1]["message"]["from"]["id"] = 80
        self.batch[2] = item(3, 12, "/incidents 1")
        self.bot.poll()
        self.assertEqual(len(self.sent), 1)
        self.assertIn("Запросов: 0", self.sent[0]["text"])
        self.assertEqual(self.sent[0]["chat_id"], 77)

    def test_send_errors_and_retry(self):
        self.bot.telegram = Mock(side_effect=[self.batch or [item(1)], TelegramError(429), True])
        with self.assertRaises(TelegramError):
            self.bot.poll()
        self.assertIn("Заглушек отправлено: 0", self.h.report())
        self.bot.poll()
        self.assertIn("Запросов: 1 · Заглушек отправлено: 1", self.h.report())
        self.assertIn("Ошибок отправки: 1", self.h.report())

    def test_recovery_report_retry_after_restart(self):
        self.h.failure("JVM")
        self.h.success()
        self.bot.telegram = Mock(side_effect=TelegramError(429))
        self.bot.notify()
        self.start()
        self.bot.notify()
        self.bot.notify()
        self.assertEqual(len(self.sent), 1)
