#!/usr/bin/env python3
"""
Автономний (stdlib-only) парсер бінарних профілів spark (.sparkprofile / protobuf SamplerData).
Витягує метадані сервера, сутності (зокрема Villager) та точну частку Villager у tickEntities
із дерева викликів Server thread.

Використання:
  python parse_spark_profile.py <file.sparkprofile> [--json]
  python parse_spark_profile.py --compare <baseline.sparkprofile> <control.sparkprofile> [--db orders.db] [--json]
  python parse_spark_profile.py --readiness --base <baseline.sparkprofile> [--control <file>] [--db orders.db]
До кожного режиму можна додати --write-report <файл>: той самий текст збережеться у UTF-8.

Час рахується по хвилинних вікнах профілю: фоновий профайлер зберігає лише останню годину, тому ділити
на всі тіки сесії не можна. Якщо крок семплера кратний тіку (10 мс і 50 мс), зразки хвилинами влучають
в ті самі точки тіку, і сутності отримують то 0, то 10 мс. Такий профіль позначено ненадійним. Хвилину, де
семпльований тік розходиться з MSPT, який виміряв сам сервер, відкинуто; якщо таких більше чверті, ненадійний увесь.

--compare бере з обох файлів лише повні хвилини з тією самою кількістю гравців, коли поруч були селяни, друкує
таблицю Markdown і перевіряє, чи годяться файли. Рішення спирається на весь інтервал похибки, а не на середнє.
Код виходу: 0 — висновок є (добрий чи поганий), 1 — висновку немає, 3 — файлу немає або він не читається.
--readiness: 0 — можна знімати або порівнювати, 1 — непридатна база, 2 — ще чекати або зняти новий контроль, 3 — те саме.
"""

from __future__ import annotations

import argparse
import contextlib
import gzip
import io
import json
import math
import sqlite3
import statistics
import struct
import sys
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable, Iterator

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
if hasattr(sys.stderr, "reconfigure"):
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")


def read_varint(buf: bytes, pos: int) -> tuple[int, int]:
    val = 0
    shift = 0
    while True:
        b = buf[pos]
        pos += 1
        val |= (b & 0x7F) << shift
        if not (b & 0x80):
            return val, pos
        shift += 7


def iter_fields(buf: bytes) -> Iterator[tuple[int, int, Any]]:
    pos = 0
    end = len(buf)
    while pos < end:
        tag, pos = read_varint(buf, pos)
        field = tag >> 3
        wtype = tag & 7
        if wtype == 0:
            v, pos = read_varint(buf, pos)
            yield field, wtype, v
            continue
        if wtype == 2:
            size, pos = read_varint(buf, pos)
        elif wtype in (1, 5):
            size = 8 if wtype == 1 else 4
        else:
            raise ValueError(f"Unsupported protobuf wire type {wtype} at offset {pos}")
        if pos + size > end:
            raise ValueError(f"поле {field} обірвано на байті {end}")
        yield field, wtype, buf[pos : pos + size]
        pos += size


def parse_packed_doubles(buf: bytes) -> list[float]:
    if not buf:
        return []
    count = len(buf) // 8
    return list(struct.unpack(f"<{count}d", buf[: count * 8]))


def parse_packed_varints(buf: bytes) -> list[int]:
    out: list[int] = []
    pos = 0
    end = len(buf)
    while pos < end:
        v, pos = read_varint(buf, pos)
        out.append(v)
    return out


def decode_str(b: bytes) -> str:
    return b.decode("utf-8", errors="replace")


def parse_platform_stats(buf: bytes) -> dict[str, Any]:
    stats: dict[str, Any] = {
        "players": None,
        "tps": {},
        "mspt": {},
        "memory_used_mb": None,
        "memory_total_mb": None,
        "total_entities": 0,
        "chunks_with_entities": 0,
        "entity_counts": {},
        "worlds": [],
    }
    for f, wt, v in iter_fields(buf):
        if f == 1 and wt == 2:  # MemoryUsage
            for mf, mwt, mv in iter_fields(v):
                if mf == 1 and mwt == 0:
                    stats["memory_used_mb"] = round(mv / (1024 * 1024), 1)
                elif mf == 2 and mwt == 0:
                    stats["memory_total_mb"] = round(mv / (1024 * 1024), 1)
        elif f == 3 and wt == 2:  # Tps
            vals = {}
            for tf, twt, tv in iter_fields(v):
                if twt == 1:
                    vals[tf] = round(struct.unpack("<d", tv)[0], 2)
            stats["tps"] = {
                "last1m": vals.get(1),
                "last5m": vals.get(2),
                "last15m": vals.get(3),
            }
        elif f == 4 and wt == 2:  # Mspt
            for mf, mwt, mv in iter_fields(v):
                if mwt == 2 and mf in (1, 2):
                    label = "last1m" if mf == 1 else "last5m"
                    pvals = {}
                    for pf, pwt, pv in iter_fields(mv):
                        if pwt == 1:
                            pvals[pf] = round(struct.unpack("<d", pv)[0], 2)
                    stats["mspt"][label] = {
                        "min": pvals.get(1),
                        "max": pvals.get(2),
                        "mean": pvals.get(3),
                        "median": pvals.get(4),
                        "p95": pvals.get(5),
                    }
        elif f == 7 and wt == 0:  # playerCount
            stats["players"] = v
        elif f == 8 and wt == 2:  # WorldStatistics
            total_ent = 0
            ecounts: dict[str, int] = {}
            worlds: list[dict[str, Any]] = []
            for wf, wwt, wv in iter_fields(v):
                if wf == 1 and wwt == 0:
                    total_ent = wv
                elif wf == 2 and wwt == 2:  # map<string, int32> entityCounts
                    k = ""
                    c = 0
                    for ef, ewt, ev in iter_fields(wv):
                        if ef == 1 and ewt == 2:
                            k = decode_str(ev)
                        elif ef == 2 and ewt == 0:
                            c = ev
                    if k:
                        ecounts[k] = c
                elif wf == 3 and wwt == 2:  # World entries
                    wname = ""
                    went = 0
                    wchunks = 0
                    for ef, ewt, ev in iter_fields(wv):
                        if ef == 1 and ewt == 2:
                            wname = decode_str(ev)
                        elif ef == 2 and ewt == 0:
                            went = ev
                        elif ef == 3 and ewt == 2:
                            for rf, rwt, rv in iter_fields(ev):
                                if rf == 2 and rwt == 2:
                                    wchunks += 1
                    worlds.append({"name": wname, "entities": went, "chunks": wchunks})
            stats["total_entities"] = total_ent
            stats["entity_counts"] = dict(sorted(ecounts.items(), key=lambda kv: -kv[1]))
            stats["worlds"] = worlds
            stats["chunks_with_entities"] = sum(w["chunks"] for w in worlds)
    return stats


