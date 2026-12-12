import json
import socket
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from unittest.mock import Mock, patch

import gateway


def message(n):
    return {"update_id": n, "message": {"chat": {"type": "private", "id": 77},
                                       "from": {"id": 77}, "text": "/list"}}


class GatewayTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / "offset"
        self.sent = []
        self.batch = [message(10)]

    def telegram(self, method, data):
        if method == "getUpdates":
            return [item for item in self.batch if item["update_id"] >= data["offset"]]
        self.sent.append((method, data))

    def test_jvm_offline_then_restart_does_not_replay(self):
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
            gateway.Gateway(self.telegram, lambda u: gateway.forward("test", u, port), self.path).poll()
        self.assertEqual(self.sent, [("sendMessage", {"chat_id": 77, "text": gateway.UNAVAILABLE})])
        self.assertEqual(self.path.read_text(), "11")
        backend = Mock(return_value=True)
        self.batch.append(message(11))
        gateway.Gateway(self.telegram, backend, self.path).poll()
        backend.assert_called_once_with(message(11))
        self.assertEqual(len(self.sent), 1)

    def test_timeout_and_rate_limit_retry_only_fallback(self):
        telegram = Mock(side_effect=[self.batch, gateway.TelegramError(429, 8), True])
        with patch("gateway.http.client.HTTPConnection", side_effect=None) as conn:
            conn.return_value.getresponse.side_effect = TimeoutError()
            bot = gateway.Gateway(telegram, lambda u: gateway.forward("test", u), self.path)
            with self.assertRaises(gateway.TelegramError):
                bot.poll()
            self.assertFalse(self.path.exists())
            bot.poll()
            self.assertEqual(bot.offset, 11)
            self.assertEqual(conn.call_count, 1)
            self.assertEqual(telegram.call_args_list[1], telegram.call_args_list[2])

    def test_backend_503_then_recovery(self):
        requests = []

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                requests.append((self.path, self.headers["Authorization"], json.loads(body)))
                self.send_response(503 if len(requests) == 1 else 204)
                self.end_headers()

        with HTTPServer(("127.0.0.1", 0), Handler) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                bot = gateway.Gateway(self.telegram,
                                      lambda u: gateway.forward("test", u, server.server_port), self.path)
                bot.poll()
                self.batch.append(message(11))
                bot.retry_at = 0
                bot.poll()
                self.assertEqual(len(self.sent), 1)
                self.assertEqual(bot.offset, 12)
                self.assertEqual(requests, [("/internal/telegram", "Bearer test", message(i)) for i in (10, 11)])
            finally:
                server.shutdown()
                thread.join()

    def test_ignore_group_bot_and_membership(self):
        item = message(1)
        item["message"]["chat"]["type"] = "group"
        self.assertIsNone(gateway.fallback(item))
        item = message(2)
        item["message"]["from"]["is_bot"] = True
        self.assertIsNone(gateway.fallback(item))
        self.assertIsNone(gateway.fallback({"my_chat_member": {}}))

    def test_button_outage(self):
        self.batch = [{"update_id": 22, "callback_query": {
            "id": "button", "from": {"id": 77}, "message": message(1)["message"]}}]
        gateway.Gateway(self.telegram, lambda _: False, self.path).poll()
        self.assertEqual(self.sent, [("answerCallbackQuery", {
            "callback_query_id": "button", "text": gateway.UNAVAILABLE, "show_alert": True})])


if __name__ == "__main__":
    unittest.main()
