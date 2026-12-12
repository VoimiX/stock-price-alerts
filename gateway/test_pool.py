import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import Mock

from gateway import Gateway, WINDOW
from test_incidents import item


class PoolTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / "offset"

    def gateway(self, telegram, backend):
        bot = Gateway(telegram, backend, self.path)
        self.addCleanup(bot.close)
        return bot

    def test_four_workers_and_bounded_intake(self):
        updates = [item(n, n) for n in range(1, WINDOW + 3)]
        gate = threading.Barrier(4, timeout=3)
        threads = set()
        lock = threading.Lock()
        calls = []

        def backend(update):
            with lock:
                threads.add(threading.get_ident())
                calls.append(update["update_id"])
            if update["update_id"] <= 4:
                gate.wait()
            return True

        def telegram(method, data):
            self.assertEqual(data["limit"], WINDOW)
            return [u for u in updates if u["update_id"] >= data["offset"]]

        bot = self.gateway(telegram, backend)
        bot.poll()
        self.assertEqual(len(threads), 4)
        self.assertEqual(sorted(calls), list(range(1, WINDOW + 1)))
        bot.poll()
        self.assertEqual(sorted(calls), list(range(1, WINDOW + 3)))

    def test_same_user_fifo_including_button_and_membership(self):
        release = threading.Event()
        order = []
        batch = [item(1), {"update_id": 2, "callback_query": {
            "id": "button", "from": {"id": 77}, "message": item(2)["message"]}},
            {"update_id": 3, "my_chat_member": {"from": {"id": 77}}},
            item(4), item(5, 88)]

        def backend(update):
            n = update["update_id"]
            if n == 1:
                self.assertTrue(release.wait(3))
            if n == 5:
                release.set()
            else:
                order.append(n)
            return True

        bot = self.gateway(lambda method, data: batch, backend)
        bot.poll()
        self.assertEqual(order, [1, 2, 3, 4])
        self.assertEqual(bot.offset, 6)

    def test_next_poll_admits_user_and_restart_skips_completed_gap(self):
        started = threading.Event()
        snapshot = []
        updates = [item(10), item(15, 88)]
        calls = []

        def backend(update):
            calls.append(update["update_id"])
            if update["update_id"] == 10:
                self.assertTrue(started.wait(4))
            return True

        def telegram(method, data):
            self.assertEqual(data["offset"], 0)
            if data["timeout"]:
                return updates[:1]
            if self.path.exists():
                snapshot.append(self.path.read_text())
                started.set()
            return updates

        bot = self.gateway(telegram, backend)
        bot.poll()
        self.assertEqual(calls, [10, 15])
        self.assertEqual(bot.offset, 16)
        self.path.write_text(snapshot[0])
        replay = Mock(return_value=True)
        recovered = self.gateway(lambda method, data: updates, replay)
        recovered.poll()
        replay.assert_called_once_with(updates[0])
        self.assertEqual(recovered.offset, 16)
