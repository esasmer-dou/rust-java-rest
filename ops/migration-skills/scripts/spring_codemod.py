#!/usr/bin/env python3
"""
Deterministic mechanical Spring Boot -> Rust-Java Platform (4.18.0) codemod.

Handles mechanical import/annotation replacements cleanly so AI skills focus strictly
on semantic refactoring (SQL repositories, Middleware security, JSON DTO verification).
"""

from __future__ import annotations

import argparse
import re
from pathlib import Path

IMPORT_REPLACEMENTS = [
    ("import org.springframework.web.bind.annotation.RestController;", "import com.reactor.rust.annotations.RestController;"),
    ("import org.springframework.web.bind.annotation.RequestMapping;", "import com.reactor.rust.annotations.RequestMapping;"),
    ("import org.springframework.web.bind.annotation.GetMapping;", "import com.reactor.rust.annotations.GetMapping;"),
    ("import org.springframework.web.bind.annotation.PostMapping;", "import com.reactor.rust.annotations.PostMapping;"),
    ("import org.springframework.web.bind.annotation.PutMapping;", "import com.reactor.rust.annotations.PutMapping;"),
    ("import org.springframework.web.bind.annotation.PatchMapping;", "import com.reactor.rust.annotations.PatchMapping;"),
    ("import org.springframework.web.bind.annotation.DeleteMapping;", "import com.reactor.rust.annotations.DeleteMapping;"),
    ("import org.springframework.web.bind.annotation.PathVariable;", "import com.reactor.rust.annotations.PathVariable;"),
    ("import org.springframework.web.bind.annotation.RequestParam;", "import com.reactor.rust.annotations.RequestParam;"),
    ("import org.springframework.web.bind.annotation.RequestHeader;", "import com.reactor.rust.annotations.HeaderParam;"),
    ("import org.springframework.web.bind.annotation.CookieValue;", "import com.reactor.rust.annotations.CookieValue;"),
    ("import org.springframework.web.bind.annotation.RequestBody;", "import com.reactor.rust.annotations.RequestBody;"),
    ("import org.springframework.web.bind.annotation.ResponseStatus;", "import com.reactor.rust.annotations.ResponseStatus;"),
    ("import org.springframework.web.bind.annotation.ExceptionHandler;", "import com.reactor.rust.exception.ExceptionHandler;"),
    ("import org.springframework.web.bind.annotation.RestControllerAdvice;", "import com.reactor.rust.di.annotation.Component;"),
    ("import org.springframework.http.ResponseEntity;", "import com.reactor.rust.http.ResponseEntity;"),
    ("import org.springframework.http.HttpStatus;", "import com.reactor.rust.http.HttpStatus;"),
    ("import org.springframework.http.MediaType;", "import com.reactor.rust.http.MediaType;"),
    ("import org.springframework.stereotype.Service;", "import com.reactor.rust.di.annotation.Service;"),
    ("import org.springframework.stereotype.Component;", "import com.reactor.rust.di.annotation.Component;"),
    ("import org.springframework.stereotype.Repository;", "import com.reactor.rust.di.annotation.Repository;"),
    ("import org.springframework.context.annotation.Configuration;", "import com.reactor.rust.di.annotation.Configuration;"),
    ("import org.springframework.context.annotation.Bean;", "import com.reactor.rust.di.annotation.Bean;"),
    ("import org.springframework.context.annotation.Primary;", "import com.reactor.rust.di.annotation.Primary;"),
    ("import org.springframework.context.annotation.Profile;", "import com.reactor.rust.annotations.Profile;"),
    ("import org.springframework.beans.factory.annotation.Autowired;", "import com.reactor.rust.di.annotation.Autowired;"),
    ("import org.springframework.beans.factory.annotation.Qualifier;", "import com.reactor.rust.di.annotation.Qualifier;"),
    ("import org.springframework.scheduling.annotation.Scheduled;", "import com.reactor.rust.annotations.Scheduled;"),
    ("import org.springframework.transaction.annotation.Transactional;", "import com.reactor.rust.jdbc.Transactional;"),
    ("import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;", "import com.reactor.rust.http.SseEmitter;"),
    ("import jakarta.validation.Valid;", "import com.reactor.rust.annotations.Valid;"),
    ("import jakarta.validation.constraints.NotNull;", "import com.reactor.rust.annotations.NotNull;"),
    ("import jakarta.validation.constraints.NotBlank;", "import com.reactor.rust.annotations.NotBlank;"),
    ("import jakarta.validation.constraints.NotEmpty;", "import com.reactor.rust.annotations.NotEmpty;"),
    ("import jakarta.validation.constraints.Size;", "import com.reactor.rust.annotations.Size;"),
    ("import jakarta.validation.constraints.Min;", "import com.reactor.rust.annotations.Min;"),
    ("import jakarta.validation.constraints.Max;", "import com.reactor.rust.annotations.Max;"),
    ("import jakarta.validation.constraints.Pattern;", "import com.reactor.rust.annotations.Pattern;"),
    ("import jakarta.validation.constraints.Email;", "import com.reactor.rust.annotations.Email;"),
]

REGEX_REPLACEMENTS = [
    (re.compile(r"@RequestHeader\b"), "@HeaderParam"),
    (re.compile(r"@RestControllerAdvice\b"), "@Component"),
    (re.compile(r"@SpringBootApplication\b"), "@ReactorApplication"),
]


def transform_java_source(content: str) -> tuple[str, int]:
    changes = 0
    out = content
    for old, new in IMPORT_REPLACEMENTS:
        if old in out:
            out = out.replace(old, new)
            changes += 1
    for rx, repl in REGEX_REPLACEMENTS:
        out, n = rx.subn(repl, out)
        changes += n
    return out, changes


def main() -> int:
    ap = argparse.ArgumentParser(description="Deterministic Spring -> Reactor Java mechanical codemod")
    ap.add_argument("source_dir", type=Path, help="Source directory containing Java files")
    ap.add_argument("--apply", action="store_true", help="Write modifications in place (default is dry-run)")
    args = ap.parse_args()

    total_files = 0
    changed_files = 0
    total_edits = 0
    for java_file in sorted(args.source_dir.rglob("*.java")):
        if any(p in {"target", "build", ".git"} for p in java_file.parts):
            continue
        total_files += 1
        original = java_file.read_text(encoding="utf-8")
        updated, edits = transform_java_source(original)
        if edits > 0:
            changed_files += 1
            total_edits += edits
            mode = "APPLIED" if args.apply else "DRY-RUN"
            print(f"[{mode}] {java_file} ({edits} mechanical replacements)")
            if args.apply:
                java_file.write_text(updated, encoding="utf-8")
    print(f"Summary: scanned={total_files}, modified={changed_files}, replacements={total_edits}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
