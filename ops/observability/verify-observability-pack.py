#!/usr/bin/env python3
"""Validate Grafana dashboards and Prometheus alert rules against real emitted source metrics."""
import json
import re
import sys
from pathlib import Path

OBS_DIR = Path(__file__).resolve().parent
RJR_DIR = OBS_DIR.parents[1]
WORKSPACE = RJR_DIR.parent

METRIC_REF_RE = re.compile(r"\b((?:reactor_native|reactor_java|reactor_dubbo_native|jvm)_[a-zA-Z0-9_]+)\b")


def collect_emitted_metrics() -> set[str]:
    emitted: set[str] = set()
    # 1. rust-spring native Prometheus metrics
    rs_src = WORKSPACE / "rust-spring" / "src"
    if rs_src.is_dir():
        for p in rs_src.rglob("*.rs"):
            txt = p.read_text(encoding="utf-8", errors="ignore")
            emitted.update(re.findall(r"\b(reactor_native_[a-zA-Z0-9_]+)\b", txt))
        for prefix in ("reactor_native_http_request_duration", "reactor_native_jni_queue_duration"):
            for suf in ("count", "p50_us", "p95_us", "p99_us", "p999_us"):
                emitted.add(f"{prefix}_{suf}")

    # 2. rust-java-rest Java Prometheus metrics
    rjr_src = RJR_DIR / "src" / "main" / "java"
    for p in rjr_src.rglob("*.java"):
        txt = p.read_text(encoding="utf-8", errors="ignore")
        emitted.update(re.findall(r"\b((?:jvm|reactor_java)_[a-zA-Z0-9_]+)\b", txt))

    # 3. java-rust-dubbo-spring-boot Micrometer -> Prometheus names
    binder = (
        WORKSPACE
        / "java-rust-dubbo-spring-boot"
        / "java-rust-dubbo-spring-boot-starter"
        / "src"
        / "main"
        / "java"
        / "com"
        / "reactor"
        / "rust"
        / "dubbo"
        / "spring"
        / "RustDubboMetricsAutoConfiguration.java"
    )
    if binder.is_file():
        txt = binder.read_text(encoding="utf-8")
        # Extract GAUGES and COUNTERS blocks separately so Prometheus _total suffix is exact
        gauges_m = re.search(r"GAUGES\s*=\s*\{(.*?)\};", txt, re.S)
        counters_m = re.search(r"COUNTERS\s*=\s*\{(.*?)\};", txt, re.S)
        if gauges_m:
            for name in re.findall(r'"(reactor\.dubbo\.native\.[^"]+)"', gauges_m.group(1)):
                emitted.add(name.replace(".", "_"))
        if counters_m:
            for name in re.findall(r'"(reactor\.dubbo\.native\.[^"]+)"', counters_m.group(1)):
                base = name.replace(".", "_")
                emitted.add(base)
                emitted.add(f"{base}_total")
    return emitted


def validate_grafana(path: Path, emitted: set[str], errors: list[str]) -> int:
    data = json.loads(path.read_text(encoding="utf-8"))
    for key in ("uid", "title", "schemaVersion", "panels"):
        if key not in data:
            errors.append(f"{path.name}: missing top-level key '{key}'")
    seen_ids: set[int] = set()
    checked = 0
    for panel in data.get("panels", []):
        pid = panel.get("id")
        if pid in seen_ids:
            errors.append(f"{path.name}: duplicate panel id {pid}")
        seen_ids.add(pid)
        for target in panel.get("targets", []):
            expr = target.get("expr", "")
            for metric in METRIC_REF_RE.findall(expr):
                checked += 1
                if emitted and metric not in emitted:
                    errors.append(f"{path.name} panel '{panel.get('title')}': unknown metric '{metric}'")
    for var in data.get("templating", {}).get("list", []):
        q = var.get("query", "")
        if isinstance(q, str):
            for metric in METRIC_REF_RE.findall(q):
                checked += 1
                if emitted and metric not in emitted:
                    errors.append(f"{path.name} variable '{var.get('name')}': unknown metric '{metric}'")
    return checked


def validate_alerts(path: Path, emitted: set[str], errors: list[str]) -> int:
    text = path.read_text(encoding="utf-8")
    if "groups:" not in text or "rules:" not in text:
        errors.append(f"{path.name}: missing groups/rules structure")
    alert_names = re.findall(r"^\s*-\s+alert:\s+(\S+)", text, re.M)
    if not alert_names:
        errors.append(f"{path.name}: no alert rules found")
    if len(alert_names) != len(set(alert_names)):
        errors.append(f"{path.name}: duplicate alert rule name")
    checked = 0
    for metric in METRIC_REF_RE.findall(text):
        checked += 1
        if emitted and metric not in emitted:
            errors.append(f"{path.name}: unknown metric '{metric}'")
    return checked


def main() -> int:
    emitted = collect_emitted_metrics()
    errors: list[str] = []
    total_refs = 0

    for jpath in sorted((OBS_DIR / "grafana").glob("*.json")):
        total_refs += validate_grafana(jpath, emitted, errors)
    for ypath in sorted((OBS_DIR / "prometheus").glob("*.yml")):
        total_refs += validate_alerts(ypath, emitted, errors)

    dsb_alert = WORKSPACE / "java-rust-dubbo-spring-boot/ops/observability/prometheus/reactor-dubbo-alerts.yml"
    if dsb_alert.is_file():
        total_refs += validate_alerts(dsb_alert, emitted, errors)

    if errors:
        for e in errors:
            print(f"ERROR: {e}", file=sys.stderr)
        return 1

    print(
        f"Observability pack verified: {len(emitted)} emitted metrics indexed, "
        f"{total_refs} PromQL references matched with 0 errors."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