SCRIPTORIUM_SINCE = (0, 3, 4)  # перша версія ChartersAndCommerce з екраном Скрипторію
CONTROL_AFTER_DAYS = 7
MINUTES_NEEDED = 4
VILLAGERS_MAX = 25
CHARTERS_MAX = 0.5  # % потоку сервера
HALL_SIGN_MS = 0.5  # поріг приросту: на тестовому комп’ютері 40 бібліотекарів додають від 1,6 мс/тік
NEARBY_MS = 0.03  # менше дають лише далекі селяни: у живих профілях до 0,025, а поруч від 0,067
HALL_MINUTES = 2  # стільки дорогих хвилин уже не випадковість, навіть якщо середнє мале
JERKY_MAX = 0.25  # більша частка хвилин із ривками робить ненадійним увесь профіль
# Коефіцієнт Стьюдента для 95% за кількістю хвилин мінус один
STUDENT = (12.71, 4.30, 3.18, 2.78, 2.57, 2.45, 2.36, 2.31, 2.26, 2.23, 2.20, 2.18, 2.16, 2.14, 2.13)
FULL_MINUTE_TICKS = 600
TICK_US = 50_000
MAX_GRID_MS = 2.5  # відстань між точками тіку, в які влучає семплер


@dataclass
class Node:
    class_name: str
    method_name: str
    times: list[float]  # мс у кожному часовому вікні
    children: list[int]

    @property
    def total_ms(self) -> float:
        return sum(self.times)


def parse_window(buf: bytes) -> dict[str, Any]:
    """WindowStatistics: що сервер сам виміряв за цю хвилину."""
    names = {1: "ticks", 4: "tps", 5: "mspt_median", 6: "mspt_max", 7: "players", 8: "entities", 10: "chunks", 13: "duration_ms"}
    out: dict[str, Any] = {"ticks": 0, "players": 0, "entities": 0, "chunks": 0, "mspt_median": 0.0}
    for f, wt, v in iter_fields(buf):
        if f in names:
            out[names[f]] = struct.unpack("<d", v)[0] if wt == 1 else v
    return out


def version_tuple(text: str) -> tuple[int, ...]:
    out = []
    for part in text.split("-", 1)[0].split("."):
        if not part.isdigit():
            break
        out.append(int(part))
    return tuple(out)


def is_tick_entities_node(n: Node) -> bool:
    cls = n.class_name.lower()
    m = n.method_name
    if m == "tickNonPassenger" and "serverlevel" in cls:
        return True
    if m == "tickEntities" and "serverlevel" in cls:
        return True
    if "entityticklist" in cls and m == "forEach":
        return True
    return False


def is_level_tick_node(n: Node) -> bool:
    return n.method_name == "tick" and n.class_name.endswith(".ServerLevel")


def is_villager_node(n: Node) -> bool:
    cls = n.class_name
    return cls.endswith(".Villager") or cls.endswith(".AbstractVillager") or "entity.npc.villager.Villager" in cls


def entity_label(n: Node) -> str | None:
    """Клас, чий tick викликав сервер. «Mob» збирає види без власного tick (вівці, корови тощо)."""
    if "world.entity." not in n.class_name and not n.class_name.endswith(".ServerPlayer"):
        return None
    return n.class_name.rsplit(".", 1)[-1].split("$", 1)[0]


