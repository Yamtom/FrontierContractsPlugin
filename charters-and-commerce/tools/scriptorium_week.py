#!/usr/bin/env python3
"""
Підсумок тижневого плейтесту Скрипторію з orders.db: показники для ціни й квоти та одна порада на наступний тиждень.

Використання:
  python scriptorium_week.py --db orders.db [--config config.yml] [--since 2026-12-30T18:00:00+02:00] [--json]

Тиждень починається з першого зразка (або пізнішого --since) і триває 7 діб. Без --config діють типові числа.
Базу лише читає. Скопіюйте orders.db разом з orders.db-wal, інакше останніх записів може не бути.
Пороги пояснено в docs/ORDER-BETA-SCRIPTORIUM-PLAYTEST.uk.md. Код виходу 1 — даних замало, чисел не змінюйте.
"""
from __future__ import annotations

import argparse
import io
import json
import re
import sqlite3
import statistics
import sys
from collections import Counter, defaultdict
from contextlib import redirect_stdout
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from parse_spark_profile import print_sharing, sharing

DAY = 86_400
WEEK = 7 * DAY
DEFAULTS = {"slots": 8, "copies-per-sample": 8, "daily-copies": 2, "emeralds": 4, "emeralds-per-cost": 2}

MIN_PLAYERS, MIN_ORDERS = 2, 10
QUOTA_OFTEN, QUOTA_RARE = 0.5, 0.1  # частка днів із замовленнями, коли гравець вибрав квоту села до кінця
REPEATS_MANY = 0.3                  # частка замовлень, де це вже третя чи пізніша така сама книга гравця
FEW_ORDERS, ENOUGH_BOOKS = 2, 3     # замовлень на гравця за тиждень; різних книг у каталогах


def read_rules(config: Path | None) -> dict[str, int]:
    """Числа з orders.services.scriptorium; те, чого в файлі немає, лишається типовим."""
    rules = dict(DEFAULTS)
    if config is None:
        return rules
    block = re.search(r"^( +)scriptorium:[^\n]*\n((?:\1 +[^\n]*\n|\s*\n|\s*#[^\n]*\n)*)",
                      config.read_text("utf-8-sig").replace("\r\n", "\n") + "\n", re.M)
    if block:
        for key in rules:
            found = re.search(rf"^ {{{len(block[1]) + 1},}}{key}: *(\d+)", block[2], re.M)
            if found:
                rules[key] = int(found[1])
    return rules


def rows(con: sqlite3.Connection, table: str, sql: str, *args: Any) -> list[tuple]:
    return con.execute(sql, args).fetchall() if con.execute(
        "SELECT 1 FROM sqlite_master WHERE name=?", (table,)).fetchone() else []


