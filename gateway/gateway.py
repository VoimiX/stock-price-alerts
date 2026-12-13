"""Independent Telegram long poller for a loopback-only TickerPing backend."""
from concurrent.futures import ThreadPoolExecutor
from queue import Empty, Queue
import http.client
import json
import logging
import os
from pathlib import Path
import re
import time
import sys
import sqlite3

# systemd starts Python with -I. Load the sibling module from the root-owned install directory.
if sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
from circuit_breaker import CircuitBreaker
from incidents import Incidents
from rate_limit import TokenBuckets

UNAVAILABLE = ("Сервис временно недоступен. Делаем всё возможное, чтобы восстановить работу. "
               "Попробуйте чуть позже.")
WORKERS = 4
WINDOW = WORKERS + 16
POLL = {"limit": WINDOW, "timeout": 25, "allowed_updates": ["message", "callback_query", "my_chat_member"]}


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


def forward(secret, update, port=8080, failed=None):
    # No proxies or redirects. Keep two seconds between the transaction deadline and network timeout.
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3 if update is None else 6)
    try:
        headers = {"Authorization": f"Bearer {secret}"}
        if update is None:
            conn.request("GET", "/ready", headers=headers)
        else:
            body = json.dumps(update, ensure_ascii=False).encode()
            headers["Content-Type"] = "application/json"
            headers["X-Deadline-Ms"] = str(int(time.time() * 1000) + 4000)
            conn.request("POST", "/internal/telegram", body, headers)
        response = conn.getresponse()
        if response.status != 204:
            if failed:
                failed(f"HTTP {response.status}")
            else:
                logging.warning("Backend returned HTTP %d", response.status)
            return False
        return True
    except (OSError, http.client.HTTPException) as error:
        if failed:
            if isinstance(error, ConnectionRefusedError):
                failed("ConnectionRefused")
            elif isinstance(error, TimeoutError):
                failed("Timeout")
            else:
                failed(type(error).__name__)
        else:
            logging.warning("Backend unavailable: %s", type(error).__name__)
        return False
    finally:
        conn.close()


def private_sender(update):
    callback = update.get("callback_query")
    message = (callback or update).get("message", {})
    chat = message.get("chat", {})
    sender = (callback or message).get("from", {})
    if (chat.get("type") != "private" or not chat.get("id") or chat["id"] != sender.get("id")
            or sender.get("is_bot")):
        return None
    if callback or message.get("text", "").strip():
        return sender["id"]
    return None


def direct_reply(update, user, text):
    callback = update.get("callback_query")
    if callback:
        return "answerCallbackQuery", {"callback_query_id": callback["id"], "text": text, "show_alert": True}
    return "sendMessage", {"chat_id": user, "text": text}


def fallback(update):
    user = private_sender(update)
    return direct_reply(update, user, UNAVAILABLE) if user else None


