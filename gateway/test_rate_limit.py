import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock

from gateway import Gateway, TelegramError
from rate_limit import SECOND, TokenBuckets
from test_gateway import message


class BucketTests(unittest.TestCase):
    def setUp(self):
        self.now = 0
        self.limit = TokenBuckets(clock=lambda: self.now)

    def test_exact_refill_and_separate_users(self):
        for _ in range(10):
            self.assertIsNone(self.limit.take(1))
        self.assertTrue(self.limit.take(1).warn)
        self.assertIsNone(self.limit.take(2))
        self.now = SECOND - 1
        self.assertFalse(self.limit.take(1).warn)
        self.now = SECOND
        self.assertIsNone(self.limit.take(1))
        self.assertTrue(self.limit.take(1).warn)
        self.now += 3 * SECOND
        for _ in range(3):
            self.assertIsNone(self.limit.take(1))
        self.assertIsNotNone(self.limit.take(1))

    def test_capacity_and_idle_cleanup(self):
        self.limit.take(1)
        self.now = 9 * SECOND
        self.limit.take(2)
        self.now = 10 * SECOND
        self.limit.expire()
        self.assertEqual(list(self.limit.users), [2])
        self.now = 100 * SECOND
        for _ in range(10):
            self.assertIsNone(self.limit.take(2))
        self.assertIsNotNone(self.limit.take(2))

    def test_config(self):
        limit = TokenBuckets.from_env({"GATEWAY_BURST": "1", "GATEWAY_REFILL_SECONDS": "3"})
        self.assertIsNone(limit.take(1))
        self.assertEqual(limit.take(1).retry_seconds, 3)
        for env in [{"GATEWAY_BURST": "0"}, {"GATEWAY_REFILL_SECONDS": "-1"}, {"GATEWAY_BURST": "abc"}]:
            with self.assertRaises(ValueError):
                TokenBuckets.from_env(env)


class GatewayLimitTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / "offset"
        self.now = 0
        self.limit = TokenBuckets(clock=lambda: self.now)
        self.history = Mock()
        self.history.current.return_value = None
        self.history.unreported.return_value = None
        self.backend = Mock(return_value=True)
        self.telegram = Mock()
        self.bot = Gateway(self.telegram, self.backend, self.path, self.history, 77, limiter=self.limit)

    def test_burst_warns_once_and_other_user_passes(self):
        batch = [message(n) for n in range(1, 15)]
        batch[-1]["message"]["chat"]["id"] = batch[-1]["message"]["from"]["id"] = 88
        self.telegram.side_effect = [batch, True, [message(15)]]
        self.bot.poll()
        self.assertEqual(self.backend.call_count, 11)
        self.backend.assert_any_call(batch[-1])
        self.assertEqual(self.bot.offset, 15)
        self.assertEqual(self.telegram.call_count, 2)
        method, payload = self.telegram.call_args.args
        self.assertEqual((method, payload["chat_id"]), ("sendMessage", 77))
        self.assertIn("1 сек.", payload["text"])
        self.history.failure.assert_not_called()
        self.history.request.assert_not_called()
        self.now += SECOND
        self.bot.poll()
        self.backend.assert_called_with(message(15))

    def test_button_shares_budget_and_membership_is_free(self):
        membership = {"update_id": 1, "my_chat_member": {"from": {"id": 77}}}
        callback = {"id": "test", "message": message(12)["message"], "from": {"id": 77}}
        batch = [membership] + [message(n) for n in range(2, 12)]
        batch.append({"update_id": 12, "callback_query": callback})
        self.telegram.side_effect = [batch, True]
        self.bot.poll()
        self.assertEqual(self.backend.call_count, 11)
        self.assertEqual(self.telegram.call_args.args[0], "answerCallbackQuery")
        self.assertTrue(self.telegram.call_args.args[1]["show_alert"])

    def test_retries_do_not_repeat_command(self):
        batch = [message(n) for n in range(1, 12)]
        batch[-1]["message"]["text"] = "/incidents"
        self.telegram.side_effect = [batch, TelegramError(429, 1), True]
        with self.assertRaises(TelegramError):
            self.bot.poll()
        self.assertEqual(self.bot.offset, 11)
        self.now += SECOND
        self.bot.poll()
        self.history.report.assert_not_called()
        self.assertEqual(self.bot.offset, 12)
        self.assertEqual(self.backend.call_count, 10)
        self.assertEqual(self.telegram.call_args_list[-1], self.telegram.call_args_list[-2])
        self.assertIsNone(self.limit.take(77))
