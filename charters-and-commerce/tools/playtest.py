"""Одна сесія плейтесту теслярської майстерні за docs/ORDER-ALPHA-PLAYTEST.uk.md.

    python playtest.py              питає варіант і ніки
    python playtest.py A Steve Alex

Скрипт бере чисту копію знімка, запускає тестовий Paper, розставляє учасників, видає їм речі, веде 15 хвилин
і записує відповіді ведучого. Кожна сесія лишає в results/ базу (NN-A.db), дані (NN-A.json) і протокол (NN-A.md).
Їх збережено ще до опитування, тож закрите вікно не губить зіграного.
Попередні бази скрипт передає плагіну, тому /orders playtest summary рахує всі сесії разом.

Тека набору: snapshot/ (світ, plugins/, config/, kit.json), runtime/ (libraries, versions, cache), sessions/, results/.
"""

from __future__ import annotations

import hashlib
import json
import os
import queue
import re
import shutil
import socket
import sqlite3
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path

ROUND_SECONDS = 900
PLUGIN = Path("plugins/ChartersAndCommerce")
CARPENTRY = re.compile(r"(\n    carpentry:\n      enabled: )(?:true|false)\n")
TASK = "Знайдіть, чим допомогти селу, отримайте оплату й вирішіть, що робити далі."
QUESTIONS = (
    "Що сталося з колодами?",
    "Чим тепер платить село й чому?",
    "Де твоя оплата?",
    "Заради яких угод ти ще будував би торгову залу?",
)
UNDERSTOOD = {
    "A": "Правильно пояснили, що колоди пішли в запас села й після цього село платило ними? (т/н)",
    "B": "Правильно пояснили, що з колод зробили дошки й після цього село платило ними? (т/н)",
}
PRESENCE = re.compile(r"^(?:System chat: )?(\w+) (joined|left) the game$")


class Stopped(Exception):
    """15 хвилин не дограли, тож у підсумок сесія не йде."""


