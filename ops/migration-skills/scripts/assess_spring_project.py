#!/usr/bin/env python3
"""
Deterministic Spring Boot -> Rust-Java Platform (4.18.0) Compatibility & Readiness Scanner.

Scans Maven/Gradle build files, Java sources, and YAML/properties configs to classify every
feature into GREEN (1:1 auto-transform), YELLOW (guided semantic rewrite), or RED (blocker ->
recommend Lane A hybrid with Spring Boot Dubbo / Glowroot / Cache starters).
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import List


@dataclass
class Finding:
    severity: str  # GREEN | YELLOW | RED
    category: str
    pattern: str
    count: int
    target: str
    note: str


RULES = [
    # GREEN: direct 1:1 compile-time equivalents
    ("GREEN", "web", r"org\.springframework\.web\.bind\.annotation\.(RestController|GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping|RequestMapping|PathVariable|RequestParam|RequestBody|CookieValue)",
     "com.reactor.rust.annotations.*", "Direct 1:1 compile-time route mapping"),
    ("GREEN", "web", r"@RequestHeader\b",
     "@HeaderParam", "Mechanical annotation rename via spring_codemod.py"),
    ("GREEN", "di", r"org\.springframework\.(stereotype\.(Service|Component|Repository)|context\.annotation\.(Configuration|Bean|Primary|Profile)|beans\.factory\.annotation\.(Autowired|Qualifier))",
     "com.reactor.rust.di.annotation.*", "Compile-time zero-reflection DI"),
    ("GREEN", "validation", r"(jakarta|javax)\.validation\.",
     "com.reactor.rust.annotations.*", "Compile-time generated DTO validators"),
    ("GREEN", "exception", r"@(RestControllerAdvice|ControllerAdvice|ExceptionHandler)\b",
     "@Component + com.reactor.rust.exception.@ExceptionHandler", "Direct global exception handler mapping"),
    ("GREEN", "scheduling", r"@Scheduled\b",
     "rust-java-starter-scheduler (@Scheduled cron/interval) or rust-java-starter-jobs", "Supports fixedDelay, fixedRate, cron + zone"),
    ("GREEN", "messaging-kafka", r"org\.springframework\.kafka\.|spring-kafka|kafka-clients",
     "rust-java-starter-kafka (librust_kafka)", "Pure-Rust Kafka wire engine + Java business handlers"),
    ("GREEN", "messaging-amqp", r"org\.springframework\.amqp\.|spring-boot-starter-amqp|com\.rabbitmq",
     "rust-java-starter-amqp (librust_amqp)", "Pure-Rust AMQP 0-9-1 wire engine + Java business handlers"),
    ("GREEN", "cache-redis", r"spring-boot-starter-data-redis|io\.lettuce|redis\.clients\.jedis",
     "rust-java-starter-cache-reader / starter-cache-writer (java-rust-cache)", "Pure-Rust Redis RESP2 engine"),
    ("GREEN", "dubbo", r"org\.apache\.dubbo\.",
     "rust-java-starter-dubbo or java-rust-dubbo-spring-boot-starter", "Pure-Rust Dubbo engine"),
    ("GREEN", "http-client", r"RestTemplate|WebClient|@FeignClient|@HttpExchange",
     "rust-java-starter-http-client (@HttpExchange + OAuth2ClientCredentialsProvider)", "Bounded native TLS outbound HTTP"),
    ("GREEN", "observability", r"opentelemetry|micrometer|spring-boot-starter-actuator",
     "rust-java-starter-otlp + Glowroot + HealthContributor + Prometheus", "Native OTLP/Glowroot without Java agent bloat"),
    ("GREEN", "streaming", r"SseEmitter|TEXT_EVENT_STREAM",
     "com.reactor.rust.http.SseEmitter", "Bounded Rust chunked SSE streaming"),
    ("GREEN", "websocket", r"org\.springframework\.web\.socket",
     "rust-java-starter-websocket (@WebSocket)", "Native Tokio Tungstenite WebSocket engine"),

    # YELLOW: guided semantic rewrite required
    ("YELLOW", "json", r"com\.fasterxml\.jackson\.",
     "@CompiledJson + @GenerateDirectJsonWriter (DSL-JSON)", "Translate @JsonProperty/@JsonIgnore and remove runtime ObjectMapper reflection"),
    ("YELLOW", "jdbc", r"JdbcTemplate|NamedParameterJdbcTemplate",
     "rust-java-jdbc + rust-java-jdbc-codegen (@JdbcRepository + @Query)", "Convert SQL queries to compile-time validated @JdbcRepository"),
    ("YELLOW", "transactions", r"org\.springframework\.transaction\.annotation\.Transactional",
     "com.reactor.rust.jdbc.@Transactional (compile-time wrapper) or JdbcTransactions", "Remove proxy/final-class issues; validated at build time"),
    ("YELLOW", "security-jwt", r"spring-boot-starter-oauth2-resource-server|JwtDecoder",
     "rust-java-starter-security (JwksRotatingJwtVerifier + @Authenticated)", "Direct stateless JWT + JWKS rotation"),
    ("YELLOW", "servlet-filter", r"OncePerRequestFilter|HandlerInterceptor|jakarta\.servlet\.Filter",
     "com.reactor.rust.middleware.Middleware", "Rewrite Servlet filters into non-blocking Middleware"),
    ("YELLOW", "yaml-config", r"application\.(yml|yaml)",
     "Native YamlPropertiesParser or rust-spring.properties", "Supported natively or flattened via spring_codemod.py"),

    # RED: architectural blockers for full Lane B transform -> evaluate rewrite or Lane A Hybrid
    ("RED", "jpa-hibernate", r"jakarta\.persistence\.|javax\.persistence\.|org\.hibernate\.|JpaRepository|CrudRepository|spring-boot-starter-data-jpa",
     "Rewrite to @JdbcRepository + explicit SQL, or keep Spring Boot (Lane A Hybrid)", "No Hibernate/JPA runtime proxy ORM by design"),
    ("RED", "spring-aop", r"@Aspect\b|@Around\b|org\.aspectj\.",
     "Explicit Java composition / Middleware", "No runtime dynamic proxies or AspectJ weaving"),
    ("RED", "servlet-api", r"HttpServletRequest|HttpServletResponse|HttpSession",
     "com.reactor.rust.annotations.* / MiddlewareContext", "No Servlet container by design"),
    ("RED", "security-stateful", r"SecurityFilterChain|@PreAuthorize|oauth2Login|spring-session",
     "API Gateway + starter-security JWT + Middleware", "Complex stateful OAuth2/SpEL flows need explicit Middleware"),
    ("RED", "ssr-views", r"spring-boot-starter-thymeleaf|freemarker|ModelAndView",
     "Static SPA assets + JSON API", "No server-side HTML template engine"),
    ("RED", "gradle", r"build\.gradle(\.kts)?$",
     "Maven (rust-java-platform-parent) or manual Gradle APT setup", "Platform Maven plugin (verify-aot/doctor) is Maven-first"),
]


def scan_project(root: Path) -> dict:
    files: List[Path] = []
    for p in root.rglob("*"):
        if not p.is_file():
            continue
        if any(part in {".git", "target", "build", "node_modules", ".idea"} for part in p.parts):
            continue
        if p.suffix in {".java", ".xml", ".yml", ".yaml", ".properties", ".gradle", ".kts"}:
            files.append(p)

    corpus_entries: List[tuple[str, str]] = []
    for f in files:
        try:
            corpus_entries.append((str(f.relative_to(root)), f.read_text(encoding="utf-8", errors="ignore")))
        except OSError:
            continue

    findings: List[Finding] = []
    for severity, category, pattern, target, note in RULES:
        regex = re.compile(pattern)
        hits = 0
        for rel, text in corpus_entries:
            if category in {"yaml-config", "gradle"}:
                if regex.search(rel):
                    hits += 1
            else:
                hits += len(regex.findall(text))
        if hits > 0:
            findings.append(Finding(severity, category, pattern, hits, target, note))

    reds = [f for f in findings if f.severity == "RED"]
    yellows = [f for f in findings if f.severity == "YELLOW"]
    greens = [f for f in findings if f.severity == "GREEN"]

    score = max(0, min(100, 100 - len(reds) * 22 - len(yellows) * 6))
    if not reds:
        lane = "LANE_B_FULL_TRANSFORM"
        summary = "No architectural blockers detected. Ready for full Spring Boot -> rust-java-rest (4.18.0) transformation."
    elif len(reds) == 1 and reds[0].category in {"servlet-api", "gradle"}:
        lane = "LANE_B_GUIDED_TRANSFORM"
        summary = "Minor removable blocker detected; full transform is viable with targeted refactoring."
    else:
        lane = "LANE_A_HYBRID_OR_REFACTOR"
        summary = "Heavy Spring runtime coupling (e.g., JPA/Hibernate or stateful Security) detected. Start with Lane A Hybrid (Spring Boot + java-rust-dubbo / java-rust-cache / java-rust-glowroot) or refactor RED items first."

    return {
        "projectRoot": str(root.resolve()),
        "filesScanned": len(files),
        "readinessScore": score,
        "recommendedLane": lane,
        "summary": summary,
        "counts": {"green": len(greens), "yellow": len(yellows), "red": len(reds)},
        "findings": [asdict(f) for f in findings],
    }


def render_markdown(report: dict) -> str:
    lines = [
        "# Spring Boot -> Rust-Java Platform Readiness Report",
        "",
        f"- **Project:** `{report['projectRoot']}`",
        f"- **Files scanned:** `{report['filesScanned']}`",
        f"- **Readiness score:** **{report['readinessScore']}/100**",
        f"- **Recommended lane:** `{report['recommendedLane']}`",
        f"- **Summary:** {report['summary']}",
        "",
        "| Severity | Category | Hits | Target Replacement | Notes |",
        "|---|---|---:|---|---|",
    ]
    for f in report["findings"]:
        lines.append(f"| **{f['severity']}** | `{f['category']}` | {f['count']} | `{f['target']}` | {f['note']} |")
    return "\n".join(lines) + "\n"


def main() -> int:
    ap = argparse.ArgumentParser(description="Assess Spring Boot project readiness for Rust-Java Platform")
    ap.add_argument("project_dir", type=Path, help="Path to Spring Boot project")
    ap.add_argument("--json", action="store_true", help="Emit JSON output")
    args = ap.parse_args()
    if not args.project_dir.is_dir():
        print(f"ERROR: directory not found: {args.project_dir}", file=sys.stderr)
        return 2
    report = scan_project(args.project_dir)
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print(render_markdown(report))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
