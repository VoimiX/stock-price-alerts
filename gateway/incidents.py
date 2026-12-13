"""Local outage history. All timestamps are Unix seconds, displayed in Moscow time."""
from datetime import datetime, timedelta, timezone
from pathlib import Path
import hashlib
import json
import os
import hmac
import sqlite3
import time

MIN_REPORT_SECONDS = 30
MAINTENANCE_SECONDS = 300
MAINTENANCE_MARKER = Path("/run/tickerping-maintenance")
MSK = timezone(timedelta(hours=3))


def stamp(value):
    return datetime.fromtimestamp(value, MSK).strftime("%d.%m %H:%M:%S") if value is not None else "—"


def duration(start, end):
    hours, seconds = divmod(max(0, end - start), 3600)
    minutes, seconds = divmod(seconds, 60)
    return f"{hours:02}:{minutes:02}:{seconds:02}"


class Incidents:
    def __init__(self, path, key, clock=time.time, marker=MAINTENANCE_MARKER):
        self.marker = marker
        self.clock = clock
        self.key = key.encode()
        self.db = sqlite3.connect(path, timeout=1)
        self.db.row_factory = sqlite3.Row
        self.db.executescript("""
            create table if not exists incidents (
                id integer primary key,
                started integer not null,
                reason text not null,
                recovered integer,
                first_success integer,
                notified integer,
                prior_note text
            );
            create unique index if not exists one_open on incidents((1)) where recovered is null;
            create table if not exists requests (
                update_id integer primary key,
                incident integer not null references incidents(id),
                received integer not null,
                caller text not null,
                sent integer,
                errors integer not null default 0
            );
            create index if not exists by_incident on requests(incident);
        """)

        # Upgrade existing gateway databases without changing historical reports.
        columns = {row["name"] for row in self.db.execute("pragma table_info(incidents)")}
        if "maintenance_until" not in columns:
            self.db.execute("alter table incidents add column maintenance_until integer")

        with self.db:
            self.db.execute("create table if not exists observation(id integer primary key, since integer not null)")
            self.db.execute("insert or ignore into observation select 1,coalesce(min(started),?) from incidents", (self.now(),))

    def availability(self, now):
        since = max(now - 30 * 86400, self.db.execute("select since from observation where id=1").fetchone()[0])
        # Include maintenance and ongoing outages. Merge overlapping late failures.
        end = since
        down = 0
        for start, recovered in self.db.execute("""
                select started, recovered from incidents
                where started < ? and (recovered is null or recovered > ?) order by started""", (now, since)):
            until = min(now, recovered if recovered is not None else now)
            down += max(0, until - max(start, end))
            end = max(end, until)
        return {"since": since, "downtime": down}

    def maintenance_until(self, started):
        try:
            since = int(self.marker.stat().st_mtime)
        except OSError:
            return None
        until = since + MAINTENANCE_SECONDS
        return until if since <= started < until else None

    def now(self):
        return int(self.clock())

    def current(self):
        row = self.db.execute("select id from incidents where recovered is null").fetchone()
        return row[0] if row else None

    def failure(self, reason, started=None, note=None):
        with self.db:
            if self.current() is None:
                start = self.now() if started is None else started
                self.db.execute("""insert into incidents(started,reason,prior_note,maintenance_until)
                    values (?,?,?,?)""", (start, reason, note, self.maintenance_until(start)))

    def success(self, user_request=False):
        now = self.now()
        with self.db:
            self.db.execute("update incidents set recovered=? where recovered is null", (now,))
            if user_request:
                self.db.execute("""update incidents set first_success=?
                    where id=(select max(id) from incidents) and first_success is null""", (now,))

    def request(self, number, user, received):
        incident = self.current()
        digest = hmac.new(self.key, f"{incident}:{user}".encode(), hashlib.sha256).hexdigest()
        with self.db:
            self.db.execute("""insert or ignore into requests(update_id,incident,received,caller)
                values (?,?,?,?)""", (number, incident, received, digest))

    def outcome(self, number, sent):
        with self.db:
            if sent:
                self.db.execute("update requests set sent=? where update_id=? and sent is null", (self.now(), number))
            else:
                self.db.execute("update requests set errors=errors+1 where update_id=?", (number,))

    def unreported(self):
        # A failed Telegram delivery also counts as user impact.
        row = self.db.execute("""select i.id from incidents i
            where i.recovered is not null and i.notified is null
              and (exists (select 1 from requests r where r.incident=i.id)
                   or (i.maintenance_until is null and i.recovered-i.started >= ?)
                   or i.recovered >= i.maintenance_until)
            order by i.id limit 1""", (MIN_REPORT_SECONDS,)).fetchone()
        return row[0] if row else None

    def reported(self, number):
        with self.db:
            self.db.execute("update incidents set notified=? where id=?", (self.now(), number))

    def export_summary(self, path, group=None, metrics=None):
        rows = self.db.execute("""select i.id, i.started, i.recovered, i.reason,
            i.maintenance_until is not null as planned,
            (select count(sent) from requests where incident=i.id) as sent
            from incidents i order by i.id desc limit 10""")
        summary = {"asOf": self.now(), "items": [dict(row) for row in rows]}
        if metrics is not None:
            summary["gateway"] = {**metrics, **self.availability(summary["asOf"])}
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(summary), encoding="utf-8")
        if group is not None:
            import grp
            os.chown(tmp, -1, grp.getgrnam(group).gr_gid)
            tmp.chmod(0o640)
        tmp.replace(path)

    def detail(self, number):
        row = self.db.execute("select * from incidents where id=?", (number,)).fetchone()
        if not row:
            return "Инцидент не найден."
        first, sent, last, total, delivered, users, errors = self.db.execute("""
            select min(received), min(sent), max(sent), count(*), count(sent),
                   count(distinct caller), coalesce(sum(errors),0) from requests where incident=?""",
            (number,)).fetchone()
        end = row["recovered"] or self.now()
        state = "🔴 Сбой продолжается" if row["recovered"] is None else "🟢 Сервис восстановлен"
        lines = [f"{state} · #{number} · МСК", f"Обнаружен: {stamp(row['started'])}",
                 f"Причина: {row['reason']}", f"Простой: {duration(row['started'], end)}",
                 f"Восстановление: {stamp(row['recovered'])}",
                 f"Первый принятый запрос после сбоя: {stamp(row['first_success'])}"]
        if row["maintenance_until"] is not None:
            lines.append(f"Плановое обслуживание до {stamp(row['maintenance_until'])}")
            if end >= row["maintenance_until"]:
                lines.append("Сбой вышел за пределы окна обслуживания")
        if row["prior_note"]:
            lines.extend(["", row["prior_note"], "Далее только точный учёт:"])
        lines.extend(["", f"Первый запрос: {stamp(first)}", f"Первая заглушка: {stamp(sent)}",
                      f"Последняя заглушка: {stamp(last)}"])
        if sent is not None:
            lines.append(f"От первой заглушки до восстановления или сейчас: {duration(sent, end)}")
        lines.extend([f"Запросов: {total} · Заглушек отправлено: {delivered}",
                      f"Уникальных пользователей: {users}", f"Ошибок отправки: {errors}"])
        return "\n".join(lines)

    def report(self, arg=""):
        if arg:
            if not arg.isascii() or not arg.isdigit() or len(arg) > 18:
                return "Пример: /incidents 1"
            return self.detail(int(arg))
        recent = self.db.execute("select * from incidents order by id desc limit 6").fetchall()
        if not recent:
            return "Сбоев пока не зарегистрировано."
        lines = [self.detail(recent[0]["id"])]
        if len(recent) > 1:
            lines.append("\nПредыдущие инциденты · МСК")
            for row in recent[1:]:
                lines.append(f"#{row['id']} · {stamp(row['started'])} · {duration(row['started'], row['recovered'])}")
        lines.append("\nПо номеру: /incidents 1")
        return "\n".join(lines)
