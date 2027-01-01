#!/usr/bin/env python3
"""
Одна команда для збору й перевірки контрольного профілю spark + orders.db (Скрипторій).
Завантажує через SFTP (з живого сервера лише читає):
  - найновіший /plugins/spark/*.sparkprofile -> backups/spark-baselines/
  - /plugins/ChartersAndCommerce/orders.db разом з -wal -> backups/spark-baselines/live-db/orders.db (один файл)
Після цього запускає parse_spark_profile.py --readiness, а з --compare ще й порівняння з базою, якщо контроль придатний.
Сам профіль команда не знімає: його записує spark у консолі сервера.

Використання:
  python tools/pull_spark_control.py
  python tools/pull_spark_control.py --compare
  python tools/pull_spark_control.py --compare --profile profile-2027-01-06_18.30.00.sparkprofile
  python tools/pull_spark_control.py --compare --write-report backups/spark-baselines/control.md

База жива: сервер пише в неї під час копіювання. Тому обидва файли беруться двічі, поки дві копії поспіль не збіжаться,
далі копія перевіряється, і лише тоді замінює попередню.
Код виходу: 0 — можна знімати контроль або висновок уже є, 1 — висновку немає чи негодна база, 2 — ще чекати
або зняти новий контроль, 3 — збір не вдався чи немає потрібного файлу.
"""
from __future__ import annotations

import argparse
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
from datetime import datetime
from pathlib import Path
from typing import Any

SERVER_ROOT = Path(r"M:\minecraft-server-a00fe9d0")
BASE_NAME = "baseline-2026-12-29-live-4ms.sparkprofile"
REMOTE_SPARK = "/plugins/spark"
REMOTE_DB = "/plugins/ChartersAndCommerce/orders.db"
PARSER = Path(__file__).with_name("parse_spark_profile.py")
DB_ATTEMPTS = 6


class PullError(Exception):
    """Збір не вдався; попередні копії лишилися на місці."""


def pull_profile(sftp: Any, folder: Path, name: str | None = None) -> Path:
    entries = [e for e in sftp.listdir_attr(REMOTE_SPARK) if e.filename.endswith(".sparkprofile")]
    if not entries:
        raise PullError(f"У {REMOTE_SPARK} немає жодного *.sparkprofile. Зніміть профіль командою з протоколу.")
    entries.sort(key=lambda e: (e.st_mtime or 0, e.filename), reverse=True)
    chosen = entries[0] if name is None else next((e for e in entries if e.filename == name), None)
    if chosen is None:
        raise PullError(f"У {REMOTE_SPARK} немає {name}. Останні: " + ", ".join(e.filename for e in entries[:5]))
    others = [e.filename for e in entries[:5] if e is not chosen]
    if others:
        print("Інші профілі на сервері (вибрати: --profile НАЗВА): " + ", ".join(others))
    target = folder / chosen.filename
    part = target.with_name(target.name + ".part")
    try:
        sftp.get(f"{REMOTE_SPARK}/{chosen.filename}", str(part))
        os.replace(part, target)
    finally:
        part.unlink(missing_ok=True)
    return target


def fetch_db(sftp: Any, folder: Path) -> tuple[bytes, bytes]:
    """orders.db і orders.db-wal; файлу -wal може не бути, якщо сервер зупинено."""
    out = []
    for suffix in ("", "-wal"):
        local = folder / f"part{suffix}"
        try:
            sftp.get(REMOTE_DB + suffix, str(local))
            out.append(local.read_bytes())
        except FileNotFoundError:
            if not suffix:
                raise PullError(f"На сервері немає {REMOTE_DB}.") from None
            out.append(b"")
        finally:
            local.unlink(missing_ok=True)
    return out[0], out[1]