class Session:
    def __init__(self, kit: Path, variant: str, players: list[str]):
        self.kit, self.variant, self.players = kit, variant, players
        self.info = json.loads((kit / "snapshot/kit.json").read_text("utf-8"))
        self.results = kit / "results"
        self.results.mkdir(exist_ok=True)
        done = [int(m[1]) for f in self.results.iterdir() if (m := re.match(r"(\d+)-[AB]\.", f.name))]
        self.name = f"{max(done, default=0) + 1:02d}-{variant}"
        self.dir = kit / "sessions" / f"{self.name}-{time.strftime('%Y%m%d-%H%M%S')}"
        self.events: queue.Queue[tuple[str, str]] = queue.Queue()
        self.server: subprocess.Popen[bytes] | None = None
        self.online: set[str] = set()
        self.began: float | None = None
        self.asking = self.over = self.saved = False
        self.data = {"variant": variant, "players": self.players, "session": 1 + len(self.earlier()),
                     "report": [], "notes": [], "answers": {}}

    def past(self) -> list[dict]:
        return [json.loads(f.read_text("utf-8")) for f in sorted(self.results.glob("*.json"))]

    def earlier(self) -> list[str]:
        """Варіанти, які ця пара вже пройшла."""
        return [d["variant"] for d in self.past() if pair(d["players"]) == pair(self.players)]

    def doubt(self) -> str:
        """Чому ця сесія зіпсує порівняння; порожньо, якщо все гаразд."""
        if self.variant in self.earlier():
            return f"Ця пара вже грала варіант {self.variant}. Повтор не додає нової пари."
        first = {}
        for data in self.past():
            first.setdefault(pair(data["players"]), data["variant"])
        if first and pair(self.players) not in first and {*first.values()} == {self.variant}:
            return f"Попередні пари теж починали з варіанта {self.variant}. Нова пара має почати з іншого."
        return ""

    def prepare(self) -> None:
        """Свіжа копія знімка; варіанти різняться одним перемикачем."""
        shutil.copytree(self.kit / "snapshot", self.dir)
        config = self.dir / PLUGIN / "config.yml"
        text = config.read_text("utf-8")
        text, changed = CARPENTRY.subn(rf"\g<1>{'true' if self.variant == 'B' else 'false'}\n", text)
        if changed != 1:
            raise SystemExit(f"Не знайдено orders.rotation.carpentry.enabled у {config}")
        config.write_text(text, "utf-8")
        for base in sorted(self.results.glob("*.db")):
            (self.dir / PLUGIN / "playtests").mkdir(exist_ok=True)
            shutil.copy(base, self.dir / PLUGIN / "playtests")
        self.allow()

    def allow(self) -> None:
        """Білий список пише скрипт: команда whitelist add плутає petro і Petro, а сервер їх розрізняє."""
        people = [{"uuid": str(uuid.UUID(bytes=hashlib.md5(f"OfflinePlayer:{player}".encode()).digest(), version=3)),
                   "name": player} for player in self.players]
        (self.dir / "whitelist.json").write_text(json.dumps(people), "utf-8")

    def start(self) -> None:
        java, paper = ((self.kit / self.info[name]).resolve() for name in ("java", "paper"))
        self.server = subprocess.Popen(
            [str(java), "-Xms1G", "-Xmx2G", "-Dstdout.encoding=UTF-8", f"-DbundlerRepoDir={self.kit / 'runtime'}",
             "-jar", str(paper), "--nogui"],
            cwd=self.dir, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        threading.Thread(target=self.read_server, daemon=True).start()
        threading.Thread(target=self.read_host, daemon=True).start()

    def read_server(self) -> None:
        for raw in self.server.stdout:
            line = re.sub(r"\x1b\[[0-9;]*m", "", raw.decode("utf-8", "replace")).rstrip()
            line = re.sub(r"^\[\d\d:\d\d:\d\d (\w+)]: ", lambda m: "" if m[1] == "INFO" else m[1] + " ", line)
            self.events.put(("server", line))
        self.events.put(("end", ""))

    def read_host(self) -> None:
        for line in sys.stdin:
            self.events.put(("host", line.strip()))

    def command(self, text: str) -> None:
        self.server.stdin.write((text + "\n").encode("ascii"))
        self.server.stdin.flush()

    def next(self, until: float) -> tuple[str, str] | None:
        """Наступна подія або None, коли час вийшов. Після 15 хвилин «стоп» уже нічого не скасовує."""
        try:
            kind, line = self.events.get(timeout=max(0.0, until - time.monotonic()))
        except queue.Empty:
            return None
        if kind == "end" and not self.saved:
            raise Stopped("сервер зупинився, дивіться " + str(self.dir / "logs/latest.log"))
        if kind == "host" and line.lower() in ("стоп", "stop") and not self.over:
            raise Stopped("ведучий зупинив сесію")
        if kind == "server" and (who := PRESENCE.match(line)):
            if who[2] == "left":
                self.online.discard(who[1])
            else:
                self.online.add(who[1])
                if not self.began:  # глядач не може відкрити дошку до старту
                    self.command(f"gamemode spectator {who[1]}")
            if self.began and not self.over:
                self.note(f"{who[1]} {'повернувся на сервер' if who[2] == 'joined' else 'вийшов із сервера'}")
        if kind == "host" and line and self.began and not self.asking:
            self.note(line)
        return kind, line

    def note(self, text: str) -> None:
        self.data["notes"].append((int(time.monotonic() - self.began), text))

    def wait(self, pattern: str, seconds: float) -> str:
        until = time.monotonic() + seconds
        while event := self.next(until):
            if event[0] == "server" and re.search(pattern, event[1]):
                return event[1]
        raise Stopped(f"за {seconds:.0f} с сервер не відповів: {pattern}")

    def ask(self, text: str) -> str:
        """Відповідь ведучого. Набране до запитання відповіддю не стає."""
        while not self.events.empty():
            self.next(time.monotonic())
        print(text, end=" ", flush=True)
        self.asking = True
        try:
            while True:
                if (event := self.next(time.monotonic() + 3600)) and event[0] == "host":
                    return event[1]
        finally:
            self.asking = False

    def output(self, command: str, first: str) -> list[str]:
        """Рядки відповіді від першого, що збігся. Плагін відповідає з іншого потоку, тож кінець — секунда тиші."""
        self.command(command)
        lines = [self.wait(first, 20)]
        while event := self.next(time.monotonic() + 1):
            if event[0] == "server":
                lines.append(event[1])
        return lines

    def check_villages(self) -> None:
        """Стартові умови з протоколу: інакше сесії не порівнювані."""
        workshop = "Майстерня: очікує колод (0/4)"
        for village in self.info["villages"]:
            self.command(f"orders seed {village['pool']} COBBLESTONE 12")
            self.wait("поповнено", 20)
            shown = "\n".join(self.output(f"orders debug {village['pool']}", "^Фонд: "))
            for text in village["expected"]:
                if text not in shown:
                    raise Stopped(f"стартові умови не ті, немає «{text}»:\n{shown}")
            if len(re.findall(r"^#\d+ ", shown, re.M)) != 1:
                raise Stopped(f"на дошці має бути одна картка:\n{shown}")
            if village["profile"] == "TAIGA" and (workshop in shown) != (self.variant == "B"):
                raise Stopped(f"майстерня не відповідає варіанту {self.variant}:\n{shown}")

    def join(self) -> None:
        for rule in ("time set 1000", "weather clear", "gamerule advance_time false", "gamerule advance_weather false"):
            self.command(rule)
        addresses = sorted({a for a in socket.gethostbyname_ex(socket.gethostname())[2] if not a.startswith("127.")})
        port = self.info["port"]
        print(f"\nЗаходьте на сервер: localhost:{port}" + "".join(f" або {a}:{port}" for a in addresses)
              + f"\nПотрібен клієнт Java Edition {self.info['paper'].split('-')[1]}. До старту учасники лише спостерігають.")

    def gather(self) -> None:
        shown, until = None, time.monotonic() + 1800
        while missing := [p for p in self.players if p not in self.online]:
            if missing != shown:
                print("Чекаю на: " + ", ".join(missing), flush=True)
                shown = missing
            if not (event := self.next(until)):
                raise Stopped("учасники не зайшли за 30 хвилин")
            if event[0] == "server" and re.search(r"^Disconnecting |lost connection: ", event[1]):
                self.refused(event[1])

    def refused(self, line: str) -> None:
        """Сервер розрізняє великі й малі літери ніка, а ведучий міг помилитися."""
        print("  " + line, flush=True)
        for i, player in enumerate(self.players):
            real = re.search(rf"\b{player}\b", line, re.I)
            if real and real[0] != player:
                self.players[i] = real[0]
                self.allow()
                self.command("whitelist reload")
                print(f"  Нік пишеться «{real[0]}». Тепер його дозволено, нехай учасник зайде ще раз.", flush=True)

    def place(self) -> None:
        """Однакова відстань від дзвона й однакові речі."""
        bell = " ".join(map(str, self.info["bell"]))
        for player, (x, y, z) in zip(self.players, self.info["places"]):
            for command in (f"gamemode survival {player}", f"clear {player}",
                            f"tp {player} {x + 0.5} {y} {z + 0.5} facing {bell}",
                            *(f"give {player} {item}" for item in self.info["items"])):
                self.command(command)

    def play(self) -> None:
        """15 хвилин за годинником плагіна. Усе, що пише ведучий, стає нотаткою з часом."""
        self.place()
        self.command("orders playtest start " + " ".join(self.players))
        started = self.wait("Почався раунд|Гравця немає на сервері", 20)
        if f"варіант {self.variant} " not in started:
            raise Stopped(started)
        self.began = time.monotonic()
        print(f"\n{started}\nЗачитайте вголос: «{TASK} {self.info['neighbour']}»\n"
              "Пишіть сюди нотатки, скрипт поставить час. «стоп» перериває сесію без результату.", flush=True)
        for minute in range(1, ROUND_SECONDS // 60 + 1):
            while event := self.next(self.began + minute * 60):
                if event[0] == "server" and (PRESENCE.match(event[1]) or re.search("^WARN|^ERROR|^Увага:|^У базі вже є", event[1])):
                    print(f"  [{int(time.monotonic() - self.began)} с] {event[1]}", flush=True)
            if minute % 5 == 0:
                print(f"  минуло {minute} хв", flush=True)

    def close(self) -> list[str]:
        """Кінець гри для обох одночасно: заміри, зупинка сервера й збереження — до першого запитання."""
        self.over = True
        print("\nЧас вийшов. Зберігаю результат, не закривайте вікно…", flush=True)
        self.command('tellraw @a "\\u0427\\u0430\\u0441 \\u0432\\u0438\\u0439\\u0448\\u043e\\u0432. \\u0414\\u044f\\u043a\\u0443\\u0454\\u043c\\u043e!"')
        for player in self.players:
            self.command(f"gamemode spectator {player}")
        summary: list[str] = []
        try:
            self.data["report"] = self.output("orders playtest", "^Останній раунд")
            summary = self.output("orders playtest summary", "^=== Підсумок|^Завершених раундів")
        except Stopped as reason:
            print(f"Заміри з консолі не отримано ({reason}), але база сесії збережеться.")
        self.save()
        return summary

    def save(self) -> None:
        self.finish()
        self.write()
        self.keep_database()
        self.saved = True

    def interview(self) -> None:
        """Записує кожну відповідь одразу."""
        while late := self.ask("\nСервер зупинено, результат збережено. Розпитайте учасників поодинці.\n"
                               "Порожній Enter — перейти до запитань:"):
            self.note(late)  # нотатку дописували, коли пролунав сигнал
        for player in self.players:
            print(f"\n{player}:")
            said = self.data["answers"][player] = {"answers": {}, "understood": None, "hint": ""}
            for question in QUESTIONS:
                said["answers"][question] = self.ask("  " + question)
                self.write()
            said["understood"] = self.yes(UNDERSTOOD[self.variant])
            self.write()
            if self.yes("Чи підказували під час гри? (т/н)"):
                said["hint"] = self.ask("  Що саме підказали?") or "без опису"
            self.write()

    def yes(self, question: str) -> bool:
        while (answer := self.ask("  " + question).lower()[:1]) not in ("т", "н"):
            pass
        return answer == "т"

    def finish(self) -> None:
        if self.server and self.server.poll() is None:
            try:
                self.command("stop")
                self.server.wait(60)
            except (OSError, subprocess.TimeoutExpired):
                self.server.kill()
                self.server.wait()

    def keep_database(self) -> None:
        # backup() переносить і те, що могло лишитися в журналі WAL.
        source = sqlite3.connect(self.dir / PLUGIN / "orders.db")
        target = sqlite3.connect(self.results / f"{self.name}.db")
        source.backup(target)
        target.execute("PRAGMA journal_mode=DELETE")
        source.close()
        target.close()

    def write(self) -> None:
        text = json.dumps(self.data, ensure_ascii=False, indent=2)
        (self.results / f"{self.name}.json").write_text(text, "utf-8")
        (self.results / f"{self.name}.md").write_text(record(self.name, self.data), "utf-8")


def pair(players: list[str]) -> frozenset[str]:
    """Ведучий міг записати нік в іншому регістрі."""
    return frozenset(player.casefold() for player in players)


def cell(text: object) -> str:
    return str(text or "—").replace("|", "/").replace("\n", " ")


def record(name: str, data: dict) -> str:
    """Протокол сесії з рядками форми спостережень."""
    lines = [f"# Сесія {name}: {', '.join(data['players'])}", "",
             "| Пара / учасник | Порядок / варіант | Дошка / перша здача / закриття | Повернення / новий внесок "
             "| Різних потреб / сіл | Що сталося з колодами й оплатою | Підказка / причина зупинки |",
             "|---|---|---|---|---|---|---|"]
    for row in (line for line in data["report"] if line.startswith("| ")):
        cells = row.split("|")
        said = data["answers"].get(cells[1].strip(), {"answers": {}, "hint": ""})
        logs, payment = (cell(said["answers"].get(question)) for question in QUESTIONS[:2])
        cells[2] = f" сесія {data['session']} / {data['variant']} "
        cells[6:] = [f" {logs} / {payment} ", f" {cell(said['hint'])} ", ""]
        lines.append("|".join(cells))
    lines += ["", *(line for line in data["report"] if line.startswith("Другий матеріал")), ""]
    for player, said in data["answers"].items():
        lines += [f"**{player}**", *(f"- {q} {a or '—'}" for q, a in said["answers"].items())]
        if said["understood"] is not None:
            lines.append(f"- Зміну {'пояснив правильно' if said['understood'] else 'не пояснив'}.")
        lines.append("")
    if data["notes"]:
        lines += ["Нотатки ведучого:", "", *(f"- {second} с: {text}" for second, text in data["notes"])]
    return "\n".join(lines).rstrip() + "\n"


def understanding(results: Path) -> dict[str, tuple[int, int]]:
    """U для кожного варіанта: скільки учасників правильно пояснили зміну, з усіх опитаних."""
    counts = {"A": (0, 0), "B": (0, 0)}
    for file in sorted(results.glob("*.json")):
        data = json.loads(file.read_text("utf-8"))
        yes, everyone = counts[data["variant"]]
        said = [a["understood"] for a in data["answers"].values() if a["understood"] is not None]
        counts[data["variant"]] = (yes + sum(said), everyone + len(said))
    return counts


def run(kit: Path, variant: str, players: list[str]) -> int:
    session = Session(kit, variant, players)
    if doubt := session.doubt():
        print(doubt)
        if input("Почати все одно? (т/н) ").strip().lower()[:1] != "т":
            return 2
    print(f"Сесія {session.name}. Готую чисту копію знімка й запускаю сервер…", flush=True)
    session.prepare()
    try:
        session.start()
        session.wait(r"^Done \(", 180)
        session.check_villages()
        session.join()
        while not {*session.players} <= session.online:
            session.gather()
            session.ask("\nУсі на місці. Enter — розставити учасників і почати 15 хвилин:")
        session.play()
        summary = session.close()
        session.interview()
    except (Stopped, KeyboardInterrupt) as reason:
        if session.over:
            if not session.saved:
                session.save()
            print(f"\nОпитування перервано. Зіграну сесію збережено: {session.results / (session.name + '.md')}")
        else:
            print(f"\nСесію перервано: {reason or 'Ctrl+C'}. У підсумок вона не йде.")
            if session.began:
                print(f"Ця пара вже бачила дошку, тож повтор варіанта {variant} не буде для неї першим знайомством. "
                      "Візьміть іншу пару або допишіть це в протокол.")
        return 1
    finally:
        session.finish()
    print("\n" + "\n".join(summary))
    print("Правильно пояснили зміну: " + ", ".join(
        f"U_{v} = {yes}/{everyone}" for v, (yes, everyone) in understanding(session.results).items()))
    hinted = [f.stem for f in sorted(session.results.glob("*.json"))
              if any(a["hint"] for a in json.loads(f.read_text("utf-8"))["answers"].values())]
    if hinted:
        print("Була підказка, тож за протоколом «так» у цих сесіях до P не зараховуйте: " + ", ".join(hinted))
    print(f"Протокол: {session.results / (session.name + '.md')}")
    return 0


def chosen(args: list[str]) -> tuple[str, list[str]]:
    """Варіант і двоє гравців; питає, доки не отримає придатні."""
    while True:
        if args:
            variant, players = args[0].upper().replace("А", "A").replace("В", "B"), args[1:]
            if (variant in ("A", "B") and len(players) == len(pair(players)) == 2
                    and all(re.fullmatch(r"\w{3,16}", player, re.ASCII) for player in players)):
                return variant, players
            print("Потрібні варіант A або B і справжні ніки двох різних гравців, як у грі: латинські літери, цифри, _.")
        args = [input("Варіант (A чи B): ").strip(), *input("Ніки двох гравців через пробіл: ").split()]


def main(args: list[str]) -> int:
    sys.stdout.reconfigure(encoding="utf-8")
    kit = Path(__file__).resolve().parent
    return run(kit, *chosen(args))


if __name__ == "__main__":
    code = main(sys.argv[1:])
    sys.stdout.flush()
    os._exit(code)  # потік, що чекає на введення ведучого, не дав би завершитися звичайно