class Gateway:
    def __init__(self, telegram, backend, checkpoint, history=None, admin=None, limiter=None,
                 circuit=None):
        self.telegram = telegram
        self.backend = backend
        self.checkpoint = checkpoint
        # The first number is the confirmed prefix. Later IDs finished ahead of it.
        state = checkpoint.read_text().split() if checkpoint.exists() else ["0"]
        self.offset = int(state[0])
        self.finished = set(map(int, state[1:]))
        self.window = {}
        self.running = {}
        self.results = Queue()
        self.pool = ThreadPoolExecutor(max_workers=WORKERS, thread_name_prefix="telegram")
        self.generation = 0
        self.pending = None
        self.circuit = circuit or CircuitBreaker()
        self.history = history
        self.admin = admin
        self.report_at = 0
        self.limiter = limiter or TokenBuckets()

        self.started = int(time.time())
        self.rejected = self.calls = self.accepted = 0
        self.elapsed = 0.0
        self.publish = lambda: None

    def snapshot(self):
        busy = set(self.running.values())
        waiting = ordered = 0
        for n, (_, key, _, _) in self.window.items():
            if n in self.running or n in self.finished:
                continue
            if key in busy:
                ordered += 1
            else:
                waiting += 1
                busy.add(key)
        return {"started": self.started, "open": int(self.circuit.open),
                "busy": len(self.running), "workers": WORKERS, "waiting": waiting, "ordered": ordered,
                "capacity": WINDOW - WORKERS, "rejected": self.rejected,
                "calls": self.calls, "accepted": self.accepted, "elapsedMs": round(self.elapsed * 1000, 3)}

    def timed_forward(self, update):
        start = time.perf_counter()
        outcome = self.backend(update)
        return outcome, time.perf_counter() - start

    def sync_menu(self):
        scope = {"type": "chat", "chat_id": self.admin}
        try:
            commands = self.telegram("getMyCommands", {"scope": scope})
            if commands and not any(c["command"] == "incidents" for c in commands):
                commands.append({"command": "incidents", "description": "История сбоев"})
                self.telegram("setMyCommands", {"scope": scope, "commands": commands})
        except (TelegramError, OSError, ValueError, http.client.HTTPException) as error:
            logging.warning("Admin menu: %s", type(error).__name__)

    def limited(self, update, user, blocked):
        if blocked is None:
            return False
        number = update["update_id"]
        if blocked.warn:
            text = f"Слишком много запросов. Попробуйте через {blocked.retry_seconds} сек."
            self.pending = (number, *direct_reply(update, user, text))
        elif "callback_query" in update:
            # Dismiss the Telegram button spinner without another alert.
            self.pending = (number, "answerCallbackQuery", {"callback_query_id": update["callback_query"]["id"]})
        else:
            self.complete(number)
            return True
        self.send_pending()
        return True

    def incident_command(self, update):
        message = update.get("message", {})
        words = message.get("text", "").split(maxsplit=1)
        if not words or words[0].split("@")[0] != "/incidents":
            return False
        chat = message.get("chat", {})
        sender = message.get("from", {})
        if (self.admin and chat.get("type") == "private" and chat.get("id") == self.admin
                and sender.get("id") == self.admin and not sender.get("is_bot")):
            text = (self.history.report(words[1].strip() if len(words) > 1 else "")
                    if self.history else "Статистика временно недоступна.")
            self.pending = (update["update_id"], "sendMessage", {"chat_id": self.admin, "text": text})
            self.send_pending()
        else:
            self.complete(update["update_id"])
        return True

    def notify(self):
        if not self.history or not self.admin or time.monotonic() < self.report_at:
            return
        number = self.history.unreported()
        if number is None:
            return
        try:
            self.telegram("sendMessage", {"chat_id": self.admin, "text": self.history.detail(number)})
        except (TelegramError, OSError, ValueError, http.client.HTTPException) as error:
            self.report_at = time.monotonic() + max(30, getattr(error, "delay", 0))
            logging.warning("Recovery report pending: %s", type(error).__name__)
        else:
            self.history.reported(number)

    def heartbeat(self):
        # Only the polling thread probes. A rejected request never extends the cooldown.
        if self.circuit.open and not self.circuit.due:
            return
        recovering = self.circuit.failures or (self.history and self.history.current())
        outcome = self.backend(None)
        if outcome is not True:
            reason = outcome if isinstance(outcome, str) else "BackendUnavailable"
            self.circuit.failure()
            if self.history:
                self.history.failure(reason)
        else:
            self.circuit.success()
            if recovering and self.history:
                self.history.success()

    def close(self):
        self.pool.shutdown(wait=True)

    def complete(self, update_id):
        # Telegram confirms every earlier ID at once, including gaps in numbering.
        self.finished.add(update_id)
        offset = self.offset
        for number in self.window:
            if number not in self.finished:
                break
            offset = number + 1
        remaining = {n for n in self.finished if n >= offset}
        tmp = self.checkpoint.with_suffix(".tmp")
        tmp.write_text(" ".join(map(str, [offset, *sorted(remaining)])), encoding="ascii")
        tmp.replace(self.checkpoint)
        self.offset = offset
        self.finished = remaining
        while self.window and next(iter(self.window)) < offset:
            del self.window[next(iter(self.window))]
        self.pending = None

    def send_pending(self):
        update_id, method, data = self.pending
        try:
            self.telegram(method, data)
        except (TelegramError, OSError, ValueError, http.client.HTTPException) as error:
            if self.history:
                self.history.outcome(update_id, False)
            if not isinstance(error, TelegramError) or error.code not in (400, 403):
                raise
            logging.warning("Telegram rejected response: HTTP %s", error.code)
        else:
            self.complete(update_id)
            if self.history:
                self.history.outcome(update_id, True)
            return
        self.complete(update_id)

    def fetch(self, timeout):
        batch = self.telegram("getUpdates", dict(POLL, offset=self.offset, timeout=timeout))
        for update in batch:
            if len(self.window) >= WINDOW:
                break
            number = update["update_id"]
            if number < self.offset or number in self.window:
                continue
            user = private_sender(update)
            event = update.get("callback_query") or update.get("my_chat_member") or update.get("message", {})
            key = event.get("from", {}).get("id") or event.get("chat", {}).get("id")
            blocked = self.limiter.take(user) if user and number not in self.finished else None
            if blocked:
                self.rejected += 1
            self.window[number] = (update, key, blocked, self.history.now() if self.history else 0)

    def dispatch(self):
        # Only submit runnable heads. Waiting for the same sender never occupies a worker.
        busy = set(self.running.values())
        for number in list(self.window):
            if number < self.offset or number in self.finished:
                continue
            update, key, blocked, received = self.window[number]
            if key in busy:
                continue
            if blocked and self.limited(update, private_sender(update), blocked):
                continue
            if self.incident_command(update):
                continue
            if self.circuit.open:
                self.respond(update, received, False)
                continue
            if len(self.running) == WORKERS:
                break
            busy.add(key)
            self.running[number] = key
            job = self.pool.submit(self.timed_forward, update)
            generation = self.generation
            job.add_done_callback(lambda future, n=number, g=generation: self.results.put((n, g, future)))

    def finish(self, result):
        number, generation, job = result
        del self.running[number]
        update, _, _, received = self.window[number]
        outcome, duration = job.result()
        self.calls += 1
        self.accepted += int(outcome is True)
        self.elapsed += duration
        accepted = outcome is True
        # A late response from a previous generation cannot close an open circuit.
        current = generation == self.generation
        if current:
            if accepted:
                self.circuit.success()
            else:
                self.circuit.failure()
                if self.circuit.open:
                    self.generation += 1
        self.respond(update, received, accepted, current, outcome if isinstance(outcome, str) else "BackendUnavailable")

    def respond(self, update, received, accepted, current=True, reason="CircuitOpen"):
        number = update["update_id"]
        user = private_sender(update)
        if self.history:
            if accepted and current:
                self.history.success(user_request=user is not None)
            elif not accepted and user:
                self.history.failure(reason, started=received or self.history.now())
                self.history.request(number, user, received or self.history.now())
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

    def poll(self):
        if self.pending:
            self.send_pending()
            return
        self.limiter.expire()
        self.notify()
        if self.circuit.due:
            self.heartbeat()
            self.notify()
        if not self.window:
            timeout = self.circuit.poll_timeout(5 if self.history and self.history.current() else POLL["timeout"])
            self.fetch(timeout)
            if not self.window:
                self.heartbeat()
        while self.window:
            if self.circuit.due:
                self.heartbeat()
            self.dispatch()
            self.publish()
            if not self.running:
                break
            # While a slow request runs, admit new users without acknowledging unfinished IDs.
            try:
                result = self.results.get(timeout=0.5 if len(self.window) < WINDOW else None)
            except Empty:
                self.fetch(0)
            else:
                self.finish(result)
        self.notify()


