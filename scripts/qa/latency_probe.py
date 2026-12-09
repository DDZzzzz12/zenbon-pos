#!/usr/bin/env python3
"""Timing probe for the till path against a seeded QA rig (any engine, any ref). It measures; it never judges.

    latency_probe.py [-n 30] [--table T4]

Needs `source $QA_DIR/rig.env` and a fixture seeded with `seed_fixture.py --pair api` (TSE commissioned,
till paired). Per repetition, on one table, with the same API calls api_smoke.py uses:

  open_table  POST /api/orders           first order on the free table (opens the session; K001 on the till)
  add_item    POST /api/orders           a second order onto the same open table
  get_order   GET  /api/items/session/{id}?status=OPEN    what the till shows for the table
  pay_close   POST /api/v1/bills         bills every open item, BAR exact, by the table's owner (TSE-signs)

Wall time per call is taken with time.perf_counter around the HTTP round trip only (JSON building, the
untimed table lookup and logins are outside the timer). Output: a markdown table of p50 / p95 / max in ms per
step, printed and written to $QA_DIR/latency-<engine>-<ref>.md. Exit status is 0 whenever the probe ran.

The probe books N real (training-free) bills on the fixture: run it on a rig you are about to throw away,
or after the pass's other cases. Compare engines/refs by running it on each rig (docs/testing/qa-rig.md).
"""

from __future__ import annotations

import argparse
import os
import sys
import time
from decimal import Decimal

from api_smoke import Smoke
from qalib import ApiError, money, qa_dir


def percentile(sorted_ms: list[float], q: float) -> float:
    """Nearest-rank percentile of an ascending list (deterministic, no interpolation)."""
    if not sorted_ms:
        return float("nan")
    rank = max(1, -(-int(q * len(sorted_ms) * 1000) // 1000))  # ceil(q * n)
    return sorted_ms[min(rank, len(sorted_ms)) - 1]


def timed(samples: dict[str, list[float]], step: str, fn):
    start = time.perf_counter()
    result = fn()
    samples[step].append((time.perf_counter() - start) * 1000.0)
    return result


def one_round(smoke: Smoke, table: str, samples: dict[str, list[float]]) -> None:
    tid = smoke.fx["tables"][table]
    until_open = [smoke.item("Espresso")]
    body = lambda items: {"tableInfoId": 0, "tableId": tid, "forEmployeeNumber": None, "orderItems": items}  # noqa: E731
    timed(samples, "open_table", lambda: smoke.k001.call("POST", "/api/orders", body(until_open), expect=(201,)))
    timed(samples, "add_item", lambda: smoke.k001.call("POST", "/api/orders", body([smoke.item("Cola")]), expect=(201,)))

    _, t = smoke.m001.call("GET", f"/api/tables/{tid}", expect=(200,))      # untimed: who owns the table
    owner = smoke.by_number.get(t.get("currentEmployeeNumber"))
    if owner is None:
        raise ApiError(f"{table} is owned by {t.get('currentEmployeeNumber')!r}, not a fixture employee")
    api, sid = smoke.staff[owner], t["currentSessionId"]
    _, items = timed(samples, "get_order", lambda: api.call("GET", f"/api/items/session/{sid}?status=OPEN", expect=(200,)))

    ids = [i for it in items for i in it["orderItemIds"]]
    total = sum((money(it["finalPrice"]) for it in items), Decimal("0.00"))
    bill = {"tableSessionId": sid, "orderItems": ids, "billAmount": str(total), "tips": "0.00",
            "payments": [{"amount": str(total), "paymentTypeId": smoke.pay["BAR"]}], "voucherRedeem": [], "promotions": []}
    timed(samples, "pay_close", lambda: api.call("POST", "/api/v1/bills", bill, expect=(201,)))


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("-n", type=int, default=30, help="repetitions (default 30)")
    p.add_argument("--table", default="T4", help="fixture table to cycle (default T4; api_smoke uses T1-T3)")
    args = p.parse_args()

    engine = os.environ.get("QA_ENGINE", "postgres")
    ref = os.environ.get("QA_SHA", "unknown")
    steps = ["open_table", "add_item", "get_order", "pay_close"]
    samples: dict[str, list[float]] = {s: [] for s in steps}
    smoke = Smoke()
    failed = ""
    for i in range(args.n):
        try:
            one_round(smoke, args.table, samples)
        except ApiError as exc:
            failed = f"stopped after {i} complete round(s): {exc}"
            break

    lines = [f"Latency probe: engine={engine} ref={ref} rounds={min(len(v) for v in samples.values())}/{args.n} table={args.table}"
             + (f" - {failed}" if failed else ""), "",
             "| Step | n | p50 ms | p95 ms | max ms |", "|---|---|---|---|---|"]
    for s in steps:
        v = sorted(samples[s])
        lines.append(f"| {s} | {len(v)} | {percentile(v, 0.50):.1f} | {percentile(v, 0.95):.1f} | {(v[-1] if v else float('nan')):.1f} |")
    text = "\n".join(lines) + "\n"
    print(text)
    out = qa_dir() / f"latency-{engine}-{ref}.md"
    out.write_text(text)
    print(f"written: {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
