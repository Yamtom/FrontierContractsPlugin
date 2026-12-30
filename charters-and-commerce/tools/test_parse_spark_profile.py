"""Перевірка parse_spark_profile.py на штучних профілях: python charters-and-commerce/tools/test_parse_spark_profile.py"""

import contextlib
import io
import json
import sqlite3
import struct
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import parse_spark_profile as spark

DAY = 86_400_000
START = 1_798_511_084_770


def varint(n: int) -> bytes:
    out = b""
    while n > 127:
        out += bytes([n & 127 | 128])
        n >>= 7
    return out + bytes([n])


def num(field: int, n: int) -> bytes:
    return varint(field << 3) + varint(n)


def real(field: int, x: float) -> bytes:
    return varint(field << 3 | 1) + struct.pack("<d", x)


def blob(field: int, data) -> bytes:
    data = data.encode() if isinstance(data, str) else data
    return varint(field << 3 | 2) + varint(len(data)) + data


def doubles(values) -> bytes:
    return struct.pack(f"<{len(values)}d", *values)


def profile(folder: Path, name: str, villager=(0.2, 0.2, 0.2, 0.2, 0.2), tick=None, mspt=6.0, players=2, start=START,
            version="0.3.2", villagers=14, ticks=1200, session_ticks=None, interval=4000) -> Path:
    """Дерево tickServer > tickNonPassenger > Villager.tick; числа — мс/тік у кожній хвилині."""
    count = len(villager)
    online = [players] * count if isinstance(players, int) else players
    tick = tick or [mspt] * count

    def node(cls, method, per_tick, children):
        return blob(3, blob(3, cls) + blob(4, method) + blob(8, doubles([x * ticks for x in per_tick]))
                    + blob(9, b"".join(varint(c) for c in children)))

    thread = (blob(1, "Server thread")
              + node("net.minecraft.world.entity.npc.villager.Villager", "tick", villager, [])
              + node("net.minecraft.server.level.ServerLevel", "tickNonPassenger", [x * 4 for x in villager], [0])
              + node("net.minecraft.server.MinecraftServer", "tickServer", tick, [1])
              + blob(4, doubles([60_000.0] * count)) + blob(5, varint(2)))
    counts = b"".join(blob(2, blob(1, k) + num(2, v)) for k, v in (("villager", villagers), ("zombie_villager", 1)))
    meta = (num(2, start) + num(3, interval) + blob(8, blob(8, num(1, 900) + counts)) + num(11, start + count * 60_000)
            + num(12, session_ticks or ticks * count)
            + blob(13, blob(1, "c") + blob(2, blob(1, "ChartersAndCommerce") + blob(2, version))))
    data = blob(1, meta) + blob(2, thread) + blob(6, b"".join(varint(i + 1) for i in range(count)))
    for i in range(count):
        data += blob(7, num(1, i + 1) + blob(2, num(1, ticks) + real(5, mspt) + (num(7, online[i]) if online[i] else b"") + num(10, 1300)))
    path = folder / name
    path.write_bytes(data)
    return path


