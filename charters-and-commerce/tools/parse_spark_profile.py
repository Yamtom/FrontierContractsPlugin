#!/usr/bin/env python3
"""
Автономний (stdlib-only) парсер бінарних профілів spark (.sparkprofile / protobuf SamplerData).
Витягує метадані сервера, сутності (зокрема Villager) та точну частку Villager у tickEntities
із дерева викликів Server thread.

Використання:
  python parse_spark_profile.py <file.sparkprofile> [--json]
  python parse_spark_profile.py --compare <baseline.sparkprofile> <control.sparkprofile> [--db orders.db] [--json]

Час рахується по хвилинних вікнах профілю: фоновий профайлер зберігає лише останню годину, тому ділити
на всі тіки сесії не можна. Якщо крок семплера кратний тіку (10 мс і 50 мс), зразки хвилинами влучають
в ті самі точки тіку, і сутності отримують то 0, то 10 мс. Такий профіль позначено ненадійним. Так само
позначено профіль, де семпльований тік розходиться з MSPT, який виміряв сам сервер.

--compare бере з обох файлів лише повні хвилини з тією самою кількістю гравців, друкує таблицю Markdown
і перевіряє, чи годяться файли. Код виходу 1 — не годяться.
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
from typing import Any, Iterator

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
        elif wtype == 1:
            yield field, wtype, buf[pos : pos + 8]
            pos += 8
        elif wtype == 2:
            ln, pos = read_varint(buf, pos)
            yield field, wtype, buf[pos : pos + ln]
            pos += ln
        elif wtype == 5:
            yield field, wtype, buf[pos : pos + 4]
            pos += 4
        else:
            raise ValueError(f"Unsupported protobuf wire type {wtype} at offset {pos}")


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
HALL_SIGN_MS = 0.5  # менша зміна не схожа на торгову залу: 40 бібліотекарів додають від 1,6 мс/тік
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
    ratios = [w["tick_ms"] / w["mspt_median"] for w in full if w["mspt_median"] > 0]
    grid_ms = math.gcd(interval_us, TICK_US) / 1000.0
    reliable = (grid_ms <= MAX_GRID_MS and all(0.5 <= r <= 1.75 for r in ratios)) if ratios else None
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
        "players": statistics.mode(w["players"] for w in full) if full else 0,
        "loaded_chunks": round(statistics.median(w["chunks"] for w in full)) if full else None,
        "reliable": reliable,
        "sampler_grid_ms": grid_ms,
        "sampled_to_measured_tick": [round(min(ratios), 2), round(max(ratios), 2)] if ratios else None,
        "full_minutes": full,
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
        return f"добра, семпльований тік = {low}–{high} від виміряного MSPT"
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
    """Скільки книг замовлено в Скрипторії до контрольного заміру і за скільки діб до нього була перша."""
    con = sqlite3.connect(f"{db.resolve().as_uri()}?mode=ro", uri=True)
    try:
        user_ver = con.execute("PRAGMA user_version").fetchone()[0]
        if not con.execute("SELECT 1 FROM sqlite_master WHERE name='transcription_jobs'").fetchone():
            return {"jobs": 0, "days": 0.0, "old": True, "user_version": user_ver, "first_utc": None}
        first, jobs = con.execute("SELECT min(started_at), count(*) FROM transcription_jobs WHERE started_at<=?",
                                  (int(control_ms / 1000),)).fetchone()
    finally:
        con.close()
    first_utc = datetime.fromtimestamp(first, tz=timezone.utc).isoformat() if first else None
    return {
        "jobs": jobs,
        "days": round((control_ms - first * 1000) / 86_400_000, 1) if jobs else 0.0,
        "old": False,
        "user_version": user_ver,
        "first_utc": first_utc,
    }


def evaluate_readiness(
    base: dict[str, Any],
    db: Path | None = None,
    ctrl: dict[str, Any] | None = None,
    now_ms: float | None = None,
) -> dict[str, Any]:
    """Перевіряє, чи готова пара (база + orders.db [+ контроль]) до фінального тижневого порівняння."""
    ref_ms = now_ms if now_ms is not None else (
        datetime.fromisoformat(ctrl["start_utc"]).timestamp() * 1000
        if ctrl is not None
        else datetime.now(tz=timezone.utc).timestamp() * 1000
    )
    base_start = datetime.fromisoformat(base["start_utc"])
    base_ver = base["plugin_versions"].get("ChartersAndCommerce", "немає")
    earliest_from_base = base_start + timedelta(days=CONTROL_AFTER_DAYS)
    base_ok = (
        base["reliable"] is True
        and base["players"] > 0
        and same_players(base, base["players"])["minutes"] >= MINUTES_NEEDED
        and version_tuple(base_ver) < SCRIPTORIUM_SINCE
    )
    days_since_base = max(0.0, (ref_ms - base_start.timestamp() * 1000) / 86_400_000)
    use = scriptorium_use(db, ref_ms) if db is not None else None
    checks: list[dict[str, Any]] = [
        {"ok": base["reliable"] is True, "text": f"база: {reliability(base)}"},
        {"ok": version_tuple(base_ver) < SCRIPTORIUM_SINCE,
         "text": f"версія бази ChartersAndCommerce: {base_ver} (має бути < 0.3.4)"},
        {"ok": base["players"] > 0 and same_players(base, base["players"])["minutes"] >= MINUTES_NEEDED,
         "text": f"у базі {same_players(base, base['players'])['minutes']} повних хв при {base['players']} гравцях (треба {MINUTES_NEEDED})"},
        {"ok": days_since_base >= CONTROL_AFTER_DAYS,
         "text": f"від бази минуло {days_since_base:.1f} / {CONTROL_AFTER_DAYS} діб (не раніше {earliest_from_base.isoformat()})"},
    ]
    earliest_from_scriptorium = None
    if use is not None:
        if use["old"]:
            checks.append({"ok": False, "text": f"orders.db v{use['user_version']} ще без таблиці transcription_jobs"})
        elif use["jobs"] <= 0:
            checks.append({"ok": False, "text": f"orders.db v{use['user_version']}: 0 книг у Скрипторії (очікуємо першу книгу)"})
        else:
            first_dt = datetime.fromisoformat(use["first_utc"])
            earliest_from_scriptorium = (first_dt + timedelta(days=CONTROL_AFTER_DAYS)).isoformat()
            checks.append({
                "ok": use["days"] >= CONTROL_AFTER_DAYS,
                "text": f"orders.db v{use['user_version']}: {use['jobs']} книг у Скрипторії, {use['days']:.1f} / {CONTROL_AFTER_DAYS} діб від першої ({use['first_utc']})",
            })
    if ctrl is not None:
        ctrl_ver = ctrl["plugin_versions"].get("ChartersAndCommerce", "немає")
        ctrl_min = same_players(ctrl, base["players"])["minutes"]
        checks.append({"ok": ctrl["reliable"] is True, "text": f"контроль: {reliability(ctrl)}"})
        checks.append({"ok": version_tuple(ctrl_ver) >= SCRIPTORIUM_SINCE,
                       "text": f"версія контролю ChartersAndCommerce: {ctrl_ver} (має бути >= 0.3.4)"})
        checks.append({"ok": ctrl_min >= MINUTES_NEEDED,
                       "text": f"у контролі {ctrl_min} повних хв при {base['players']} гравцях (треба {MINUTES_NEEDED})"})

    all_ok = all(c["ok"] for c in checks)
    return {
        "ready": all_ok,
        "base_valid": base_ok,
        "base_file": str(base["file"]),
        "base_version": base_ver,
        "base_players": base["players"],
        "base_start_utc": base["start_utc"],
        "earliest_control_from_base_utc": earliest_from_base.isoformat(),
        "earliest_control_from_scriptorium_utc": earliest_from_scriptorium,
        "scriptorium": use,
        "checks": checks,
        "capture_command": "spark profiler start --interval 3.7 --timeout 600 --save-to-file",
        "compare_command": (
            f"python tools/parse_spark_profile.py --compare \"{base['file']}\" "
            f"\"backups/spark-baselines/control.sparkprofile\""
            + (f" --db \"{db}\"" if db is not None else "")
        ),
    }


def print_readiness(rep: dict[str, Any]) -> None:
    print("=== Готовність живого контролю spark (Скрипторій) ===")
    print(f"База: {Path(rep['base_file']).name} (v{rep['base_version']}, гравців: {rep['base_players']}, старт: {rep['base_start_utc']})")
    print(f"Найраніша дата контролю від бази: {rep['earliest_control_from_base_utc']}")
    if rep["earliest_control_from_scriptorium_utc"]:
        print(f"Найраніша дата контролю від 1-ї книги: {rep['earliest_control_from_scriptorium_utc']}")
    print("\nПеревірки:")
    for c in rep["checks"]:
        print(f"  {'✓' if c['ok'] else '✗'} {c['text']}")
    if rep["ready"]:
        print("\nСтатус: ГОТОВО ДО ФІНАЛЬНОГО ПОРІВНЯННЯ.")
    elif not rep["base_valid"]:
        print("\nСтатус: БАЗА НЕПРИДАТНА (потрібен чистий базовий профіль на 0.3.2).")
    else:
        print("\nСтатус: ОЧІКУВАННЯ (тижневе вікно або використання Скрипторію ще не виконано).")
    print("\nКоманда зняття контролю (коли онлайн стільки ж гравців, як у базі):")
    print(f"  {rep['capture_command']}")
    print("Команда порівняння:")
    print(f"  {rep['compare_command']}")


def sharing(db: Path) -> dict[str, Any] | None:
    """Хто здавав зразки в Скрипторій і чи замовляли копії інші, а не лише першовідкривач."""
    con = sqlite3.connect(f"{db.resolve().as_uri()}?mode=ro", uri=True)
    try:
        if not con.execute("SELECT 1 FROM sqlite_master WHERE name='settlement_samples'").fetchone():
            return None
        samples = con.execute("SELECT pool,enchantment_key,level,actor,actor_name,job_id "
                              "FROM settlement_samples ORDER BY sample_id").fetchall()
        jobs = con.execute("SELECT job_id,pool,enchantment_key,level,actor FROM transcription_jobs").fetchall()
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
    """Середні лише за повні хвилини, коли онлайн було рівно стільки гравців."""
    minutes = [w for w in rep["full_minutes"] if w["players"] == players]
    ticks = sum(w["ticks"] for w in minutes) or 1

    def per_tick(name: str) -> float:
        return sum(w[name] * w["ticks"] for w in minutes) / ticks

    entities, villager = per_tick("entities_ms"), per_tick("villager_ms")
    count = rep["villager_entity_count"]
    return {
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
    minutes = [same_players(r, players)["minutes"] for r in (base, ctrl)]
    checks = [
        (base["reliable"] is True, f"база: {reliability(base)}"),
        (ctrl["reliable"] is True, f"контроль: {reliability(ctrl)}"),
        (players > 0 and min(minutes) >= MINUTES_NEEDED,
         f"повних хвилин, коли гравців онлайн {players}: {minutes[0]} у базі, {minutes[1]} у контролі (треба {MINUTES_NEEDED})"),
        (days >= CONTROL_AFTER_DAYS, f"контроль через {days:.1f} доби після бази (треба {CONTROL_AFTER_DAYS})"),
        (version_tuple(before) < SCRIPTORIUM_SINCE <= version_tuple(after),
         f"ChartersAndCommerce: {before} у базі, {after} у контролі (Скрипторій є з 0.3.4)"),
    ]
    if use is not None:
        text = f"книг у Скрипторії: {use['jobs']}, перша за {use['days']} доби до контролю (треба {CONTROL_AFTER_DAYS})"
        if use["old"]:
            text = "orders.db ще без Скрипторію: це стара копія бази"
        elif not use["jobs"]:
            text += "; якщо книги замовляли, скопіюйте orders.db разом з orders.db-wal"
        checks.append((use["jobs"] > 0 and use["days"] >= CONTROL_AFTER_DAYS, text))
    return checks


def print_compare(base: dict[str, Any], ctrl: dict[str, Any], use: dict[str, Any] | None) -> bool:
    checks = check_control(base, ctrl, use)
    b, c = (same_players(r, base["players"]) for r in (base, ctrl))
    delta = c["villager"] - b["villager"]
    error = math.hypot(error_of(b["by_minute"]), error_of(c["by_minute"]))

    def row(label: str, key: str, digits: int) -> str:
        if b[key] is None or c[key] is None:
            return f"| {label} | — | — | — |"
        return f"| {label} | {b[key]:.{digits}f} | {c[key]:.{digits}f} | {c[key] - b[key]:+.{digits}f} |"

    print(f"Лише повні хвилини, коли гравців онлайн {base['players']}.\n")
    print("| Метрика | База | Контроль | Δ |")
    print("|---|---:|---:|---:|")
    print(f"| Файл | {Path(base['file']).name} | {Path(ctrl['file']).name} | |")
    print(row("Хвилин", "minutes", 0))
    print(row("Тік сервера, мс", "tick", 3))
    print(row("`tickEntities`, мс/тік", "entities", 3))
    print(row("`Villager`, мс/тік", "villager", 3))
    print(row("`Villager`, % `tickEntities`", "share", 1))
    print(row("Селян", "count", 0))
    print(row("Мс/тік на одного селянина", "each", 4))
    print(row("`ChartersAndCommerce`, % потоку", "charters", 2))
    print("\nЧи можна порівнювати:")
    for passed, text in checks:
        print(f"  {'✓' if passed else '✗'} {text}")
    if not all(passed for passed, _ in checks):
        print("\nВисновок робити зарано: умови, позначені ✗, не виконано.")
        return False
    if error > HALL_SIGN_MS:
        print(f"\nВисновку немає: похибка ±{error:.2f} мс/тік завелика. Зніміть довший профіль.")
        return False
    if abs(delta) <= error:
        print(f"\nВисновок: час селян не змінився понад похибку ({delta:+.3f} ± {error:.3f} мс/тік).")
    else:
        print(f"\nВисновок: час селян {'зменшився' if delta < 0 else 'зріс'} ({delta:+.3f} ± {error:.3f} мс/тік).")
    print(f"  {'✓' if delta < HALL_SIGN_MS else '✗'} приріст менший за {HALL_SIGN_MS} мс/тік: на залу не схоже")
    print(f"  {'✓' if c['count'] <= 25 else '✗'} селян не більше 25")
    print(f"  {'✓' if c['charters'] < 0.5 else '✗'} ChartersAndCommerce менше 0,5% потоку")
    return True


def main() -> int:
    parser = argparse.ArgumentParser(description="Parse and compare spark .sparkprofile files.")
    parser.add_argument("files", nargs="*", help="One file to inspect, or two files with --compare")
    parser.add_argument("--compare", action="store_true", help="Compare baseline and control profiles")
    parser.add_argument("--readiness", action="store_true", help="Check whether baseline + orders.db [+ control] are ready for the 7-day verdict")
    parser.add_argument("--base", type=Path, help="Baseline .sparkprofile for --readiness")
    parser.add_argument("--control", type=Path, help="Optional candidate control .sparkprofile for --readiness")
    parser.add_argument("--db", type=Path, help="orders.db: чи грали зі Скрипторієм тиждень і чи ділилися знахідками")
    parser.add_argument("--write-report", type=Path, help="Save the formatted Markdown report to this UTF-8 file")
    parser.add_argument("--json", action="store_true", help="Emit JSON output")
    args = parser.parse_args()

    if args.readiness:
        if not args.base:
            parser.error("--readiness requires --base <baseline.sparkprofile>")
        base = parse_profile(args.base)
        ctrl = parse_profile(args.control) if args.control else None
        rep = evaluate_readiness(base, args.db, ctrl)
        if args.json:
            text = json.dumps(rep, ensure_ascii=False, indent=2) + "\n"
        else:
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                print_readiness(rep)
            text = buf.getvalue()
        sys.stdout.write(text)
        if args.write_report:
            args.write_report.parent.mkdir(parents=True, exist_ok=True)
            args.write_report.write_text(text, encoding="utf-8")
        if rep["ready"]:
            return 0
        return 1 if not rep["base_valid"] else 2

    if args.compare:
        if len(args.files) != 2:
            parser.error("--compare requires exactly 2 files: <baseline> <control>")
        base = parse_profile(Path(args.files[0]))
        ctrl = parse_profile(Path(args.files[1]))
        use = None
        if args.db:
            use = scriptorium_use(args.db, datetime.fromisoformat(ctrl["start_utc"]).timestamp() * 1000)
        if args.json:
            checks = [{"ok": passed, "text": text} for passed, text in check_control(base, ctrl, use)]
            text = json.dumps({"baseline": base, "control": ctrl, "checks": checks,
                               "sharing": sharing(args.db) if args.db else None}, ensure_ascii=False, indent=2) + "\n"
            sys.stdout.write(text)
            if args.write_report:
                args.write_report.parent.mkdir(parents=True, exist_ok=True)
                args.write_report.write_text(text, encoding="utf-8")
            return 0 if all(c["ok"] for c in checks) else 1
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            passed = print_compare(base, ctrl, use)
            if args.db:
                print()
                print_sharing(sharing(args.db))
        text = buf.getvalue()
        sys.stdout.write(text)
        if args.write_report:
            args.write_report.parent.mkdir(parents=True, exist_ok=True)
            args.write_report.write_text(text, encoding="utf-8")
        return 0 if passed else 1

    if args.db and not args.files:
        if args.json:
            print(json.dumps(sharing(args.db), ensure_ascii=False, indent=2))
        else:
            print_sharing(sharing(args.db))
        return 0

    if len(args.files) != 1:
        parser.error("Expected 1 .sparkprofile file (or use --compare <baseline> <control>)")
    rep = parse_profile(Path(args.files[0]))
    if args.json:
        print(json.dumps(rep, ensure_ascii=False, indent=2))
    else:
        print_report(rep)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