def parse_profile(path: Path) -> dict[str, Any]:
    raw = path.read_bytes()
    if raw[:2] == b"\x1f\x8b":
        raw = gzip.decompress(raw)

    meta_bytes = b""
    thread_bytes = b""
    window_ids: list[int] = []
    window_stats: dict[int, dict[str, Any]] = {}
    for f, wt, v in iter_fields(raw):
        if f == 1 and wt == 2:
            meta_bytes = v
        elif f == 2 and wt == 2:
            # Prefer Server thread if multiple threads exist
            tname = ""
            for tf, twt, tv in iter_fields(v):
                if tf == 1 and twt == 2:
                    tname = decode_str(tv)
                    break
            if tname == "Server thread" or not thread_bytes:
                thread_bytes = v
        elif f == 6 and wt == 2:
            window_ids = parse_packed_varints(v)
        elif f == 7 and wt == 2:
            key, stats = 0, b""
            for wf, wwt, wv in iter_fields(v):
                if wf == 1:
                    key = wv
                elif wf == 2 and wwt == 2:
                    stats = wv
            window_stats[key] = parse_window(stats)

    start_ms = 0
    end_ms = 0
    num_ticks = 0
    interval_us = 0
    server_ver = ""
    platform_stats: dict[str, Any] = {}
    plugin_versions: dict[str, str] = {}
    for f, wt, v in iter_fields(meta_bytes):
        if f == 2 and wt == 0:
            start_ms = v
        elif f == 3 and wt == 0:
            interval_us = v
        elif f == 7 and wt == 2:
            parts = {}
            for pf, pwt, pv in iter_fields(v):
                if pwt == 2:
                    parts[pf] = decode_str(pv)
            server_ver = f"{parts.get(2, '')} {parts.get(3, '')}".strip()
        elif f == 8 and wt == 2:
            platform_stats = parse_platform_stats(v)
        elif f == 11 and wt == 0:
            end_ms = v
        elif f == 12 and wt == 0:
            num_ticks = v
        elif f == 13 and wt == 2:  # map<string, PluginOrModMetadata>
            for sf, swt, sv in iter_fields(v):
                if sf == 2 and swt == 2:
                    info = {pf: decode_str(pv) for pf, pwt, pv in iter_fields(sv) if pwt == 2}
                    plugin_versions[info.get(1, "")] = info.get(2, "")

    thread_name = ""
    nodes: list[Node] = []
    root_total_ms = 0.0
    root_times: list[float] = []
    root_children: list[int] = []
    for f, wt, v in iter_fields(thread_bytes):
        if f == 1 and wt == 2:
            thread_name = decode_str(v)
        elif f == 3 and wt == 2:
            cls = ""
            mth = ""
            tms: list[float] = []
            ch: list[int] = []
            for nf, nwt, nv in iter_fields(v):
                if nf == 3 and nwt == 2:
                    cls = decode_str(nv)
                elif nf == 4 and nwt == 2:
                    mth = decode_str(nv)
                elif nf == 8 and nwt == 2:
                    tms = parse_packed_doubles(nv)
                elif nf == 9 and nwt == 2:
                    ch = parse_packed_varints(nv)
            nodes.append(Node(cls, mth, tms, ch))
        elif f == 4 and wt == 2:
            root_times = parse_packed_doubles(v)
            root_total_ms = sum(root_times)
        elif f == 5 and wt == 2:
            root_children = parse_packed_varints(v)

    # Walk tree to accumulate exclusive-non-nested sums for tickEntities, ServerLevel.tick, Villager, and top entity classes.
    tick_entities_ms = 0.0
    level_tick_ms = 0.0
    villager_ms = 0.0
    villager_in_tick_entities_ms = 0.0
    windows = max(1, len(window_ids))
    by_window = {name: [0.0] * windows for name in ("tick", "entities", "villager", "charters", "thread")}

    by_window["thread"][: len(root_times)] = root_times[:windows]

    def add(name: str, n: Node) -> None:
        for i, ms in enumerate(n.times[:windows]):
            by_window[name][i] += ms

    villager_methods: dict[str, float] = {}
    entity_type_ms: dict[str, float] = {}
    plugins_ms: dict[str, float] = {}

    def walk(idx: int, in_te: bool, in_lt: bool, in_vil: bool, counted_entity: bool, counted_plugin: bool,
             in_tick: bool, parent: str) -> None:
        nonlocal tick_entities_ms, level_tick_ms, villager_ms, villager_in_tick_entities_ms
        if idx < 0 or idx >= len(nodes):
            return
        n = nodes[idx]

        now_tick = in_tick or n.method_name == "tickServer"
        if now_tick and not in_tick:
            add("tick", n)

        now_lt = in_lt
        if not in_lt and is_level_tick_node(n):
            level_tick_ms += n.total_ms
            now_lt = True

        now_te = in_te
        if not in_te and is_tick_entities_node(n):
            tick_entities_ms += n.total_ms
            add("entities", n)
            now_te = True

        now_vil = in_vil
        if not in_vil and is_villager_node(n):
            villager_ms += n.total_ms
            if now_te:
                villager_in_tick_entities_ms += n.total_ms
                add("villager", n)
            mkey = f"{n.class_name.rsplit('.', 1)[-1]}.{n.method_name}"
            villager_methods[mkey] = villager_methods.get(mkey, 0.0) + n.total_ms
            now_vil = True

        now_ce = counted_entity
        if parent in ("tickNonPassenger", "tickPassenger") and not counted_entity:
            etype = entity_label(n)
            if etype is not None:
                entity_type_ms[etype] = entity_type_ms.get(etype, 0.0) + n.total_ms
                now_ce = True

        now_cp = counted_plugin
        if not counted_plugin:
            if n.class_name.startswith("me.yamtom."):
                plugins_ms["YMCAdventure"] = plugins_ms.get("YMCAdventure", 0.0) + n.total_ms
                now_cp = True
            elif n.class_name.startswith("ua.grigo.charters."):
                plugins_ms["ChartersAndCommerce"] = plugins_ms.get("ChartersAndCommerce", 0.0) + n.total_ms
                add("charters", n)
                now_cp = True
            elif n.class_name.startswith("com.fetal.lootr."):
                plugins_ms["LootrPlugin"] = plugins_ms.get("LootrPlugin", 0.0) + n.total_ms
                now_cp = True
            elif n.class_name.startswith("de.bluecolored.bluemap."):
                plugins_ms["BlueMap"] = plugins_ms.get("BlueMap", 0.0) + n.total_ms
                now_cp = True

        for c in n.children:
            walk(c, now_te, now_lt, now_vil, now_ce, now_cp, now_tick, n.method_name)

    for rc in root_children:
        walk(rc, False, False, False, False, False, False, "")

    # Also compute direct tickNonPassenger/tickEntities children breakdown
    # (note: if EntityTickList.forEach matched higher than tickNonPassenger, we want the outer tick_entities_ms)
    duration_s = max(0.0, (end_ms - start_ms) / 1000.0) if end_ms > start_ms else 0.0
    minutes = []
    for i, wid in enumerate(window_ids):
        w = window_stats.get(wid, parse_window(b""))
        t = max(1, w["ticks"])
        minutes.append({**w, "tick_ms": by_window["tick"][i] / t, "entities_ms": by_window["entities"][i] / t,
                        "villager_ms": by_window["villager"][i] / t, "charters_ms": by_window["charters"][i],
                        "thread_ms": by_window["thread"][i]})
    covered_ticks = sum(w["ticks"] for w in minutes) or num_ticks
    ticks = max(1, covered_ticks)
    full = [w for w in minutes if w["ticks"] >= FULL_MINUTE_TICKS and w["players"] > 0]
    # Семпльований тік кожної хвилини має бути близьким до MSPT, який сервер виміряв сам.
    # Одна зупинка сервера псує одну хвилину, а не всі десять.
    measured = [w for w in full if w["mspt_median"] > 0]
    steady = [w for w in measured if 0.5 <= w["tick_ms"] / w["mspt_median"] <= 1.75]
    jerky = len(measured) - len(steady)
    grid_ms = math.gcd(interval_us, TICK_US) / 1000.0
    reliable = (grid_ms <= MAX_GRID_MS and jerky <= JERKY_MAX * len(measured)) if measured else None
    good = steady if reliable else full
    ratios = [w["tick_ms"] / w["mspt_median"] for w in (good if reliable else measured)]
    thread_denom = root_total_ms if root_total_ms > 0 else 1.0
    te_denom = tick_entities_ms if tick_entities_ms > 0 else 1.0

    # Extract villager entity count from platform stats
    ec = {k.removeprefix("minecraft:"): v for k, v in platform_stats.get("entity_counts", {}).items()}
    villager_count = ec.get("villager", 0)

    top_entities = [
        {
            "entity": k,
            "ms_total": round(v, 1),
            "ms_per_tick": round(v / ticks, 4),
            "pct_tick_entities": round(v * 100.0 / te_denom, 2),
            "pct_server_thread": round(v * 100.0 / thread_denom, 2),
        }
        for k, v in sorted(entity_type_ms.items(), key=lambda kv: -kv[1])[:12]
    ]

    top_villager_methods = [
        {
            "method": k,
            "ms_total": round(v, 1),
            "pct_server_thread": round(v * 100.0 / thread_denom, 2),
            "pct_tick_entities": round(v * 100.0 / te_denom, 2),
        }
        for k, v in sorted(villager_methods.items(), key=lambda kv: -kv[1])[:10]
    ]

    return {
        "file": str(path),
        "server": server_ver,
        "thread": thread_name,
        "start_utc": datetime.fromtimestamp(start_ms / 1000.0, tz=timezone.utc).isoformat() if start_ms else None,
        "end_utc": datetime.fromtimestamp(end_ms / 1000.0, tz=timezone.utc).isoformat() if end_ms else None,
        "duration_seconds": round(duration_s, 1),
        "interval_ms": round(interval_us / 1000.0, 2) if interval_us else 0.0,
        "ticks": covered_ticks,
        "session_ticks": num_ticks,
        "covered_minutes": round(root_total_ms / 60000.0, 1),
        "minutes_with_players": len(full),
        "jerky_minutes": jerky,
        "players": statistics.mode(w["players"] for w in good) if good else 0,
        "loaded_chunks": round(statistics.median(w["chunks"] for w in good)) if good else None,
        "reliable": reliable,
        "sampler_grid_ms": grid_ms,
        "sampled_to_measured_tick": [round(min(ratios), 2), round(max(ratios), 2)] if ratios else None,
        "full_minutes": good,
        "dropped_minutes": [w for w in measured if w not in steady] if reliable else [],
        "plugin_versions": plugin_versions,
        "nodes": len(nodes),
        "server_thread_ms": round(root_total_ms, 1),
        "level_tick_ms": round(level_tick_ms, 1),
        "level_tick_pct": round(level_tick_ms * 100.0 / thread_denom, 2),
        "tick_entities_ms": round(tick_entities_ms, 1),
        "tick_entities_ms_per_tick": round(tick_entities_ms / ticks, 4),
        "tick_entities_pct_server_thread": round(tick_entities_ms * 100.0 / thread_denom, 2),
        "villager_ms": round(villager_ms, 1),
        "villager_ms_per_tick": round(villager_ms / ticks, 4),
        "villager_pct_server_thread": round(villager_ms * 100.0 / thread_denom, 2),
        "villager_pct_tick_entities": round(villager_in_tick_entities_ms * 100.0 / te_denom, 2),
        "villager_entity_count": villager_count,
        "zombie_villager_count": ec.get("zombie_villager", 0),
        "villager_ms_each": round(villager_ms / ticks / villager_count, 4) if villager_count else None,
        "plugins": {
            k: {
                "ms_total": round(v, 1),
                "pct_server_thread": round(v * 100.0 / thread_denom, 2),
            }
            for k, v in sorted(plugins_ms.items(), key=lambda kv: -kv[1])
        },
        "top_entities": top_entities,
        "top_villager_methods": top_villager_methods,
        "platform": platform_stats,
    }


