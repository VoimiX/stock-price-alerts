import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, call, patch

from circuit_breaker import CircuitBreaker
from gateway import Gateway, forward
from test_incidents import item


class CircuitTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.now = 0
        self.circuit = CircuitBreaker(lambda: self.now)
        self.backend = Mock(return_value=False)
        self.probe = Mock(return_value=None)
        self.batch = []
        self.sent = []
        self.bot = Gateway(self.telegram, self.backend, Path(tmp.name) / "offset",
                           admin=77, probe=self.probe, circuit=self.circuit)

    def telegram(self, method, data):
        if method == "getUpdates":
            if not self.batch:
                self.now += data["timeout"]
            batch, self.batch = self.batch, []
            return batch
        self.sent.append(data)

    @patch("gateway.http.client.HTTPConnection")
    def test_next_user_reaches_backend_after_timeout(self, connection):
        connection.return_value.getresponse.side_effect = [TimeoutError(), Mock(status=204)]
        self.backend.side_effect = lambda update: forward("test", update, failed=Mock())
        self.batch = [item(1, 21)]
        self.bot.poll()
        self.batch = [item(2, 22)]
        self.bot.poll()
        self.assertEqual(self.backend.call_count, 2)
        self.assertEqual([x["chat_id"] for x in self.sent], [21])
        self.assertEqual(self.circuit.failures, 0)

    def test_only_consecutive_failures_count(self):
        self.backend.side_effect = [False, False, True, False, False]
        self.batch = [item(i) for i in range(1, 6)]
        self.bot.poll()
        self.assertEqual(self.circuit.failures, 2)
        self.assertFalse(self.circuit.open)

    def test_cooldown_and_idle_recovery(self):
        self.batch = [item(i) for i in range(1, 5)]
        self.bot.poll()
        self.assertEqual(self.backend.call_count, 3)
        self.assertEqual(len(self.sent), 4)
        self.now = 4
        self.batch = [item(5), item(6, 77, "/incidents")]
        self.bot.poll()
        self.assertEqual(self.backend.call_count, 3)
        self.assertEqual(self.circuit.next_probe, 5)
        self.backend.reset_mock()
        for deadline in (5, 15, 35, 65):
            self.bot.poll()
            self.assertEqual(self.now, deadline)
            self.backend.assert_called_once_with(None)
            self.backend.reset_mock()
        self.backend.return_value = True
        self.probe.side_effect = ["PostgreSQL", "Dispatcher", None]
        for deadline in (95, 125):
            self.bot.poll()
            self.assertEqual(self.now, deadline)
            self.assertTrue(self.circuit.open)
        self.bot.poll()
        self.assertEqual(self.now, 155)
        self.assertFalse(self.circuit.open)
        self.batch = [item(7)]
        self.bot.poll()
        self.assertEqual(self.backend.call_args, call(item(7)))
