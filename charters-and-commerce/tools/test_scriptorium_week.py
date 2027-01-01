import io
import re
import sqlite3
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

import scriptorium_week as week

ROOT = Path(__file__).parents[1]
STORE = ROOT / "src/main/java/ua/grigo/charters/orders/OrderStore.java"
CONFIG = ROOT / "src/main/resources/config.yml"
START = 1_800_000_000
DAY = week.DAY


def schema(name: str) -> str:
    """Таблиці беруться зі справжнього коду плагіна, щоб звіт не розійшовся з базою."""
    kind = "VIEW" if name == "settlement_catalog" else "TABLE"
    found = re.search(rf'"""\s*(CREATE {kind} IF NOT EXISTS {name}\b.*?)"""', STORE.read_text("utf-8"), re.S)
    return found[1]


class ScriptoriumWeekTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.db = Path(folder.name) / "orders.db"
        self.con = sqlite3.connect(self.db)
        self.addCleanup(self.con.close)
        self.con.execute("CREATE TABLE ledger(id INTEGER PRIMARY KEY,actor TEXT,utc INTEGER)")
        for name in ("transcription_jobs", "settlement_samples", "settlement_catalog"):
            self.con.execute(schema(name))
        self.jobs = 0

    def order(self, actor, at, book="mending", pool="a", fee=12):
        self.jobs += 1
        self.con.execute("INSERT INTO transcription_jobs(job_id,pool,actor,enchantment_key,level,fee_item,fee_amount,"
                         "started_at,ready_at) VALUES(?,?,?,?,1,'EMERALD',?,?,?)",
                         (self.jobs, pool, actor, book, fee, int(START + at), int(START + at) + 1800))
        return self.jobs

    def sample(self, actor, at, book="mending", pool="a", copies=100):
        job = self.order(actor, at, book, pool, 0)
        self.con.execute("INSERT INTO settlement_samples(pool,enchantment_key,level,actor,actor_name,copies,reputation,"
                         "job_id,utc) VALUES(?,?,1,?,?,?,0,?,?)", (pool, book, actor, actor, copies, job, int(START + at)))

    def result(self, **rules):
        self.con.execute("INSERT INTO ledger(actor,utc) VALUES('u1',?)", (START + 7 * DAY,))
        self.con.commit()
        rules = week.DEFAULTS | rules
        m = week.measure(self.db, rules)
        return m, week.advice(m, rules)

    def test_empty_or_old_database_has_no_week(self):
        self.con.execute("INSERT INTO ledger(actor,utc) VALUES('u1',?)", (START,))
        self.con.commit()
        self.assertIsNone(week.measure(self.db, week.DEFAULTS))
        self.assertIn("ще не почався", week.nothing_yet(self.db))
        self.assertIn(week.datetime.fromtimestamp(START).strftime("%d.%m.%Y %H:%M"), week.nothing_yet(self.db))
        old = self.db.with_name("old.db")
        con = sqlite3.connect(old)
        con.execute("CREATE TABLE orders(id INTEGER)")
        con.commit()
        con.close()
        self.assertIsNone(week.measure(old, week.DEFAULTS))
        self.assertIn("старої версії", week.nothing_yet(old))

    def test_free_copy_is_neither_order_nor_quota(self):
        self.sample("u1", 0)
        self.order("u1", 60)
        m, _ = self.result()
        self.assertEqual((1, 0.0, 12), (m["orders"], m["quota_share"], m["emeralds"]))

    def test_quota_is_a_rolling_day_per_village(self):
        self.sample("u1", 0)
        self.order("u2", 0.9 * DAY)
        self.order("u2", 1.1 * DAY)  # інша доба тижня, але менше 24 годин: квоту вибрано
        self.order("u2", 3 * DAY)
        self.order("u2", 3 * DAY + 9, pool="b")  # інше село має власну квоту
        m, _ = self.result()
        self.assertEqual((round(1 / 3, 2), 2), (m["quota_share"], m["busiest_24h"]))

    def test_different_books_at_full_quota_raise_the_quota(self):
        for n in range(4):
            self.sample("u1", n, f"b{n}")
        for day in range(6):
            for n in range(2):
                self.order("u2", day * DAY + 100 + n, f"b{day}{n}")
        m, verdict = self.result()
        self.assertEqual(1.0, m["quota_share"])
        self.assertEqual({"key": "daily-copies", "from": 2, "to": 3}, verdict["change"])

    def test_hoarding_one_book_raises_the_price_even_at_full_quota(self):
        self.sample("u1", 0)
        for day in range(6):
            for n in range(2):
                self.order("u2", day * DAY + 100 + n)
        m, verdict = self.result()
        self.assertEqual((12, round(10 / 12, 2)), (m["orders"], m["repeat_share"]))
        self.assertEqual("emeralds-per-cost", verdict["change"]["key"])
        self.assertEqual(3, verdict["change"]["to"])

    def test_going_round_villages_raises_the_price_not_the_quota(self):
        self.sample("u1", 0)
        for pool in "abc":
            for n in range(4):
                self.order("u2", 2 * DAY + n, f"{pool}{n}", pool)
        m, verdict = self.result()
        self.assertEqual(12, m["busiest_24h"])
        self.assertEqual("emeralds-per-cost", verdict["change"]["key"])
        self.assertTrue(any("різних селах" in note for note in verdict["notes"]))

    def test_two_villages_are_enough_to_go_round_the_quota(self):
        self.sample("u1", 0)
        for day in range(1, 7):
            for pool in "ab":
                for n in range(2):
                    self.order("u2", day * DAY + n, f"{pool}{day}{n}", pool)
        m, verdict = self.result()
        self.assertEqual(4, m["busiest_24h"])
        self.assertEqual("emeralds-per-cost", verdict["change"]["key"])

    def test_one_book_in_another_village_is_not_a_detour(self):
        self.sample("u1", 0)
        for day in range(1, 7):
            for n in range(2):
                self.order("u2", day * DAY + n, f"a{day}{n}")
        self.order("u2", 3 * DAY + 5, "b", "b")
        m, verdict = self.result()
        self.assertEqual(3, m["busiest_24h"])
        self.assertEqual("daily-copies", verdict["change"]["key"])
        self.assertEqual([], verdict["notes"])

    def test_few_orders_lower_the_price_only_when_there_is_something_to_buy(self):
        self.sample("u1", 0)
        self.order("u2", 100)
        self.assertIsNone(self.result()[1]["change"])
        self.sample("u1", 200, "flame")
        self.sample("u1", 300, "power")
        self.assertEqual({"key": "emeralds-per-cost", "from": 2, "to": 1}, self.result()[1]["change"])
        self.assertIsNone(self.result(**{"emeralds-per-cost": 1})[1]["change"])

    def test_short_week_or_one_player_gives_no_advice(self):
        self.sample("u1", 0)
        for n in range(12):
            self.order("u1", n * 60)
        self.con.commit()
        m = week.measure(self.db, week.DEFAULTS)
        verdict = week.advice(m, week.DEFAULTS)
        self.assertFalse(verdict["enough"])
        self.assertIn("учасників Скрипторію: 1", verdict["why"])
        self.assertIn("діб", verdict["why"])

    def test_quiet_last_days_still_count_while_the_server_runs(self):
        self.sample("u1", 0)
        for n in range(10):
            self.order("u2", n * 0.4 * DAY, f"b{n}")
        self.con.execute("CREATE TABLE village_upkeep(pool TEXT PRIMARY KEY,last INTEGER NOT NULL)")
        self.con.execute("INSERT INTO village_upkeep VALUES('a',?)", (START + 5 * DAY,))
        self.con.commit()
        short = week.measure(self.db, week.DEFAULTS)
        self.assertEqual(5.0, short["days"])
        self.assertIn("останній запис у базі — через 5.0 діб", week.advice(short, week.DEFAULTS)["why"])
        self.con.execute("UPDATE village_upkeep SET last=?", (START + 8 * DAY,))
        self.con.commit()
        full = week.measure(self.db, week.DEFAULTS)
        self.assertEqual(7.0, full["days"])
        self.assertTrue(week.advice(full, week.DEFAULTS)["enough"])

    def test_week_requires_all_seven_days_and_two_scriptorium_participants(self):
        self.sample("u1", 0)
        self.con.execute("INSERT INTO ledger(actor,utc) VALUES('board-only',?)", (START + 7 * DAY - 1,))
        self.con.commit()
        m = week.measure(self.db, week.DEFAULTS)
        self.assertEqual(7.0, m["days"])
        self.assertFalse(m["window_complete"])
        self.assertEqual((2, 1), (m["players"], m["participants"]))
        self.assertFalse(week.advice(m, week.DEFAULTS)["enough"])
        self.con.execute("INSERT INTO ledger(actor,utc) VALUES('board-only',?)", (START + 7 * DAY,))
        self.con.commit()
        m = week.measure(self.db, week.DEFAULTS)
        self.assertTrue(m["window_complete"])
        self.assertFalse(week.advice(m, week.DEFAULTS)["enough"])

    def test_an_order_without_a_sample_cannot_start_the_clock(self):
        self.order("u2", 0)
        self.con.commit()
        self.assertIsNone(week.measure(self.db, week.DEFAULTS))
        self.sample("u1", DAY)
        self.con.commit()
        m = week.measure(self.db, week.DEFAULTS, START)
        self.assertEqual(0, m["orders"])
        self.assertEqual(START + DAY, int(week.datetime.fromisoformat(m["from"]).timestamp()))

    def test_sharing_counts_only_paid_orders_in_the_reviewed_week(self):
        self.sample("u1", 0)
        self.order("u2", 1)
        self.order("u2", DAY)
        self.order("u3", 8 * DAY)
        self.con.commit()
        shared = week.sharing(self.db, (START + DAY, START + 8 * DAY))
        self.assertEqual(1, shared["finds"])
        self.assertEqual(1, shared["orders_by_others"])
        self.assertEqual(1, shared["players_using_others"])

    def test_orders_after_the_week_do_not_count_and_full_catalog_is_noted(self):
        for n in range(8):
            self.sample("u1", n, f"b{n}")
        self.order("u2", 100, "b0")
        self.order("u2", 8 * DAY, "b0")
        m, verdict = self.result()
        self.assertEqual((1, 7.0, 8), (m["orders"], m["days"], m["max_slots_used"]))
        self.assertTrue(any("slots" in note for note in verdict["notes"]))

    def test_rules_come_from_the_shipped_config(self):
        self.assertEqual(week.DEFAULTS, week.read_rules(CONFIG))
        changed = self.db.with_name("config.yml")
        changed.write_text(CONFIG.read_text("utf-8").replace("daily-copies: 2", "daily-copies: 5"), "utf-8")
        self.assertEqual(5, week.read_rules(changed)["daily-copies"])

    def test_command_prints_table_and_exit_code(self):
        self.sample("u1", 0)
        self.con.commit()
        out = io.StringIO()
        with patch("sys.argv", ["x", "--db", str(self.db), "--config", str(CONFIG)]), redirect_stdout(out):
            self.assertEqual(1, week.main())
        self.assertIn("Замало даних", out.getvalue())
        self.assertIn("| Показник |", out.getvalue())

    def test_automated_seven_day_multiplayer_acceptance_and_report(self):
        self.con.execute("CREATE TABLE village_names(pool TEXT PRIMARY KEY,name TEXT NOT NULL)")
        self.con.executemany("INSERT INTO village_names VALUES(?,?)", [("a", "Лугоград"), ("b", "Янтарокент")])
        # 4 зразки у 2 селах від 2 гравців
        self.sample("u1", 0, "mending", "a")
        self.sample("u1", 60, "efficiency", "a")
        self.sample("u2", 120, "sharpness", "b")
        self.sample("u2", 180, "unbreaking", "b")
        # 14 платних замовлень протягом 7 діб від 3 гравців без зловживання квотою
        orders = [
            ("u2", 0.5 * DAY, "mending", "a", 9),
            ("u3", 0.8 * DAY, "mending", "a", 9),
            ("u3", 1.2 * DAY, "efficiency", "a", 11),
            ("u1", 1.6 * DAY, "sharpness", "b", 11),
            ("u2", 2.1 * DAY, "unbreaking", "b", 10),
            ("u3", 2.5 * DAY, "sharpness", "b", 11),
            ("u1", 3.1 * DAY, "unbreaking", "b", 10),
            ("u2", 3.7 * DAY, "efficiency", "a", 11),
            ("u3", 4.2 * DAY, "unbreaking", "b", 10),
            ("u1", 4.8 * DAY, "mending", "a", 9),
            ("u2", 5.3 * DAY, "sharpness", "b", 11),
            ("u3", 5.9 * DAY, "efficiency", "a", 11),
            ("u1", 6.4 * DAY, "efficiency", "a", 11),
            ("u2", 7.0 * DAY + 60, "mending", "a", 9),
        ]
        # 13 замовлень всередині 7 діб + 1 запис після 7-ї доби закриває вікно
        for actor, offset, book, pool, fee in orders:
            self.order(actor, offset, book, pool, fee)
        self.con.commit()

        report_file = self.db.parent / "nested" / "scriptorium-week.md"
        out = io.StringIO()
        with patch("sys.argv", ["x", "--db", str(self.db), "--config", str(CONFIG), "--write-report", str(report_file)]), redirect_stdout(out):
            self.assertEqual(0, week.main())
        self.assertTrue(report_file.is_file())
        md = report_file.read_text("utf-8")
        self.assertIn("# Звіт тижневого плейтесту Скрипторію", md)
        self.assertIn("| Показник |", md)
        self.assertIn("Лугоград", md)
        self.assertIn("Янтарокент", md)
        self.assertIn("Чи гравці діляться знахідками:", md)
        self.assertIn("## Опитування гравців", md)
        self.assertIn("Показники в межах норми", md)


if __name__ == "__main__":
    unittest.main()