def reliability(rep: dict[str, Any]) -> str:
    if rep["reliable"] is None:
        return "невідома: немає повних хвилин із гравцями"
    low, high = rep["sampled_to_measured_tick"]
    if rep["reliable"]:
        dropped = f"; відкинуто хвилин із ривками: {rep['jerky_minutes']}" if rep["jerky_minutes"] else ""
        return f"добра, семпльований тік = {low}–{high} від виміряного MSPT{dropped}"
    why = (f"крок {rep['interval_ms']} мс іде в ногу з тіком" if rep["sampler_grid_ms"] > MAX_GRID_MS
           else "сервер гальмував ривками або зразків замало")
    return f"НЕНАДІЙНИЙ, семпльований тік = {low}–{high} від виміряного MSPT: {why}"


def print_report(rep: dict[str, Any]) -> None:
    p = rep["platform"]
    print(f"=== Spark Profile: {Path(rep['file']).name} ===")
    print(f"Сервер: {rep['server']} | Потік: {rep['thread']} | Вузлів: {rep['nodes']}")
    print(f"Період (UTC): {rep['start_utc']} -> {rep['end_utc']} ({rep['duration_seconds']} с, {rep['session_ticks']} тіків, крок {rep['interval_ms']} мс)")
    print(f"Дані є за {rep['covered_minutes']} хв ({rep['ticks']} тіків), з гравцями — {rep['minutes_with_players']} повних хвилин")
    print(f"Надійність: {reliability(rep)}")
    if p:
        print(f"Гравці онлайн: {p.get('players')} | Чанки: {rep['loaded_chunks']} (із сутностями {p.get('chunks_with_entities')}) | Сутності: {p.get('total_entities')} (Villager: {rep['villager_entity_count']}, ZombieVillager: {rep['zombie_villager_count']})")
        if p.get("memory_used_mb") is not None:
            print(f"RAM: {p.get('memory_used_mb')} / {p.get('memory_total_mb')} MiB")
        tps = p.get("tps", {})
        if tps:
            print(f"TPS (1m/5m/15m): {tps.get('last1m')} / {tps.get('last5m')} / {tps.get('last15m')}")
        m1 = p.get("mspt", {}).get("last1m", {})
        if m1:
            print(f"MSPT 1m (min/med/p95/max): {m1.get('min')} / {m1.get('median')} / {m1.get('p95')} / {m1.get('max')} ms")
    print()
    print(f"Server thread total : {rep['server_thread_ms']:.1f} ms")
    print(f"ServerLevel.tick    : {rep['level_tick_ms']:.1f} ms ({rep['level_tick_pct']:.2f}% від Server thread)")
    print(f"tickEntities        : {rep['tick_entities_ms']:.1f} ms ({rep['tick_entities_pct_server_thread']:.2f}% від Server thread, {rep['tick_entities_ms_per_tick']:.4f} ms/tick)")
    print(f"Villager (усього)   : {rep['villager_ms']:.1f} ms ({rep['villager_pct_server_thread']:.2f}% від Server thread, {rep['villager_pct_tick_entities']:.2f}% від tickEntities, {rep['villager_ms_per_tick']:.4f} ms/tick)")
    if rep["top_villager_methods"]:
        print("\nVillager методи:")
        for m in rep["top_villager_methods"]:
            print(f"  - {m['method']}: {m['ms_total']:.1f} ms ({m['pct_server_thread']:.2f}% thread, {m['pct_tick_entities']:.2f}% tickEntities)")
    if rep["top_entities"]:
        print("\nТоп сутностей у tickEntities (Mob — усі види без власного tick разом):")
        for e in rep["top_entities"]:
            print(f"  - {e['entity']:<24} {e['ms_total']:>8.1f} ms | {e['pct_tick_entities']:>6.2f}% tickEntities | {e['pct_server_thread']:>5.2f}% thread | {e['ms_per_tick']:.4f} ms/tick")
    if rep["plugins"]:
        print("\nПлагіни проєкту на Server thread:")
        for k, v in rep["plugins"].items():
            print(f"  - {k:<22} {v['ms_total']:>8.1f} ms ({v['pct_server_thread']:.2f}% thread)")