def send_to_jvm(secret, update):
    # Workers return diagnostics to the polling thread, which owns SQLite and the breaker.
    errors = []
    if forward(secret, update, failed=errors.append):
        return True
    return errors[0] if errors else "BackendUnavailable"


def main():
    token = os.environ.get("TELEGRAM_TOKEN", "")
    secret = os.environ.get("TELEGRAM_GATEWAY_SECRET", "")
    if not token or not re.fullmatch("[a-fA-F0-9]{64}", secret):
        raise SystemExit("Missing bot token or invalid gateway secret")
    path = Path(os.environ["STATE_DIRECTORY"]) / "offset"
    admin = int(os.environ["TELEGRAM_CHAT_ID"])
    if admin <= 0:
        raise SystemExit("Admin chat must be private")
    gateway = Gateway(lambda method, data: api(token, method, data),
                      lambda update: send_to_jvm(secret, update),
                      path, admin=admin, limiter=TokenBuckets.from_env(os.environ))
    summary_dir = os.environ.get("TICKERPING_REPORT_DIR")
    next_summary = 0
    retry_summary = 0

    def publish(idle=False):
        nonlocal next_summary, retry_summary
        now = time.monotonic()
        if not summary_dir or not gateway.history or now < retry_summary or (not idle and now < next_summary):
            return
        try:
            gateway.history.export_summary(Path(summary_dir) / "incidents.json", "tickerping-report", gateway.snapshot())
            next_summary = now + 1
        except (KeyError, OSError, sqlite3.Error) as error:
            logging.warning("Dashboard summary unavailable: %s", type(error).__name__)
            retry_summary = now + 60

    gateway.publish = publish
    retry_history = 0
    menu_at = 0
    while True:
        try:
            now = time.monotonic()
            if not gateway.history and now >= retry_history:
                gateway.history = Incidents(path.with_name("incidents.sqlite3"), secret)
            publish(idle=True)
            if now >= menu_at:
                gateway.sync_menu()
                menu_at = now + 3600
            outage = gateway.history and gateway.history.current()
            gateway.poll()
            if outage and not gateway.history.current():
                menu_at = time.monotonic() + 10
        except sqlite3.Error as error:
            logging.warning("Statistics unavailable: %s", type(error).__name__)
            gateway.history = None
            retry_history = time.monotonic() + 60
        except TelegramError as error:
            logging.warning("Telegram HTTP %s", error.code)
            time.sleep(error.delay)
        except (OSError, ValueError, http.client.HTTPException) as error:
            logging.warning("Gateway I/O error: %s", type(error).__name__)
            time.sleep(3)


if __name__ == "__main__":
    main()