def pull_db(sftp: Any, folder: Path, pause: float = 1.0) -> Path:
    """Цілісна копія живої бази одним файлом. Стара копія зникає лише тоді, коли нова пройшла перевірку."""
    folder.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="orders-", dir=folder.parent))
    try:
        before = fetch_db(sftp, work)
        for attempt in range(DB_ATTEMPTS):
            after = fetch_db(sftp, work)
            if after == before:
                break
            before = after
            time.sleep(pause)
        else:
            raise PullError("База змінювалася під час кожного копіювання. Повторіть за хвилину.")
        copy = work / "orders.db"
        copy.write_bytes(before[0])
        if before[1]:
            (work / "orders.db-wal").write_bytes(before[1])
        try:
            con = sqlite3.connect(copy)
            try:
                # Без цього останні замовлення лишилися б в окремому файлі -wal.
                con.execute("PRAGMA journal_mode=DELETE")
                state = con.execute("PRAGMA integrity_check").fetchone()[0]
                if state == "ok" and not con.execute("SELECT count(*) FROM sqlite_master").fetchone()[0]:
                    state = "у ній немає жодної таблиці"  # порожній файл SQLite вважає справною базою
            finally:
                con.close()
        except sqlite3.DatabaseError as exc:
            state = str(exc)
        if state != "ok":
            raise PullError(f"Копія бази пошкоджена: {state}. Повторіть.")
        # Хвости старої копії до нової не належать, але без них стара втратить останні записи.
        # Тому їх прибрано лише разом із нею: якщо заміна не вдалася, вони повертаються.
        moved = []
        try:
            for old in ("orders.db-wal", "orders.db-shm"):
                if (folder / old).exists():
                    os.replace(folder / old, work / f"old-{old}")
                    moved.append(old)
            os.replace(copy, folder / "orders.db")
        except BaseException:
            for old in moved:
                os.replace(work / f"old-{old}", folder / old)
            raise
    finally:
        shutil.rmtree(work, ignore_errors=True)
    return folder / "orders.db"


def main() -> int:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="replace", line_buffering=True)
    parser = argparse.ArgumentParser(description="Pull latest spark profile + orders.db and evaluate 7-day readiness.")
    parser.add_argument("--server", type=Path, default=SERVER_ROOT, help="локальна тека сервера з tools/sync.py")
    parser.add_argument("--base", type=Path, help=f"базовий профіль; типово {BASE_NAME}")
    parser.add_argument("--output-dir", type=Path, help="окрема локальна тека для копій профілю й бази")
    parser.add_argument("--profile", help="назва профілю на сервері, якщо потрібен не найновіший")
    parser.add_argument("--compare", action="store_true", help="після перевірки готовності порівняти з базою")
    parser.add_argument("--write-report", type=Path, help="зберегти останній звіт у цей файл (UTF-8)")
    args = parser.parse_args()
    report = ["--write-report", str(args.write_report.resolve())] if args.write_report else []
    args.server = args.server.resolve()  # далі робоча тека змінюється
    backups = args.server / "backups" / "spark-baselines"
    folder = args.output_dir.resolve() if args.output_dir else backups
    base = args.base.resolve() if args.base else backups / BASE_NAME
    if not base.is_file():
        print(f"Немає базового профілю {base}.", file=sys.stderr)
        return 3
    folder.mkdir(parents=True, exist_ok=True)

    sys.path.insert(0, str(args.server / "tools"))
    os.chdir(args.server)
    try:
        import sync  # налаштування доступу лежать поруч із ним, а не в репозиторії

        with sync.SFTPSession(sync.load_config()) as sftp:
            control = pull_profile(sftp, folder, args.profile)
            print(f"Профіль: {control.name}, {control.stat().st_size} байтів")
            db = pull_db(sftp, folder / "live-db")
            print(f"База: {db}, стан на {datetime.now():%d.%m.%Y %H:%M}, перевірку цілісності пройдено")
    except Exception as exc:
        print(f"Збір не вдався: {exc}\nПопередні копії не змінено.", file=sys.stderr)
        return 3

    def run(*extra: str) -> int:
        print(flush=True)
        return subprocess.call([sys.executable, str(PARSER), *extra, "--db", str(db), *report])

    code = run("--readiness", "--base", str(base), "--control", str(control))
    if not args.compare:
        return code
    if code:
        print("\nПорівняння пропущено: спершу виконайте умови, позначені ✗.")
        return code
    return run("--compare", str(base), str(control))


if __name__ == "__main__":
    raise SystemExit(main())