def scriptorium_use(db: Path, control_ms: float) -> dict[str, Any]:
    """Книги Скрипторію до контрольного заміру: коли була перша, скільки їх замовлено і в скільки різних днів."""
    until = (int(control_ms / 1000),)
    con = sqlite3.connect(f"{db.resolve().as_uri()}?mode=ro", uri=True)
    try:
        user_ver = con.execute("PRAGMA user_version").fetchone()[0]
        tables = {name for (name,) in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        if "transcription_jobs" not in tables:
            return {"jobs": 0, "free": 0, "active_days": 0, "days": 0.0, "old": True, "user_version": user_ver,
                    "first_utc": None}
        first, jobs, active = con.execute(
            "SELECT min(started_at), count(*), count(DISTINCT date(started_at,'unixepoch','localtime')) "
            "FROM transcription_jobs WHERE started_at<=?", until).fetchone()
        # Копію першовідкривача плагін створює сам, щойно здано зразок.
        free = con.execute("SELECT count(*) FROM transcription_jobs WHERE started_at<=? AND job_id IN "
                           "(SELECT job_id FROM settlement_samples)", until).fetchone()[0] if "settlement_samples" in tables else 0
    finally:
        con.close()
    return {
        "jobs": jobs,
        "free": free,
        "active_days": active,
        "days": math.floor((control_ms - first * 1000) / 8_640_000) / 10 if jobs else 0.0,
        "old": False,
        "user_version": user_ver,
        "first_utc": datetime.fromtimestamp(first, tz=timezone.utc).isoformat() if first else None,
    }


def use_text(use: dict[str, Any]) -> str:
    return (f"перша книга Скрипторію була {use['days']} доби тому (треба {CONTROL_AFTER_DAYS}); усього {use['jobs']}: "
            f"замовлено {use['jobs'] - use['free']}, безкоштовних {use['free']}, днів із книгами {use['active_days']}")


NO_DB = "використання Скрипторію не перевірено: додайте --db ШЛЯХ/orders.db"


def local_time(iso: str) -> str:
    return f"{datetime.fromisoformat(iso).astimezone():%d.%m.%Y %H:%M}"


def start_ms_of(rep: dict[str, Any]) -> float:
    return datetime.fromisoformat(rep["start_utc"]).timestamp() * 1000


def evaluate_readiness(
    base: dict[str, Any],
    db: Path | None = None,
    ctrl: dict[str, Any] | None = None,
    now_ms: float | None = None,
) -> dict[str, Any]:
    """Що робити далі. status: base (негодна база), wait, capture (час знімати), recapture (негодний контроль), compare.

    Чи минув тиждень, рахуємо від сьогодні, а не від дати профілю: найновіший файл на сервері може бути старим."""
    now = now_ms if now_ms is not None else datetime.now(tz=timezone.utc).timestamp() * 1000
    if ctrl is not None:
        now = max(now, start_ms_of(ctrl))
    base_start = datetime.fromisoformat(base["start_utc"])
    base_ver = base["plugin_versions"].get("ChartersAndCommerce", "немає")
    base_minutes = same_players(base, base["players"])["minutes"]
    base_checks = [
        (base["reliable"] is True, f"база: {reliability(base)}"),
        (version_tuple(base_ver) < SCRIPTORIUM_SINCE, f"версія бази ChartersAndCommerce: {base_ver} (має бути < 0.3.4)"),
        (base["players"] > 0 and base_minutes >= MINUTES_NEEDED,
         f"у базі {base_minutes} повних хв при {base['players']} гравцях і селянах поруч (треба {MINUTES_NEEDED})"),
    ]
    from_base = base_start + timedelta(days=CONTROL_AFTER_DAYS)
    since_base = (now - base_start.timestamp() * 1000) / 86_400_000
    time_checks = [(since_base >= CONTROL_AFTER_DAYS,
                    f"від бази минуло {math.floor(since_base * 10) / 10} / {CONTROL_AFTER_DAYS} діб")]
    use = scriptorium_use(db, now) if db is not None else None
    from_book = None
    if use is not None:
        if use["old"]:
            time_checks.append((False, f"orders.db v{use['user_version']} ще без таблиці transcription_jobs"))
        elif not use["jobs"]:
            time_checks.append((False, f"orders.db v{use['user_version']}: 0 книг у Скрипторії (очікуємо першу книгу)"))
        else:
            from_book = datetime.fromisoformat(use["first_utc"]) + timedelta(days=CONTROL_AFTER_DAYS)
            time_checks.append((use["days"] >= CONTROL_AFTER_DAYS, use_text(use)))
    control_checks = []
    if ctrl is not None:
        control_checks = check_control(base, ctrl, scriptorium_use(db, start_ms_of(ctrl)) if db is not None else None)[1:]

    def ok(checks: list[tuple[bool, str]]) -> bool:
        return all(passed for passed, _ in checks)

    status = ("base" if not ok(base_checks) else "wait" if not ok(time_checks) else "capture" if ctrl is None
              else "compare" if ok(control_checks) else "recapture")
    shown = base_checks + time_checks + (control_checks if status in ("recapture", "compare") else [])
    earliest = max(from_base, from_book) if from_book else from_base if db is None else None
    return {
        "status": status,
        "ready": status in ("capture", "compare"),
        "base_valid": ok(base_checks),
        "base_file": str(base["file"]),
        "base_version": base_ver,
        "base_players": base["players"],
        "base_start_utc": base["start_utc"],
        "control_file": str(ctrl["file"]) if ctrl is not None else None,
        "control_start_utc": ctrl["start_utc"] if ctrl is not None else None,
        "earliest_control_from_base_utc": from_base.isoformat(),
        "earliest_control_from_scriptorium_utc": from_book.isoformat() if from_book else None,
        "earliest_control_utc": earliest.isoformat() if earliest else None,
        "scriptorium": use,
        "checks": [{"ok": passed, "text": text} for passed, text in shown],
        "notes": [] if db is not None else [NO_DB],
        "capture_command": "spark profiler start --interval 3.7 --timeout 600 --save-to-file",
        "compare_command": (
            f"python \"{Path(__file__).resolve()}\" --compare \"{base['file']}\" \"{ctrl['file']}\""
            + (f" --db \"{db}\"" if db is not None else "")
        ) if ctrl is not None else None,
    }


STATUS_TEXT = {
    "base": "БАЗА НЕПРИДАТНА: потрібен чистий базовий профіль на версії, старішій за 0.3.4.",
    "wait": "ОЧІКУВАННЯ: контроль знімати зарано.",
    "capture": "ЧАС ЗНІМАТИ КОНТРОЛЬ.",
    "recapture": "КОНТРОЛЬ НЕПРИДАТНИЙ: тиждень минув, зніміть новий профіль.",
    "compare": "ГОТОВО ДО ФІНАЛЬНОГО ПОРІВНЯННЯ.",
}


def print_readiness(rep: dict[str, Any]) -> None:
    print("=== Готовність живого контролю spark (Скрипторій) ===")
    print(f"База: {Path(rep['base_file']).name} (v{rep['base_version']}, гравців: {rep['base_players']}, старт: {local_time(rep['base_start_utc'])})")
    if rep["control_file"]:
        early = " — контролем не вважаємо, зарано" if rep["status"] == "wait" else ""
        print(f"Профіль: {Path(rep['control_file']).name} (старт: {local_time(rep['control_start_utc'])}){early}")
    if rep["earliest_control_utc"]:
        print(f"Контроль можна знімати від {local_time(rep['earliest_control_utc'])} за годинником цього комп’ютера")
    else:
        print("Дати контролю ще немає: її визначить перша книга в Скрипторії, від неї має минути "
              f"{CONTROL_AFTER_DAYS} діб")
    print("\nПеревірки:")
    for c in rep["checks"]:
        print(f"  {'✓' if c['ok'] else '✗'} {c['text']}")
    for note in rep["notes"]:
        print(f"  ! {note}")
    print(f"\nСтатус: {STATUS_TEXT[rep['status']]}")
    if rep["status"] in ("capture", "recapture"):
        print("\nКоманда зняття контролю (коли онлайн стільки ж гравців, як у базі, і поруч є селяни):")
        print(f"  {rep['capture_command']}")
    if rep["status"] == "compare":
        print("\nКоманда порівняння:")
        print(f"  {rep['compare_command']}")


def sharing(db: Path, window: tuple[int, int] | None = None) -> dict[str, Any] | None:
    """Хто здавав зразки в Скрипторій і чи замовляли копії інші, а не лише першовідкривач."""
    con = sqlite3.connect(f"{db.resolve().as_uri()}?mode=ro", uri=True)
    try:
        if not con.execute("SELECT 1 FROM sqlite_master WHERE name='settlement_samples'").fetchone():
            return None
        sample_sql = "SELECT pool,enchantment_key,level,actor,actor_name,job_id FROM settlement_samples"
        job_sql = "SELECT job_id,pool,enchantment_key,level,actor FROM transcription_jobs"
        if window is None:
            samples = con.execute(sample_sql + " ORDER BY sample_id").fetchall()
            jobs = con.execute(job_sql).fetchall()
        else:
            samples = con.execute(sample_sql + " WHERE utc<? ORDER BY sample_id", (window[1],)).fetchall()
            jobs = con.execute(job_sql + " WHERE started_at>=? AND started_at<?", window).fetchall()
    finally:
        con.close()
    finder: dict[tuple, str] = {}
    handed: dict[str, list] = {}
    for pool, key, level, actor, name, _ in samples:
        finder.setdefault((pool, key, level), actor)
        handed.setdefault(actor, [name, 0])
        handed[actor] = [name, handed[actor][1] + 1]
    free = {sample[5] for sample in samples}  # безкоштовна копія першовідкривача — не замовлення
    orders = [((pool, key, level), actor) for job, pool, key, level, actor in jobs if job not in free]
    others = [(book, actor) for book, actor in orders if book in finder and actor != finder[book]]
    return {
        "finds": len(finder),
        "handed": sorted(((name, n) for name, n in handed.values()), key=lambda row: (-row[1], row[0])),
        "used_by_others": len({book for book, _ in others}),
        "orders_by_others": len(others),
        "players_using_others": len({actor for _, actor in others}),
        "own_orders": len(orders) - len(others),
    }


def print_sharing(report: dict[str, Any] | None) -> None:
    print("Чи гравці діляться знахідками:")
    if report is None:
        print("  orders.db ще без Скрипторію: це стара копія бази.")
        return
    if not report["finds"]:
        print("  Жодного зразка не здано. Якщо здавали, скопіюйте orders.db разом з orders.db-wal.")
        return
    print("  Здали зразки: " + ", ".join(f"{name} — {n}" for name, n in report["handed"]))
    print(f"  Знахідок у каталогах: {report['finds']}, з них чужими замовленнями скористалися "
          f"{report['used_by_others']}")
    print(f"  Замовлень чужої знахідки: {report['orders_by_others']} "
          f"(гравців: {report['players_using_others']}), своєї: {report['own_orders']}")
    print("  Знахідок, які гравець лишив собі, у базі немає: про них треба запитати.")


def same_players(rep: dict[str, Any], players: int) -> dict[str, Any]:
    """Середні лише за повні хвилини, коли онлайн було рівно стільки гравців і поруч були селяни.

    Хвилина далеко від села показує, де були гравці, а не скільки коштують селяни."""
    online = [w for w in rep["full_minutes"] if w["players"] == players]
    minutes = [w for w in online if w["villager_ms"] >= NEARBY_MS]
    ticks = sum(w["ticks"] for w in minutes) or 1

    def per_tick(name: str) -> float:
        return sum(w[name] * w["ticks"] for w in minutes) / ticks

    entities, villager = per_tick("entities_ms"), per_tick("villager_ms")
    count = rep["villager_entity_count"]
    return {
        "online": len(online),
        "minutes": len(minutes),
        "tick": per_tick("tick_ms"),
        "entities": entities,
        "villager": villager,
        "share": villager * 100 / entities if entities else 0.0,
        "each": villager / count if count else None,
        "count": count,
        "charters": sum(w["charters_ms"] for w in minutes) * 100 / (sum(w["thread_ms"] for w in minutes) or 1),
        "by_minute": [w["villager_ms"] for w in minutes],
    }


def hall_minutes(rep: dict[str, Any], players: int, usual: float) -> list[float]:
    """Хвилини, коли селяни коштували на цілу залу більше, ніж у базі. Середнє їх ховає, а ривки відкидають.

    Відкинуту хвилину враховано, лише якщо зайвий час тіку здебільшого забрали самі селяни."""
    kept = [w["villager_ms"] - usual for w in rep["full_minutes"] if w["players"] == players]
    dropped = [w["villager_ms"] - usual for w in rep["dropped_minutes"] if w["players"] == players
               and (w["villager_ms"] - usual) * 2 >= w["tick_ms"] - w["mspt_median"]]
    return [extra for extra in kept + dropped if extra >= HALL_SIGN_MS]


def error_of(values: list[float]) -> float:
    """Половина 95-відсоткового інтервалу для середнього по хвилинах."""
    if len(values) < 2:
        return math.inf
    return STUDENT[min(len(values) - 1, len(STUDENT)) - 1] * statistics.stdev(values) / math.sqrt(len(values))


def check_control(base: dict[str, Any], ctrl: dict[str, Any], use: dict[str, Any] | None) -> list[tuple[bool, str]]:
    """Умови, без яких ці два файли не можна порівнювати."""
    start_b, start_c = (datetime.fromisoformat(r["start_utc"]) for r in (base, ctrl))
    days = (start_c - start_b).total_seconds() / 86_400
    before, after = (r["plugin_versions"].get("ChartersAndCommerce", "немає") for r in (base, ctrl))
    players = base["players"]
    same = [same_players(r, players) for r in (base, ctrl)]
    checks = [
        (base["reliable"] is True, f"база: {reliability(base)}"),
        (ctrl["reliable"] is True, f"контроль: {reliability(ctrl)}"),
        (players > 0 and min(m["minutes"] for m in same) >= MINUTES_NEEDED,
         f"повних хвилин, коли гравців онлайн {players}: {same[0]['online']} у базі, {same[1]['online']} у контролі; "
         f"з них із селянами поруч: {same[0]['minutes']} і {same[1]['minutes']} (треба по {MINUTES_NEEDED})"),
        (days >= CONTROL_AFTER_DAYS, f"контроль через {math.floor(days * 10) / 10} доби після бази (треба {CONTROL_AFTER_DAYS})"),
        (version_tuple(before) < SCRIPTORIUM_SINCE <= version_tuple(after),
         f"ChartersAndCommerce: {before} у базі, {after} у контролі (Скрипторій є з 0.3.4)"),
    ]
    if use is not None:
        text = "станом на початок контролю " + use_text(use)
        if use["old"]:
            text = "orders.db ще без Скрипторію: це стара копія бази"
        elif not use["jobs"]:
            text = "до контролю книг у Скрипторії не було; якщо були, скопіюйте orders.db разом з orders.db-wal"
        checks.append((use["jobs"] > 0 and use["days"] >= CONTROL_AFTER_DAYS, text))
    return checks


def judge(base: dict[str, Any], ctrl: dict[str, Any], use: dict[str, Any] | None) -> dict[str, Any]:
    """Висновок і його підстави. verdict: unfit (не порівняти), unclear (поріг усередині похибки), fail, pass."""
    checks = check_control(base, ctrl, use)
    b, c = (same_players(r, base["players"]) for r in (base, ctrl))
    out: dict[str, Any] = {"checks": [{"ok": passed, "text": text} for passed, text in checks],
                           "verdict": "unfit", "delta_ms": None, "error_ms": None, "goals": [],
                           "notes": compare_notes(base, ctrl, use)}
    if not all(passed for passed, _ in checks):
        return out
    delta = c["villager"] - b["villager"]
    error = math.hypot(error_of(b["by_minute"]), error_of(c["by_minute"]))
    low, high = delta - error, delta + error
    goals: list[tuple[bool | None, str]] = []
    costly = hall_minutes(ctrl, base["players"], b["villager"])
    if high < HALL_SIGN_MS and len(costly) >= HALL_MINUTES:
        goals.append((None, f"у середньому приріст малий, але {len(costly)} хв селяни коштували щонайменше на "
                            f"{min(costly):.2f} мс/тік більше за базу: можливо, гравці були біля зали лише частину запису"))
    elif high < HALL_SIGN_MS:
        goals.append((True, f"приріст разом із похибкою менший за {HALL_SIGN_MS} мс/тік"))
    elif low >= HALL_SIGN_MS:
        goals.append((False, f"приріст щонайменше {low:.2f} мс/тік, а поріг {HALL_SIGN_MS}: схоже на торгову залу"))
    else:
        goals.append((None, f"приріст між {low:+.2f} і {high:+.2f} мс/тік: поріг {HALL_SIGN_MS} усередині похибки, "
                            "зніміть довший профіль"))
    # Кількість селян spark записує лише раз, наприкінці: нуль тут означає, що гравці саме відійшли.
    if not c["count"]:
        goals.append((None, "скільки селян, невідомо: наприкінці запису поруч їх не було. "
                            "Звірте з числом, яке консоль показала перед записом"))
    else:
        goals.append((c["count"] <= VILLAGERS_MAX, f"селян наприкінці запису {c['count']} (не більше {VILLAGERS_MAX})"))
    goals.append((c["charters"] < CHARTERS_MAX,
                  f"ChartersAndCommerce забирає {c['charters']:.2f} % потоку (треба менше {CHARTERS_MAX})"))
    passed = [ok for ok, _ in goals]
    return out | {"delta_ms": round(delta, 4), "error_ms": round(error, 4),
                  "goals": [{"ok": ok, "text": text} for ok, text in goals],
                  "verdict": "fail" if False in passed else "unclear" if None in passed else "pass"}


def compare_notes(base: dict[str, Any], ctrl: dict[str, Any], use: dict[str, Any] | None) -> list[str]:
    """Те, що не забороняє порівняння, але про що треба знати, читаючи висновок."""
    notes = [] if use is not None else [NO_DB]
    before, after = base["villager_entity_count"], ctrl["villager_entity_count"]
    if 0 < after < before / 2:
        notes.append(f"селян завантажено {after} проти {before} у базі: зали, якої під час запису ніхто не завантажив, "
                     "профіль не бачить. Запитайте гравців, чи вона є")
    changed = [] if base["server"] == ctrl["server"] else [f"сервер {base['server']} → {ctrl['server']}"]
    old, new = base["plugin_versions"], ctrl["plugin_versions"]
    changed += [f"{name} {old.get(name, 'не було')} → {new.get(name, 'немає')}" for name in sorted({*old, *new})
                if name != "ChartersAndCommerce" and old.get(name) != new.get(name)]
    if changed:
        notes.append("крім ChartersAndCommerce, від бази змінилося: " + ", ".join(changed))
    return notes


MARK = {True: "✓", False: "✗", None: "?"}


def print_compare(base: dict[str, Any], ctrl: dict[str, Any], result: dict[str, Any]) -> None:
    b, c = (same_players(r, base["players"]) | {"chunks": r["loaded_chunks"]} for r in (base, ctrl))

    def row(label: str, key: str, digits: int) -> str:
        cells = [f"{m[key]:.{digits}f}" if m[key] is not None and (m["minutes"] or key in ("minutes", "count", "chunks")) else "—"
                 for m in (b, c)]
        change = "—" if "—" in cells else f"{c[key] - b[key]:+.{digits}f}"
        return f"| {label} | {cells[0]} | {cells[1]} | {change} |"

    print(f"Лише повні хвилини, коли гравців онлайн {base['players']}, а поруч були селяни.\n")
    print("| Метрика | База | Контроль | Δ |")
    print("|---|---:|---:|---:|")
    print(f"| Файл | {Path(base['file']).name} | {Path(ctrl['file']).name} | |")
    print(row("Хвилин", "minutes", 0))
    print(row("Тік сервера, мс", "tick", 3))
    print(row("`tickEntities`, мс/тік", "entities", 3))
    print(row("`Villager`, мс/тік", "villager", 3))
    print(row("`Villager`, % `tickEntities`", "share", 1))
    print(row("Селян наприкінці запису", "count", 0))
    print(row("Мс/тік на одного селянина", "each", 4))
    print(row("`ChartersAndCommerce`, % потоку", "charters", 2))
    print(row("Завантажених чанків", "chunks", 0))
    print("\nЧи можна порівнювати:")
    for check in result["checks"]:
        print(f"  {MARK[check['ok']]} {check['text']}")
    for note in result["notes"]:
        print(f"  ! {note}")
    if result["verdict"] == "unfit":
        print("\nВисновок робити зарано: умови, позначені ✗, не виконано.")
        return
    delta, error = result["delta_ms"], result["error_ms"]
    change = "не змінився понад похибку" if abs(delta) <= error else "зменшився" if delta < 0 else "зріс"
    print(f"\nЧас селян {change} ({delta:+.3f} ± {error:.3f} мс/тік). Ознака успіху:")
    for goal in result["goals"]:
        print(f"  {MARK[goal['ok']]} {goal['text']}")
    print({"pass": "\nВисновок: ознаку успіху виконано.", "fail": "\nВисновок: ознаку успіху НЕ виконано.",
           "unclear": "\nВисновку немає: пункти, позначені ?, не визначено."}[result["verdict"]])


def load(path: Path) -> dict[str, Any]:
    try:
        rep = parse_profile(path)
        if rep["start_utc"] is None:
            raise ValueError("файл порожній або без метаданих spark")
        return rep
    except (OSError, EOFError, ValueError, IndexError, struct.error) as exc:
        print(f"Не вдалося прочитати {path}: {exc}. Якщо файл завантажено не повністю, завантажте його ще раз.", file=sys.stderr)
        raise SystemExit(3) from None


def run(args: argparse.Namespace, parser: argparse.ArgumentParser) -> int:
    def show(data: Any, as_text: Callable[[Any], None]) -> None:
        if args.json:
            print(json.dumps(data, ensure_ascii=False, indent=2))
        else:
            as_text(data)

    if args.readiness:
        if not args.base:
            parser.error("--readiness requires --base <baseline.sparkprofile>")
        rep = evaluate_readiness(load(args.base), args.db, load(args.control) if args.control else None)
        show(rep, print_readiness)
        return 0 if rep["ready"] else 2 if rep["base_valid"] else 1

    if args.compare:
        if len(args.files) != 2:
            parser.error("--compare requires exactly 2 files: <baseline> <control>")
        base, ctrl = (load(Path(f)) for f in args.files)
        use = scriptorium_use(args.db, start_ms_of(ctrl)) if args.db else None
        result = judge(base, ctrl, use)
        shared = sharing(args.db) if args.db else None
        if args.json:
            print(json.dumps({"baseline": base, "control": ctrl, **result, "sharing": shared}, ensure_ascii=False, indent=2))
        else:
            print_compare(base, ctrl, result)
            if args.db:
                print()
                print_sharing(shared)
        return 0 if result["verdict"] in ("pass", "fail") else 1

    if args.db and not args.files:
        show(sharing(args.db), print_sharing)
        return 0

    if len(args.files) != 1:
        parser.error("Expected 1 .sparkprofile file (or use --compare <baseline> <control>)")
    rep = load(Path(args.files[0]))
    show(rep, print_report)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Parse and compare spark .sparkprofile files.")
    parser.add_argument("files", nargs="*", help="One file to inspect, or two files with --compare")
    parser.add_argument("--compare", action="store_true", help="Compare baseline and control profiles")
    parser.add_argument("--readiness", action="store_true", help="Check whether baseline + orders.db [+ control] are ready for the 7-day verdict")
    parser.add_argument("--base", type=Path, help="Baseline .sparkprofile for --readiness")
    parser.add_argument("--control", type=Path, help="Optional candidate control .sparkprofile for --readiness")
    parser.add_argument("--db", type=Path, help="orders.db: чи минув тиждень від першої книги і чи ділилися знахідками")
    parser.add_argument("--write-report", type=Path, help="Save the same output to this UTF-8 file")
    parser.add_argument("--json", action="store_true", help="Emit JSON output")
    args = parser.parse_args()
    text = io.StringIO()
    try:
        if not args.write_report:
            return run(args, parser)
        with contextlib.redirect_stdout(text):
            code = run(args, parser)
    except sqlite3.Error as exc:
        print(f"Не вдалося прочитати базу {args.db}: {exc}. Перевірте шлях або завантажте її ще раз.", file=sys.stderr)
        return 3
    sys.stdout.write(text.getvalue())
    args.write_report.parent.mkdir(parents=True, exist_ok=True)
    args.write_report.write_text(text.getvalue(), encoding="utf-8")
    return code


if __name__ == "__main__":
    raise SystemExit(main())
