from unittest.mock import Mock, patch
import os
import tempfile
from pathlib import Path
import unittest

from gateway import Gateway, TelegramError, send_to_jvm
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
        self.marker = self.offset.with_name("maintenance")
        self.now = 1800000000
        self.batch = []
        self.ready = False
        self.sent = []
        self.error = None
        self.start()

    def start(self):
        self.h = Incidents(self.offset.with_name("test.db"), "secret", lambda: self.now, self.marker)
        self.addCleanup(self.h.db.close)
        self.bot = Gateway(self.telegram, lambda _: self.error or self.ready, self.offset, self.h, 77)

    def telegram(self, method, data):
        if method == "getUpdates":
            return [u for u in self.batch if u["update_id"] >= data["offset"]]
        self.sent.append(data)

    def test_windowed_availability_and_gateway_counters(self):
        start = self.now
        self.h.failure("Timeout")
        self.now += 100
        self.h.success()
        self.now += 30 * 86400 - 50
        self.h.failure("HTTP 503")
        self.now += 10
        self.assertEqual(self.h.availability(self.now), {"since": start + 60, "downtime": 50})
        self.ready = True
        self.batch = [item(1), item(2), item(3, 42)]
        samples = []
        self.bot.publish = lambda: samples.append(self.bot.snapshot())
        self.bot.poll()
        self.assertEqual((samples[0]["busy"], samples[0]["ordered"], samples[0]["waiting"]), (2, 1, 0))
        self.assertEqual(self.bot.snapshot()["accepted"], 3)
        self.bot.poll()
        self.assertEqual(self.bot.snapshot()["calls"], 3)

    def test_idle_heartbeat_and_recovery_with_db_down(self):
        self.bot.poll()
        self.assertIn("Запросов: 0", self.h.report())
        self.ready = True
        self.error = "HTTP 503"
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

    def test_dashboard_export_limits_rows_and_excludes_private_data(self):
        import json
        for i in range(12):
            self.h.failure("Timeout", note="private note")
            self.h.request(i, 123456, self.now)
            self.h.outcome(i, True)
            if i < 11:
                self.h.success()
        path = self.offset.with_name("summary.json")
        self.h.export_summary(path)
        items = json.loads(path.read_text())["items"]
        self.assertEqual([x["id"] for x in items], list(range(12, 2, -1)))
        self.assertEqual(set(items[0]), {"id","started","recovered","planned","reason","sent"})
        self.assertIsNone(items[0]["recovered"])
        self.assertEqual(items[0]["sent"], 1)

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

    def mark_deployment(self):
        self.marker.touch()
        os.utime(self.marker, (self.now, self.now))

    def test_short_idle_outage_is_only_in_history(self):
        self.h.failure("ConnectionRefused")
        self.now += 13
        self.h.success()
        self.start()
        self.bot.notify()
        self.assertFalse(self.sent)
        self.assertIn("00:00:13", self.h.detail(1))
        self.h.failure("Timeout")
        self.now += 30
        self.h.success()
        self.bot.notify()
        self.assertEqual(len(self.sent), 1)
        self.assertIn("#2", self.sent[0]["text"])

    def test_planned_outage_survives_restart_and_marker_removal(self):
        self.mark_deployment()
        self.h.failure("ConnectionRefused")
        self.marker.unlink()
        self.start()
        self.now += 60
        self.h.success()
        self.bot.notify()
        self.assertFalse(self.sent)
        self.assertIn("Плановое обслуживание", self.h.report())

    def test_planned_outage_overrun_and_stale_marker(self):
        self.mark_deployment()
        self.h.failure("Timeout")
        self.now += 300
        self.h.success()
        self.bot.notify()
        self.assertEqual(len(self.sent), 1)
        self.assertIn("вышел за пределы", self.sent[0]["text"])
        self.h.failure("Timeout")
        self.assertNotIn("обслуживание", self.h.report("2"))

    def test_affected_user_overrides_both_filters(self):
        self.mark_deployment()
        self.batch = [item(7, 42)]
        self.bot.poll()
        self.ready = True
        self.now += 2
        self.bot.poll()
        self.assertEqual([x["chat_id"] for x in self.sent], [42, 77])
        self.assertIn("Заглушек отправлено: 1", self.sent[-1]["text"])

    @patch("gateway.http.client.HTTPConnection")
    def test_first_probe_reason_is_safe_and_specific(self, connection):
        self.bot.backend = lambda update: send_to_jvm("private-key", update)
        connection.return_value.getresponse.side_effect = [
            ConnectionRefusedError("private-key"), TimeoutError("private-key"), Mock(status=503)]
        for reason in ("ConnectionRefused", "Timeout", "HTTP 503"):
            self.bot.heartbeat()
            report = self.h.report()
            self.assertIn("Причина: " + reason, report)
            self.assertNotIn("private-key", report)
            self.h.success()

    def test_recovery_report_retry_after_restart(self):
        self.h.failure("Timeout")
        self.now += 30
        self.h.success()
        self.bot.telegram = Mock(side_effect=TelegramError(429))
        self.bot.notify()
        self.start()
        self.bot.notify()
        self.bot.notify()
        self.assertEqual(len(self.sent), 1)
