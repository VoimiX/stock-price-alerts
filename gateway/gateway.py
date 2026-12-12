"""Independent Telegram long poller for a loopback-only TickerPing backend."""
import http.client
import json
import logging
import os
from pathlib import Path
import re
import time

UNAVAILABLE = ("Сервис временно недоступен. Делаем всё возможное, чтобы восстановить работу. "
               "Попробуйте чуть позже.")
POLL = {"timeout": 25, "allowed_updates": ["message", "callback_query", "my_chat_member"]}


class TelegramError(Exception):
    def __init__(self, code, retry_after=0):
        self.code = code
        self.delay = max(3, retry_after)


def api(token, method, data):
    conn = http.client.HTTPSConnection("api.telegram.org", timeout=40 if method == "getUpdates" else 10)
    try:
        conn.request("POST", f"/bot{token}/{method}", json.dumps(data).encode(),
                     {"Content-Type": "application/json"})
        response = conn.getresponse()
        result = json.loads(response.read())
        if not result.get("ok"):
            raise TelegramError(result.get("error_code", response.status),
                                result.get("parameters", {}).get("retry_after", 0))
        return result["result"]
    finally:
        conn.close()


def forward(secret, update, port=8080):
    # No proxies or redirects. Keep two seconds between the transaction deadline and network timeout.
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=6)
    try:
        body = b"" if update is None else json.dumps(update, ensure_ascii=False).encode()
        headers = {"Authorization": f"Bearer {secret}", "Content-Type": "application/json",
                   "X-Deadline-Ms": str(int(time.time() * 1000) + 4000)}
        conn.request("POST", "/internal/telegram", body, headers)
        response = conn.getresponse()
        if response.status != 204:
            logging.warning("Backend returned HTTP %d", response.status)
            return False
        return True
    except (OSError, http.client.HTTPException) as error:
        logging.warning("Backend unavailable: %s", type(error).__name__)
        return False
    finally:
        conn.close()


def fallback(update):
    callback = update.get("callback_query")
    message = (callback or update).get("message", {})
    chat = message.get("chat", {})
    sender = (callback or message).get("from", {})
    if (chat.get("type") != "private" or not chat.get("id") or chat["id"] != sender.get("id")
            or sender.get("is_bot")):
        return None
    if callback:
        return "answerCallbackQuery", {"callback_query_id": callback["id"], "text": UNAVAILABLE, "show_alert": True}
    if message.get("text", "").strip():
        return "sendMessage", {"chat_id": chat["id"], "text": UNAVAILABLE}
    return None


class Gateway:
    def __init__(self, telegram, backend, checkpoint):
        self.telegram = telegram
        self.backend = backend
        self.checkpoint = checkpoint
        self.offset = int(checkpoint.read_text()) if checkpoint.exists() else 0
        self.pending = None
        self.retry_at = 0

    def complete(self, update_id):
        # Persist only the offset, never the message, chat ID or token.
        tmp = self.checkpoint.with_suffix(".tmp")
        tmp.write_text(str(update_id + 1), encoding="ascii")
        tmp.replace(self.checkpoint)
        self.offset = update_id + 1
        self.pending = None

    def send_pending(self):
        update_id, method, data = self.pending
        try:
            self.telegram(method, data)
        except TelegramError as error:
            if error.code not in (400, 403):
                raise
            logging.warning("Telegram rejected response: HTTP %s", error.code)
        self.complete(update_id)

    def poll(self):
        if self.pending:
            self.send_pending()
            return
        batch = self.telegram("getUpdates", dict(POLL, offset=self.offset))
        if not batch:
            self.backend(None)
            return
        for update in batch:
            number = update["update_id"]
            if number < self.offset:
                continue
            accepted = False
            if time.monotonic() >= self.retry_at:
                accepted = self.backend(update)
                if not accepted:
                    self.retry_at = time.monotonic() + 2
            callback = update.get("callback_query")
            if accepted and callback:
                reply = ("answerCallbackQuery", {"callback_query_id": callback["id"]})
            else:
                reply = None if accepted else fallback(update)
            if reply:
                self.pending = (number, *reply)
                self.send_pending()
            else:
                self.complete(number)


def main():
    token = os.environ.get("TELEGRAM_TOKEN", "")
    secret = os.environ.get("TELEGRAM_GATEWAY_SECRET", "")
    if not token or not re.fullmatch("[a-fA-F0-9]{64}", secret):
        raise SystemExit("Missing bot token or invalid gateway secret")
    path = Path(os.environ["STATE_DIRECTORY"]) / "offset"
    gateway = Gateway(lambda method, data: api(token, method, data),
                      lambda update: forward(secret, update), path)
    while True:
        try:
            gateway.poll()
        except TelegramError as error:
            logging.warning("Telegram HTTP %s", error.code)
            time.sleep(error.delay)
        except (OSError, ValueError, http.client.HTTPException) as error:
            logging.warning("Gateway I/O error: %s", type(error).__name__)
            time.sleep(3)


if __name__ == "__main__":
    main()
