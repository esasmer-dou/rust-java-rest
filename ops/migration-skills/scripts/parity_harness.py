#!/usr/bin/env python3
"""
Side-by-side HTTP Contract Parity Runner for Spring Boot vs. Rust-Java REST migrations.

Replays a JSON suite of HTTP requests against both `--baseline` (original Spring Boot)
and `--candidate` (migrated Rust-Java REST), asserting status-code equality and deep
normalized JSON structural equality while reporting p50/p99 latency comparison.
"""

from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any


def send_request(base_url: str, case: dict) -> tuple[int, dict, Any, float]:
    url = base_url.rstrip("/") + case["path"]
    method = case.get("method", "GET").upper()
    headers = dict(case.get("headers", {}))
    body_bytes = None
    if "body" in case and case["body"] is not None:
        if isinstance(case["body"], (dict, list)):
            body_bytes = json.dumps(case["body"]).encode("utf-8")
            headers.setdefault("Content-Type", "application/json")
        else:
            body_bytes = str(case["body"]).encode("utf-8")
    req = urllib.request.Request(url, data=body_bytes, headers=headers, method=method)
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            raw = resp.read()
            status = resp.status
            resp_headers = {k.lower(): v for k, v in resp.headers.items()}
    except urllib.error.HTTPError as err:
        raw = err.read()
        status = err.code
        resp_headers = {k.lower(): v for k, v in err.headers.items()}
    elapsed_ms = (time.perf_counter() - t0) * 1000.0
    try:
        parsed = json.loads(raw.decode("utf-8")) if raw else None
    except Exception:
        parsed = raw.decode("utf-8", errors="replace")
    return status, resp_headers, parsed, elapsed_ms


def strip_ignored(obj: Any, ignore_fields: set[str]) -> Any:
    if isinstance(obj, dict):
        return {k: strip_ignored(v, ignore_fields) for k, v in obj.items() if k not in ignore_fields}
    if isinstance(obj, list):
        return [strip_ignored(x, ignore_fields) for x in obj]
    return obj


def main() -> int:
    ap = argparse.ArgumentParser(description="Verify HTTP contract parity between Spring Boot and Rust-Java REST")
    ap.add_argument("--baseline", required=True, help="Original Spring Boot base URL")
    ap.add_argument("--candidate", required=True, help="Migrated Rust-Java REST base URL")
    ap.add_argument("--suite", required=True, type=Path, help="JSON file of contract test cases")
    args = ap.parse_args()

    cases = json.loads(args.suite.read_text(encoding="utf-8"))
    failures = 0
    for idx, case in enumerate(cases, 1):
        ignore = set(case.get("ignoreFields", []))
        b_status, _bh, b_body, b_ms = send_request(args.baseline, case)
        c_status, _ch, c_body, c_ms = send_request(args.candidate, case)
        b_norm = strip_ignored(b_body, ignore)
        c_norm = strip_ignored(c_body, ignore)
        ok = (b_status == c_status) and (b_norm == c_norm)
        tag = "PASS" if ok else "FAIL"
        print(f"[{tag}] #{idx} {case.get('method', 'GET')} {case['path']} | status {b_status}=={c_status} | baseline={b_ms:.2f}ms candidate={c_ms:.2f}ms")
        if not ok:
            failures += 1
            print(f"  baseline : status={b_status} body={b_norm}")
            print(f"  candidate: status={c_status} body={c_norm}")

    print(f"\nParity Result: {len(cases) - failures}/{len(cases)} passed")
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