class ParseSparkProfile(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dir = Path(temp.name)
        self.base = spark.parse_profile(profile(self.dir, "base"))

    def control(self, **options):
        return spark.parse_profile(profile(self.dir, "control", **{"start": START + 8 * DAY, "version": "0.3.4", **options}))

    def failed(self, control, use=None, base=None):
        return [text for passed, text in spark.check_control(base or self.base, control, use) if not passed]

    def verdict(self, control, base=None):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            spark.print_compare(base or self.base, control, spark.judge(base or self.base, control, None))
        return out.getvalue()

    def test_time_is_divided_by_the_ticks_that_have_data(self):
        long_session = spark.parse_profile(profile(self.dir, "session", session_ticks=99_170))
        self.assertEqual(6000, long_session["ticks"])
        self.assertAlmostEqual(0.2, long_session["villager_ms_per_tick"])
        self.assertAlmostEqual(25.0, long_session["villager_pct_tick_entities"])

    def test_villagers_are_counted_without_zombies(self):
        self.assertEqual((14, 1), (self.base["villager_entity_count"], self.base["zombie_villager_count"]))
        self.assertEqual(1300, self.base["loaded_chunks"])

    def test_a_sampler_in_step_with_the_tick_is_unreliable(self):
        self.assertTrue(self.base["reliable"])
        for interval, good in ((10_000, False), (5_000, False), (4_000, True), (3_700, True)):
            with self.subTest(interval):
                self.assertEqual(good, self.control(interval=interval)["reliable"])

    def test_a_sampled_tick_far_from_the_measured_one_is_unreliable(self):
        self.assertFalse(self.control(tick=[10, 0.1, 10, 0.1, 10])["reliable"])
        self.assertFalse(self.control(tick=[18.0] * 5)["reliable"])

    def test_minutes_without_players_do_not_count(self):
        empty = self.control(players=0)
        self.assertEqual(0, empty["minutes_with_players"])
        self.assertIsNone(empty["reliable"])
        self.assertTrue(self.failed(empty))

    def test_a_proper_control_is_accepted(self):
        self.assertEqual([], self.failed(self.control()))

    def test_each_condition_is_checked(self):
        for options, word in (({"start": START + 6 * DAY}, "доби після бази"), ({"version": "0.3.2"}, "Скрипторій є з"),
                              ({"players": 1}, "повних хвилин"), ({"villager": (0.2,) * 3}, "повних хвилин"),
                              ({"tick": [10, 0.1, 10, 0.1, 10]}, "НЕНАДІЙНИЙ")):
            with self.subTest(options):
                failed = self.failed(self.control(**options))
                self.assertEqual(1, len(failed), failed)
                self.assertIn(word, failed[0])

    def test_the_base_is_checked_too(self):
        short = spark.parse_profile(profile(self.dir, "short", villager=(0.2,)))
        self.assertIn("повних хвилин", self.failed(self.control(), base=short)[0])
        self.assertIn("зарано", self.verdict(self.control(villager=(2.0,) * 5), base=short))
        late = spark.parse_profile(profile(self.dir, "late", version="0.3.4"))
        self.assertIn("Скрипторій є з", self.failed(self.control(), base=late)[0])

    def test_only_minutes_with_the_same_players_are_compared(self):
        mixed = self.control(villager=(0.4,) * 5 + (0.0,) * 3 + (0.9,) * 4, players=[2] * 5 + [0] * 3 + [1] * 4)
        text = self.verdict(mixed)
        self.assertIn("| `Villager`, мс/тік | 0.200 | 0.400 | +0.200 |", text)
        self.assertIn("зріс (+0.200", text)

    def test_minutes_without_villagers_prove_nothing(self):
        away = self.control(villager=(0.0,) * 10)
        self.assertIn("із селянами поруч: 5 і 0", self.failed(away)[0])
        self.assertIn("зарано", self.verdict(away))
        partly = self.verdict(self.control(villager=(0.0,) * 6 + (1.9,) * 4))
        self.assertIn("| `Villager`, мс/тік | 0.200 | 1.900 | +1.700 |", partly)
        self.assertIn("✗ приріст", partly)

    def judged(self, **options):
        return spark.judge(self.base, self.control(**options), None)["verdict"]

    def test_only_a_hall_sized_growth_fails(self):
        self.assertIn("✓ приріст", self.verdict(self.control(villager=(0.4,) * 5)))
        self.assertIn("✗ приріст", self.verdict(self.control(villager=(1.9,) * 5)))
        self.assertIn("ознаку успіху виконано", self.verdict(self.control(villager=(0.4,) * 5)))
        self.assertIn("НЕ виконано", self.verdict(self.control(villager=(1.9,) * 5)))

    def test_the_whole_error_interval_decides_not_the_average(self):
        # середнє зросло на 0,45, але справжнє може бути й більшим за поріг
        near = self.control(villager=(0.55, 0.75, 0.6, 0.7, 0.65))
        self.assertEqual("unclear", spark.judge(self.base, near, None)["verdict"])
        self.assertIn("? приріст", self.verdict(near))
        self.assertEqual("unclear", self.judged(villager=(0.05, 3.0, 0.05, 3.0, 0.05)))
        # розкид великий, та навіть найменше можливе зростання вже як у зали
        self.assertEqual("fail", self.judged(villager=(0.15, 2.2, 2.3, 2.2, 2.2, 2.2, 2.3, 0.15, 2.2, 0.15)))

    def test_minutes_far_from_the_village_do_not_dilute_a_hall(self):
        far = (0.025,) * 7
        self.assertEqual("unfit", self.judged(villager=far + (0.8, 0.9, 0.85)))
        self.assertEqual("unfit", self.judged(villager=(0.003,) * 10))
        self.assertEqual("fail", self.judged(villager=far + (0.9, 0.95, 0.9, 0.95)))
        # селяни поруч, а зала — лише три хвилини з десяти: середнє мале, та «пройдено» казати не можна
        partly = self.control(villager=(0.05,) * 7 + (0.8, 0.9, 0.85))
        self.assertEqual("unclear", spark.judge(self.base, partly, None)["verdict"])
        self.assertIn("? у середньому приріст малий, але 3 хв", self.verdict(partly))
        self.assertEqual("pass", self.judged(villager=(0.2,) * 9 + (0.8,)))

    def test_minutes_that_villagers_themselves_made_jerky_are_not_forgotten(self):
        heavy = {"villager": (0.2,) * 8 + (6.0, 6.0), "tick": [6.0] * 8 + [11.8] * 2}
        self.assertTrue(self.control(**heavy)["reliable"])
        self.assertEqual("unclear", self.judged(**heavy))
        # сервер зупинився сам, і на селян припала лише частка зайвого часу
        self.assertEqual("pass", self.judged(villager=(0.2,) * 8 + (2.0, 2.0), tick=[6.0] * 8 + [20.0] * 2))
        self.assertEqual("pass", self.judged(**heavy | {"players": [2] * 8 + [1] * 2}))

    def test_days_are_never_rounded_up_to_the_goal(self):
        early = START + 7 * DAY - 60 * 60_000
        self.assertIn("контроль через 6.9 доби", self.failed(self.control(start=early))[0])
        waiting = spark.evaluate_readiness(self.base, now_ms=early)
        self.assertIn("минуло 6.9 / 7", [c["text"] for c in waiting["checks"] if not c["ok"]][0])

    def test_many_villagers_fail_whatever_their_time(self):
        self.assertEqual("pass", self.judged(villagers=25))
        self.assertEqual("fail", self.judged(villagers=26))

    def test_villagers_gone_at_the_end_are_unknown_not_few(self):
        self.assertEqual("unclear", self.judged(villagers=0))
        self.assertIn("? скільки селян, невідомо", self.verdict(self.control(villagers=0)))

    def test_one_stalled_minute_is_dropped_not_the_whole_profile(self):
        stalled = self.control(villager=(0.2,) * 9 + (5.0,), tick=[6.0] * 9 + [20.0])
        self.assertTrue(stalled["reliable"])
        self.assertEqual([], self.failed(stalled))
        text = self.verdict(stalled)
        self.assertIn("відкинуто хвилин із ривками: 1", text)
        self.assertIn("| Хвилин | 5 | 9 | +4 |", text)
        self.assertIn("| `Villager`, мс/тік | 0.200 | 0.200 | +0.000 |", text)
        self.assertFalse(self.control(villager=(0.2,) * 9, tick=[6.0] * 6 + [20.0] * 3)["reliable"])

    def test_notes_name_what_the_profile_cannot_show(self):
        few = self.control(villagers=2)
        few["plugin_versions"]["YMCAdventure"] = "1.1.0"
        text = self.verdict(few)
        self.assertIn("! використання Скрипторію не перевірено", text)
        self.assertIn("селян завантажено 2 проти 14", text)
        self.assertIn("YMCAdventure не було → 1.1.0", text)
        self.assertNotIn("селян завантажено", self.verdict(self.control()))
        self.assertNotIn("змінилося", self.verdict(self.control()))

    def test_no_verdict_from_an_unfit_control(self):
        self.assertIn("Висновок робити зарано", self.verdict(self.control(version="0.3.2")))

    def test_a_change_within_the_spread_is_no_change(self):
        self.assertIn("не змінився", self.verdict(self.control(villager=(0.1, 0.3, 0.15, 0.3, 0.2))))
        self.assertIn("зріс", self.verdict(self.control(villager=(0.9, 1.0, 0.9, 1.0, 0.9))))
        self.assertIn("зменшився", self.verdict(self.control(villager=(0.05, 0.06, 0.05, 0.06, 0.05))))

    def test_a_week_of_ordered_books_is_read_from_the_database(self):
        db = self.dir / "orders.db"
        con = sqlite3.connect(db)
        con.execute("CREATE TABLE orders(id INTEGER)")
        con.commit()
        at = START + 8 * DAY
        self.assertIn("стара копія", self.failed(self.control(), spark.scriptorium_use(db, at))[0])
        con.execute("CREATE TABLE transcription_jobs(started_at INTEGER)")
        con.commit()
        self.assertIn("orders.db-wal", self.failed(self.control(), spark.scriptorium_use(db, at))[0])
        con.executemany("INSERT INTO transcription_jobs VALUES(?)",
                        [((at - 7 * DAY) // 1000,), ((at - DAY) // 1000,), ((at + DAY) // 1000,)])
        con.commit()
        con.close()
        use = spark.scriptorium_use(db, at)
        self.assertEqual(2, use["jobs"])
        self.assertEqual(7.0, use["days"])
        self.assertFalse(use["old"])
        self.assertIsNotNone(use["first_utc"])
        self.assertEqual([], self.failed(self.control(), use))

    def test_the_free_copy_is_told_apart_from_orders(self):
        db = self.dir / "free.db"
        con = sqlite3.connect(db)
        con.execute("CREATE TABLE settlement_samples(job_id INTEGER)")
        con.execute("CREATE TABLE transcription_jobs(job_id INTEGER, started_at INTEGER)")
        con.executemany("INSERT INTO settlement_samples VALUES(?)", [(1,), (None,)])
        con.executemany("INSERT INTO transcription_jobs VALUES(?,?)",
                        [(1, START // 1000), (2, START // 1000 + 60), (3, (START + 3 * DAY) // 1000)])
        con.commit()
        con.close()
        use = spark.scriptorium_use(db, START + 8 * DAY)
        self.assertEqual((3, 1, 2, 8.0), (use["jobs"], use["free"], use["active_days"], use["days"]))
        self.assertIn("замовлено 2, безкоштовних 1, днів із книгами 2", spark.use_text(use))
        self.assertEqual(6.9, spark.scriptorium_use(db, START + 7 * DAY - 60_000)["days"])

    def test_sharing_counts_only_orders_of_someone_elses_find(self):
        db = self.dir / "shared.db"
        con = sqlite3.connect(db)
        self.addCleanup(con.close)
        con.execute("CREATE TABLE orders(id INTEGER)")
        con.commit()
        self.assertIsNone(spark.sharing(db))
        con.execute("CREATE TABLE settlement_samples(sample_id INTEGER PRIMARY KEY,pool,enchantment_key,level,"
                    "actor,actor_name,job_id)")
        con.execute("CREATE TABLE transcription_jobs(job_id INTEGER PRIMARY KEY,pool,enchantment_key,level,actor)")
        con.commit()
        self.assertEqual(0, spark.sharing(db)["finds"])
        con.executemany("INSERT INTO settlement_samples VALUES(?,?,?,?,?,?,?)", [
            (1, "a", "mending", 1, "u1", "Steve", 1),
            (2, "a", "mending", 1, "u2", "Alex", None),  # пізніший зразок не змінює першовідкривача
            (3, "a", "unbreaking", 3, "u1", "Steve", 2),
            (4, "b", "mending", 1, "u2", "Alex", 3)])
        con.executemany("INSERT INTO transcription_jobs VALUES(?,?,?,?,?)", [
            (1, "a", "mending", 1, "u1"), (2, "a", "unbreaking", 3, "u1"), (3, "b", "mending", 1, "u2"),
            (4, "a", "mending", 1, "u2"), (5, "a", "mending", 1, "u2"), (6, "a", "unbreaking", 3, "u1")])
        con.commit()
        self.assertEqual({"finds": 3, "handed": [("Alex", 2), ("Steve", 2)], "used_by_others": 1,
                          "orders_by_others": 2, "players_using_others": 1, "own_orders": 1},
                         spark.sharing(db))

    def test_readiness_tracks_base_db_and_7_day_window(self):
        db = self.dir / "orders.db"
        con = sqlite3.connect(db)
        con.execute("PRAGMA user_version=5")
        con.execute("CREATE TABLE orders(id INTEGER)")
        con.commit()
        r_old = spark.evaluate_readiness(self.base, db, now_ms=START + 1 * DAY)
        self.assertTrue(r_old["base_valid"])
        self.assertFalse(r_old["ready"])
        self.assertTrue(any("без таблиці transcription_jobs" in c["text"] for c in r_old["checks"]))

        con.execute("PRAGMA user_version=8")
        con.execute("CREATE TABLE transcription_jobs(started_at INTEGER)")
        con.commit()
        r_zero = spark.evaluate_readiness(self.base, db, now_ms=START + 2 * DAY)
        self.assertFalse(r_zero["ready"])
        self.assertTrue(any("0 книг" in c["text"] for c in r_zero["checks"]))

        first_ts = (START + 1 * DAY) // 1000
        con.execute("INSERT INTO transcription_jobs VALUES(?)", (first_ts,))
        con.commit()
        r_wait = spark.evaluate_readiness(self.base, db, now_ms=START + 4 * DAY)
        self.assertFalse(r_wait["ready"])
        self.assertIsNotNone(r_wait["earliest_control_from_scriptorium_utc"])

        r_capture = spark.evaluate_readiness(self.base, db, now_ms=START + 9 * DAY)
        self.assertEqual(("capture", None), (r_capture["status"], r_capture["compare_command"]))
        ctrl = self.control(start=START + 9 * DAY)
        r_ready = spark.evaluate_readiness(self.base, db, ctrl=ctrl, now_ms=START + 9 * DAY)
        self.assertTrue(r_ready["ready"])
        self.assertEqual("compare", r_ready["status"])
        self.assertIn(ctrl["file"], r_ready["compare_command"])
        con.close()

    def test_an_old_profile_on_the_server_does_not_stop_the_clock(self):
        db = self.dir / "week.db"
        con = sqlite3.connect(db)
        con.execute("CREATE TABLE transcription_jobs(started_at INTEGER)")
        con.execute("INSERT INTO transcription_jobs VALUES(?)", ((START + DAY) // 1000,))
        con.commit()
        con.close()
        old = self.control(start=START + DAY // 2)
        waiting = spark.evaluate_readiness(self.base, db, old, now_ms=START + 5 * DAY)
        self.assertEqual("wait", waiting["status"])
        self.assertIn("4.0 доби тому", waiting["checks"][-1]["text"])
        self.assertIsNotNone(waiting["earliest_control_utc"])
        due = spark.evaluate_readiness(self.base, db, old, now_ms=START + 9 * DAY)
        self.assertEqual(("recapture", False), (due["status"], due["ready"]))
        alone = spark.evaluate_readiness(self.base, db, self.control(start=START + 9 * DAY, players=1), now_ms=START + 9 * DAY)
        self.assertEqual("recapture", alone["status"])
        self.assertIn("повних хвилин", [c["text"] for c in alone["checks"] if not c["ok"]][0])

    def test_readiness_says_when_the_books_were_not_checked(self):
        r = spark.evaluate_readiness(self.base, now_ms=START + 10 * DAY)
        self.assertEqual("capture", r["status"])
        self.assertIn("не перевірено", r["notes"][0])

    def test_readiness_rejects_invalid_base(self):
        late = spark.parse_profile(profile(self.dir, "late_base", version="0.3.4"))
        r = spark.evaluate_readiness(late, now_ms=START + 10 * DAY)
        self.assertFalse(r["base_valid"])
        self.assertFalse(r["ready"])

    def command(self, *args):
        return subprocess.run([sys.executable, spark.__file__, *map(str, args)], capture_output=True, text=True, encoding="utf-8")

    def test_write_report_writes_markdown_output(self):
        base_file = profile(self.dir, "wr_base", version="0.3.2")
        ctrl_file = profile(self.dir, "wr_ctrl", start=START + 8 * DAY, version="0.3.4")
        report_file = self.dir / "out" / "compare.md"
        res = self.command("--compare", base_file, ctrl_file, "--write-report", report_file)
        self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
        saved = report_file.read_text(encoding="utf-8")
        self.assertIn("| Метрика | База | Контроль | Δ |", saved)
        self.assertEqual(saved, res.stdout)

    def test_exit_codes_and_json_carry_the_same_verdict(self):
        base = profile(self.dir, "b")
        for name, options, verdict, code in (("good", {}, "pass", 0), ("hall", {"villager": (1.9,) * 5}, "fail", 0),
                                             ("away", {"villagers": 0}, "unclear", 1), ("old", {"version": "0.3.2"}, "unfit", 1)):
            with self.subTest(name):
                ctrl = profile(self.dir, name, **{"start": START + 8 * DAY, "version": "0.3.4", **options})
                self.assertEqual(code, self.command("--compare", base, ctrl).returncode)
                res = self.command("--compare", base, ctrl, "--json")
                self.assertEqual((code, verdict), (res.returncode, json.loads(res.stdout)["verdict"]))

    def test_a_missing_or_broken_database_is_a_setup_error(self):
        base = profile(self.dir, "b")
        broken = self.dir / "broken.db"
        broken.write_bytes(b"not a database" * 100)
        for db in (self.dir / "none.db", broken):
            for extra in ((), ("--write-report", self.dir / "r.md")):
                with self.subTest(db=db.name, extra=extra):
                    res = self.command("--readiness", "--base", base, "--db", db, *extra)
                    self.assertEqual(3, res.returncode, res.stderr)
                    self.assertIn(db.name, res.stderr)
                    self.assertNotIn("Traceback", res.stderr)
        self.assertFalse((self.dir / "none.db").exists())

    def test_a_truncated_file_is_named_not_measured(self):
        whole = profile(self.dir, "whole").read_bytes()
        empty = self.dir / "empty"
        empty.write_bytes(b"")
        self.assertEqual(3, self.command(empty).returncode)
        for size in range(1, len(whole), 97):
            cut = self.dir / "cut"
            cut.write_bytes(whole[:size])
            with self.subTest(size), contextlib.redirect_stderr(io.StringIO()) as err:
                try:
                    kept = spark.load(cut)
                except SystemExit as exit_:
                    self.assertEqual(3, exit_.code)
                    self.assertIn("ще раз", err.getvalue())
                else:  # обрізано рівно на межі поля: хвилин без статистики для висновку замало
                    self.assertIsNone(kept["reliable"])


if __name__ == "__main__":
    unittest.main()