def measure(db: Path, rules: dict[str, int], since: int | None = None) -> dict[str, Any] | None:
    """None — у базі ще немає зразка, від якого можна почати відлік."""
    con = sqlite3.connect(f"{db.resolve().as_uri()}?mode=ro", uri=True)
    try:
        samples = rows(con, "settlement_samples", "SELECT pool,enchantment_key,level,actor,utc,job_id FROM settlement_samples")
        jobs = rows(con, "transcription_jobs", "SELECT job_id,pool,actor,enchantment_key,level,fee_amount,started_at "
                                               "FROM transcription_jobs ORDER BY started_at,job_id")
        ledger = rows(con, "ledger", "SELECT actor,utc FROM ledger")
        # Село веде власний добовий годинник, доки сервер працює, навіть якщо ніхто нічого не здає.
        clocks = rows(con, "economy_journal", "SELECT max(utc) FROM economy_journal") \
            + rows(con, "village_upkeep", "SELECT max(last) FROM village_upkeep")
        catalog = rows(con, "settlement_catalog", "SELECT pool,copies_left FROM settlement_catalog")
        names = dict(rows(con, "village_names", "SELECT pool,name FROM village_names"))
    finally:
        con.close()
    if not samples:
        return None
    first_sample = min(s[4] for s in samples)
    start = first_sample if since is None else max(first_sample, since)
    end = start + WEEK
    last = max([s[4] for s in samples] + [j[6] for j in jobs] + [row[1] for row in ledger]
               + [row[0] for row in clocks if row[0]])
    free = {s[5] for s in samples}  # безкоштовна копія першовідкривача — не замовлення й не займає квоти
    orders = [j for j in jobs if j[0] not in free and j[6] < end]
    week = [j for j in orders if j[6] >= start]

    participants = {j[2] for j in week} | {s[3] for s in samples if start <= s[4] < end}
    players = {a for a, t in ledger if start <= t < end} | participants
    buying_days, full_days, busiest = set(), set(), 0
    times: dict[tuple, list[int]] = defaultdict(list)
    owned = Counter((j[2], j[3], j[4]) for j in jobs if j[0] in free and j[6] < start)
    repeats = 0
    for job, pool, actor, key, level, _, at in (j for j in jobs if j[6] < end):
        paid = job not in free
        if paid:
            for scope in ((pool, actor), ("", actor)):
                times[scope].append(at)
        if at >= start:
            if paid:
                day = (actor, (at - start) // DAY)
                buying_days.add(day)
                if sum(t > at - DAY for t in times[(pool, actor)]) >= rules["daily-copies"]:
                    full_days.add(day)
                busiest = max(busiest, sum(t > at - DAY for t in times[("", actor)]))
                repeats += owned[(actor, key, level)] >= 2
            owned[(actor, key, level)] += 1
        elif paid:
            owned[(actor, key, level)] += 1
    fees = [j[5] for j in week]
    used = Counter(pool for pool, left in catalog if left > 0)
    by_village = Counter(j[1] for j in week)
    return {
        "from": datetime.fromtimestamp(start, tz=timezone.utc).isoformat(),
        "days": round(max(0, min(last, end) - start) / DAY, 1),
        "window_complete": last >= end,
        "players": len(players),
        "participants": len(participants),
        "buyers": len({j[2] for j in week}),
        "orders": len(week),
        "orders_per_player": round(len(week) / len(players), 1) if players else 0.0,
        "quota_share": round(len(full_days) / len(buying_days), 2) if buying_days else 0.0,
        "busiest_24h": busiest,
        "repeat_share": round(repeats / len(week), 2) if week else 0.0,
        "emeralds": sum(fees),
        "median_price": statistics.median(fees) if fees else 0,
        "books": len({(s[1], s[2]) for s in samples if s[4] < end}),
        "books_out": sum(left == 0 for _, left in catalog),
        "samples": sum(start <= s[4] < end for s in samples),
        "max_slots_used": max(used.values(), default=0),
        "villages": [(names.get(pool, pool), n) for pool, n in by_village.most_common()],
    }


def nothing_yet(db: Path) -> str:
    """Відрізняє «ще ніхто не здав книги» від «копія бази стара або неповна»."""
    con = sqlite3.connect(f"{db.resolve().as_uri()}?mode=ro", uri=True)
    try:
        if not con.execute("SELECT 1 FROM sqlite_master WHERE name='settlement_samples'").fetchone():
            return "У цій базі ще немає Скрипторію: вона від старої версії плагіна. Завантажте свіжу копію orders.db."
        last = rows(con, "ledger", "SELECT max(utc) FROM ledger")
    finally:
        con.close()
    when = lambda t: datetime.fromtimestamp(t).strftime("%d.%m.%Y %H:%M")
    lines = ["Тиждень ще не почався: у цій копії бази немає жодного зразка Скрипторію.",
             f"Копію завантажено {when(db.stat().st_mtime)}, останній внесок гравця в ній: "
             + (when(last[0][0]) if last and last[0][0] else "немає") + ".",
             "Якщо книгу здали пізніше, завантажте свіжу копію разом з orders.db-wal."]
    return "\n".join(lines)


def advice(m: dict[str, Any], rules: dict[str, int]) -> dict[str, Any]:
    """Щонайбільше одна зміна на тиждень: інакше не видно, що саме подіяло."""
    lacks = []
    if not m["window_complete"]:
        lacks.append(f"останній запис у базі — через {m['days']} діб від початку, треба повні 7")
    if m["participants"] < MIN_PLAYERS:
        lacks.append(f"учасників Скрипторію: {m['participants']}, треба щонайменше {MIN_PLAYERS}")
    notes = []
    if lacks:
        return {"enough": False, "change": None, "why": "Замало даних: " + "; ".join(lacks) + ". Чисел не змінюйте.",
                "notes": notes}
    if m["max_slots_used"] >= rules["slots"]:
        notes.append(f"Каталог заповнено ({m['max_slots_used']}/{rules['slots']}). Якщо гравцям відмовляли в новому зразку, "
                     "наступного тижня збільште slots, а не квоту.")
    quota, cost = rules["daily-copies"], rules["emeralds-per-cost"]
    detour = m["busiest_24h"] >= quota * 2  # одне село дає за добу щонайбільше одну квоту
    if detour:
        notes.append(f"Хтось замовив {m['busiest_24h']} копій за добу в різних селах. Квота діє на кожне село окремо, "
                     "тож загальну кількість стримує лише ціна.")
    price_up = {"key": "emeralds-per-cost", "from": cost, "to": cost + 1}
    change, why = None, "Показники в межах норми. Чисел не змінюйте."
    if m["quota_share"] <= QUOTA_RARE and m["orders_per_player"] < FEW_ORDERS:
        if m["books"] < ENOUGH_BOOKS:
            why = "Замовляють мало, але й книг у каталогах мало. Справа не в ціні: бракує зразків."
        elif cost > 1:
            change = {"key": "emeralds-per-cost", "from": cost, "to": cost - 1}
            why = "Книги є, а замовляють рідко. Знижуйте ціну, лише якщо гравці самі назвали її завеликою."
        else:
            why = "Книги є, а замовляють рідко, хоча ціна вже мінімальна. Запитайте гравців, чого бракує."
    elif m["orders"] < MIN_ORDERS:
        return {"enough": False, "change": None, "notes": notes,
                "why": f"Замало даних: замовлень {m['orders']}, треба щонайменше {MIN_ORDERS}. Чисел не змінюйте."}
    elif m["repeat_share"] >= REPEATS_MANY:
        change, why = price_up, "Ті самі книги беруть про запас: копія надто дешева. Квоту не піднімайте."
    elif m["quota_share"] >= QUOTA_OFTEN:
        if detour:
            change, why = price_up, "Квоту вибирають повністю й обходять через інші села, тож діє лише ціна."
        else:
            change = {"key": "daily-copies", "from": quota, "to": quota + 1}
            why = "Квоту часто вибирають повністю, і книги різні. Піднімайте її, лише якщо гравці самі сказали, що квота завадила."
    return {"enough": True, "change": change, "why": why, "notes": notes}


def format_report(m: dict[str, Any], rules: dict[str, int], verdict: dict[str, Any],
                  shared: dict[str, Any] | None = None) -> str:
    percent = lambda share: f"{share * 100:.0f} %"
    lines = [
        f"Тиждень Скрипторію від {m['from']} · записи охоплюють діб: {m['days']} із 7",
        "",
        "| Показник | Значення | Норма |",
        "|---|---:|---|",
        f"| Гравців на дошках · у Скрипторії · покупців | {m['players']} · {m['participants']} · {m['buyers']} | {MIN_PLAYERS}–4 у Скрипторії |",
        f"| Замовлень · на гравця за тиждень | {m['orders']} · {m['orders_per_player']} | від {FEW_ORDERS} на гравця |",
        f"| Дні, коли квоту ({rules['daily-copies']}) вибрано повністю | {percent(m['quota_share'])} "
        f"| {percent(QUOTA_RARE)}–{percent(QUOTA_OFTEN)} |",
        f"| Найбільше копій за добу в усіх селах | {m['busiest_24h']} | менше {rules['daily-copies'] * 2} |",
        f"| Третя й наступні копії тієї самої книги | {percent(m['repeat_share'])} | до {percent(REPEATS_MANY)} |",
        f"| Вилучено смарагдів · медіанна ціна | {m['emeralds']} · {m['median_price']} | порівняти з опитуванням |",
        f"| Різних книг · зразків за тиждень | {m['books']} · {m['samples']} | від {ENOUGH_BOOKS} книг |",
        f"| Найповніший каталог · книг без копій | {m['max_slots_used']}/{rules['slots']} · {m['books_out']} | є вільне місце |",
    ]
    if m["villages"]:
        lines.append("")
        lines.append("Замовлень за селами: " + ", ".join(f"{name} — {n}" for name, n in m["villages"]))
    lines.append("")
    if verdict["change"]:
        c = verdict["change"]
        lines.append(f"Порада: {c['key']}: {c['from']} → {c['to']}. {verdict['why']}")
    else:
        lines.append("Порада: " + verdict["why"])
    for note in verdict["notes"]:
        lines.append("Увага: " + note)
    if shared is not None:
        buf = io.StringIO()
        with redirect_stdout(buf):
            print_sharing(shared)
        lines.append("")
        lines.append(buf.getvalue().rstrip())
    return "\n".join(lines) + "\n"


def format_survey_protocol() -> str:
    return "\n".join([
        "## Опитування гравців (заповнити вручну після тижня гри)",
        "",
        "| Гравець | Смарагди: початок → кінець | Замовив би ще · завадило | Ціна Лагодження | Лишив собі книгу · чому | Інше село | Торгова зала |",
        "|---|---|---|---|---|---|---|",
        "| | | | | | | |",
        "",
    ])


def report(m: dict[str, Any], rules: dict[str, int], verdict: dict[str, Any]) -> None:
    print(format_report(m, rules, verdict), end="")


def main() -> int:
    parser = argparse.ArgumentParser(description="Weekly Scriptorium playtest summary from orders.db.")
    parser.add_argument("--db", type=Path, required=True, help="копія orders.db (разом з orders.db-wal)")
    parser.add_argument("--config", type=Path, help="config.yml сервера, щоб узяти справжні ціну й квоту")
    parser.add_argument("--since", type=datetime.fromisoformat, help="початок тижня з часовим поясом; без нього — перша книга")
    parser.add_argument("--write-report", type=Path, help="зберегти Markdown-звіт і таблицю опитування в цей файл (UTF-8)")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    for file in (args.db, args.config):
        if file is not None and not file.is_file():
            parser.error(f"немає файлу {file}")
    if args.since is not None and args.since.tzinfo is None:
        parser.error("--since потребує часового поясу, наприклад 2026-12-30T18:00:00+02:00")
    rules = read_rules(args.config)
    m = measure(args.db, rules, int(args.since.timestamp()) if args.since else None)
    if m is None:
        print(nothing_yet(args.db))
        return 1
    verdict = advice(m, rules)
    start = int(datetime.fromisoformat(m["from"]).timestamp())
    shared = sharing(args.db, (start, start + WEEK))
    text = format_report(m, rules, verdict, shared)
    if args.write_report is not None:
        args.write_report.parent.mkdir(parents=True, exist_ok=True)
        md = "# Звіт тижневого плейтесту Скрипторію\n\n" + text + "\n" + format_survey_protocol()
        args.write_report.write_text(md, encoding="utf-8")
    if args.json:
        print(json.dumps({"rules": rules, "week": m, "verdict": verdict, "sharing": shared},
                         ensure_ascii=False, indent=2))
    else:
        print(text, end="")
    return 0 if verdict["enough"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
