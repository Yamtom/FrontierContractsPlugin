import io
import json
import sqlite3
import tempfile
import time
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

import playtest

CONFIG = Path(__file__).parents[1] / "src/main/resources/config.yml"
REPORT = ["Останній раунд · варіант B · завершено", "| Один | B | 7 / 11 / 15 | 18 / 32 | 2 / 2 | | |",
          "| Два | B | — / — / — | — / — | 0 / 0 | | |", "Другий матеріал в одному селі: так, 347 с · партій: 1"]


def answers(understood: bool | None, hint: str = "") -> dict:
    return {"answers": {playtest.QUESTIONS[0]: "дошки | 16"}, "understood": understood, "hint": hint}


class PlaytestTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.kit = Path(folder.name)
        plugin = self.kit / "snapshot" / playtest.PLUGIN
        plugin.mkdir(parents=True)
        (self.kit / "snapshot/kit.json").write_text(json.dumps({"villages": []}), "utf-8")
        (plugin / "config.yml").write_text(CONFIG.read_text("utf-8"), "utf-8")
        with sqlite3.connect(plugin / "orders.db") as db:
            db.execute("CREATE TABLE playtest_rounds(variant TEXT)")
        db.close()

    def session(self, variant="A", players=("Один", "Два")):
        session = playtest.Session(self.kit, variant, list(players))
        session.sent = []
        session.command = session.sent.append
        return session

    def played(self, variant, players=("Один", "Два"), said=None):
        session = self.session(variant, players)
        session.prepare()
        session.data.update(report=REPORT, answers=said or {})
        session.keep_database()
        session.write()
        return session

    def test_variants_differ_only_in_the_workshop_switch(self):
        texts = {}
        for variant in "AB":
            session = self.session(variant)
            session.prepare()
            texts[variant] = (session.dir / playtest.PLUGIN / "config.yml").read_text("utf-8").splitlines()
        changed = [(a, b) for a, b in zip(texts["A"], texts["B"], strict=True) if a != b]
        self.assertEqual([("      enabled: false", "      enabled: true")], changed)

    def test_each_session_starts_clean_and_sees_the_finished_ones(self):
        first = self.played("A")
        second = self.session("B")
        self.assertEqual("02-B", second.name)
        second.prepare()
        kept = list((second.dir / playtest.PLUGIN / "playtests").iterdir())
        self.assertEqual(["01-A.db"], [f.name for f in kept])
        self.assertFalse((first.dir / playtest.PLUGIN / "playtests").exists())

    def test_a_repeated_pair_and_a_repeated_order_are_pointed_out(self):
        self.assertEqual("", self.session("A").doubt())
        self.played("A")
        self.assertIn("вже грала", self.session("A", ("два", "Один")).doubt())
        self.assertEqual("", self.session("B").doubt())
        self.assertEqual(2, self.session("B", ("один", "Два")).data["session"])
        self.played("B")
        self.assertIn("починали", self.session("A", ("Три", "Чотири")).doubt())
        self.assertEqual("", self.session("B", ("Три", "Чотири")).doubt())

    def test_the_record_fills_the_observation_table(self):
        self.played("A")
        session = self.played("B", said={"Один": answers(True, "про рахунок"), "Два": answers(None)})
        text = (session.results / "02-B.md").read_text("utf-8")
        rows = [line for line in text.splitlines() if line.startswith("| ")]
        self.assertEqual("| Один | сесія 2 / B | 7 / 11 / 15 | 18 / 32 | 2 / 2 | дошки / 16 / — | про рахунок |", rows[1])
        self.assertEqual({7}, {row.count("|") - 1 for row in rows})

    def test_understanding_counts_everyone_who_was_asked(self):
        self.played("A", said={"Один": answers(False), "Два": answers(True)})
        self.played("B", said={"Один": answers(True), "Два": answers(None)})
        self.assertEqual({"A": (1, 2), "B": (1, 1)}, playtest.understanding(self.kit / "results"))

    def test_counterbalanced_rounds_keep_all_scripted_answers_by_variant(self):
        first = ("One", "Two")
        second = ("Three", "Four")
        for variant, pair, scores in (
            ("A", first, (True, False)),
            ("B", first, (True, True)),
            ("B", second, (True, True)),
            ("A", second, (False, False)),
        ):
            self.assertEqual("", self.session(variant, pair).doubt())
            self.played(variant, pair, {player: answers(score) for player, score in zip(pair, scores, strict=True)})
        results = self.kit / "results"
        self.assertEqual(["01-A", "02-B", "03-B", "04-A"], sorted(p.stem for p in results.glob("*.md")))
        self.assertEqual({"A": (1, 4), "B": (4, 4)}, playtest.understanding(results))

    def test_waiting_players_only_watch_and_a_misspelt_name_is_let_in(self):
        session = self.session("A", ("petro", "Olia"))
        session.prepare()
        for line in ("Olia joined the game", "Disconnecting Petro (/127.0.0.1:5): You are not whitelisted on this server!",
                     "<Olia> petro joined the game", "Olia left the game", "System chat: Petro joined the game",
                     "Olia joined the game"):
            session.events.put(("server", line))
        with redirect_stdout(io.StringIO()):
            session.gather()
        self.assertEqual(["Petro", "Olia"], session.data["players"])
        self.assertEqual({"Petro", "Olia"}, session.online)
        allowed = json.loads((session.dir / "whitelist.json").read_text("utf-8"))
        self.assertEqual({"uuid": "b6d48e43-d550-3242-8f9c-52fdb87c0977", "name": "Petro"}, allowed[0])
        self.assertEqual(["gamemode spectator Olia", "whitelist reload", "gamemode spectator Petro",
                          "gamemode spectator Olia"], session.sent)

    def test_the_host_can_stop_a_round_but_not_lose_a_played_one(self):
        session = self.session()
        session.events.put(("host", "Стоп"))
        with self.assertRaises(playtest.Stopped):
            session.wait("Done", 5)
        session.over = session.saved = True
        session.began = time.monotonic()
        for event in (("end", ""), ("host", "пізня нотатка")):
            session.events.put(event)
        original = session.next

        def later(until):
            if session.asking:
                session.events.put(("host", "стоп"))
            return original(until)

        session.next = later
        with redirect_stdout(io.StringIO()):
            self.assertEqual("стоп", session.ask("Причина?"))
        self.assertEqual([(0, "пізня нотатка")], session.data["notes"])

    def test_an_interrupt_after_the_signal_still_saves_the_round(self):
        def close(session):
            session.over = True
            raise KeyboardInterrupt

        def gather(session):
            session.online.update(session.players)

        nothing = {name: lambda *_: None for name in ("start", "wait", "check_villages", "join", "ask", "play")}
        with patch.multiple(playtest.Session, **nothing, gather=gather, close=close), \
                redirect_stdout(io.StringIO()) as shown:
            self.assertEqual(1, playtest.run(self.kit, "A", ["Один", "Два"]))
        self.assertIn("збережено", shown.getvalue())
        self.assertEqual({"01-A.db", "01-A.json", "01-A.md"}, {f.name for f in (self.kit / "results").iterdir()})

    def test_a_pair_that_saw_the_board_is_not_a_first_acquaintance_again(self):
        def stopped(began):
            def play(session):
                session.began = began
                raise playtest.Stopped("ведучий зупинив сесію")

            def gather(session):
                session.online.update(session.players)

            nothing = {name: lambda *_: None for name in ("prepare", "start", "wait", "check_villages", "join", "ask")}
            with patch.multiple(playtest.Session, **nothing, gather=gather, play=play), \
                    redirect_stdout(io.StringIO()) as shown:
                self.assertEqual(1, playtest.run(self.kit, "B", ["Один", "Два"]))
            return shown.getvalue()

        self.assertIn("повтор варіанта B", stopped(time.monotonic()))
        self.assertNotIn("вже бачила дошку", stopped(None))
        self.assertEqual([], [*(self.kit / "results").iterdir()])

    def test_unusable_names_are_asked_for_again(self):
        typed = ["А", "Steve steve", "b", "Steve  Alex"]
        with patch("builtins.input", side_effect=typed), redirect_stdout(io.StringIO()) as shown:
            self.assertEqual(("B", ["Steve", "Alex"]), playtest.chosen(["A", "Нік1", "Нік2"]))
        self.assertEqual(2, shown.getvalue().count("справжні ніки"))
        self.assertEqual(("A", ["Steve", "Alex"]), playtest.chosen(["а", "Steve", "Alex"]))

    def test_a_note_finished_after_the_signal_is_not_an_answer(self):
        session = self.session()
        session.prepare()
        session.over = session.saved = True
        session.began = time.monotonic()
        typed = iter(["Два пішов до другого села", "", *["камінь"] * 4, "ой", "т", "ні",
                      *["дошки"] * 4, "н", "так", "про рахунок"])
        original = session.next

        def host(until):
            if session.asking:
                session.events.put(("host", next(typed)))
            return original(until)

        session.next = host
        with redirect_stdout(io.StringIO()):
            session.interview()
        self.assertEqual([(0, "Два пішов до другого села")], session.data["notes"])
        saved = json.loads((session.results / "01-A.json").read_text("utf-8"))["answers"]
        self.assertEqual([(True, ""), (False, "про рахунок")], [(a["understood"], a["hint"]) for a in saved.values()])
        self.assertEqual({"камінь"}, {*saved["Один"]["answers"].values()})


if __name__ == "__main__":
    unittest.main()
