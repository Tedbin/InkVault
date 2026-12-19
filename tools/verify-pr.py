#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Anti-cheat milestone verification runner for Absolutex PRs and wave checkpoints.

Usage:
    python3 tools/verify-pr.py --milestone <m0|m1|m2a|m2b|m2c|m3a|m3b> [--out report.json]
    python3 tools/verify-pr.py --milestone m0 --skip-gradle
    python3 tools/verify-pr.py --self-test

Enforces three deterministic anti-cheat guards before executing hygiene and milestone suites:
1. Golden screenshot protection: blocks modifying or deleting tracked ``*snapshots*/*.png`` or
   ``*roborazzi*/*.png`` relative to ``--base`` (nearest ``ckpt/*`` tag or ``HEAD~1``) unless
   ``--allow-golden-update`` is passed or ``[update-screenshots]`` is declared in the latest
   commit message / ``PR_TITLE``.
2. Test & threshold protection: blocks net ``@Test`` reductions under ``**/src/test/**`` or
   ``**/src/androidTest/**`` (unless ``[allow-test-removal]`` is declared), and blocks relaxing
   gate threshold constants or CLI defaults in ``tools/check-*.py`` / ``tools/verify-pr.py``.
3. Conflict marker scan: matches ``.github/workflows/ci.yml`` conflict marker detection.
"""

from __future__ import annotations

import argparse
import ast
import fnmatch
import json
import os
import re
import shlex
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path, PurePosixPath
from typing import Any

MILESTONES: tuple[str, ...] = ("m0", "m1", "m2a", "m2b", "m2c", "m3a", "m3b")

# Canonical architecture gate thresholds (docs/architecture-smb-next.md §1, §2.2, §4).
MAX_ROBORAZZI_DIFF_PCT = 0.1
MIN_TOUCH_TARGET_DP = 48
MAX_SO_INCREMENT_BYTES = 1_677_721  # 1.6 MiB arm64-v8a native budget
MAX_NON_GRAPHICS_HEAP_MB = 128
MAX_FRAME_P99_BUDGET_MS = 8.3
MIN_SMB_THROUGHPUT_MBPS = 60.0
MIN_COVER_CACHE_HIT_PCT = 99.0
MAX_SESSIONS_PER_HOST = 2

REQUIRED_HYGIENE_SCRIPTS: tuple[str, ...] = (
    "tools/check-strings.py",
    "tools/check-translations.py",
    "tools/check-schemas.py",
)

OPTIONAL_HYGIENE_SCRIPTS: tuple[str, ...] = (
    "tools/check-licenses.py",
    "tools/setup-ci-samba.py",
)

TEST_ANNOTATION_RE = re.compile(r"@(?:[\w.]+\.)?Test\b")
LOWER_BOUND_TOKENS = frozenset({"MIN", "FLOOR", "THROUGHPUT", "COVERAGE", "HIT"})
UPPER_BOUND_TOKENS = frozenset({
    "MAX", "LIMIT", "BUDGET", "TOLERANCE", "THRESHOLD", "CEILING", "DIFF",
    "BYTES", "KB", "KIB", "MB", "MIB", "MS", "SECS", "PCT", "PERCENT",
    "HEAP", "SIZE", "COUNT", "SESSIONS", "CREDITS", "HANDLES", "ALLOW", "ALLOWED",
})
COLLECTION_GUARD_TOKENS = frozenset({
    "UI", "MODULES", "REQUIRED", "BANNED", "FORBIDDEN", "DENY", "GATED", "METRICS",
})
ARG_THRESHOLD_TOKENS = (
    "tolerance", "budget", "limit", "threshold", "max", "min",
    "diff", "ceiling", "floor", "pct", "bytes", "ms",
)

OUTPUT_TAIL_LINES = 40
OUTPUT_TAIL_CHARS = 4000


@dataclass
class CheckResult:
    name: str
    command: str
    passed: bool
    exit_code: int
    duration_ms: int
    output_tail: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "command": self.command,
            "passed": self.passed,
            "exit_code": self.exit_code,
            "duration_ms": self.duration_ms,
            "output_tail": self.output_tail,
        }


def _tail(text: str) -> str:
    lines = text.strip().splitlines()
    clipped = "\n".join(lines[-OUTPUT_TAIL_LINES:])
    if len(clipped) > OUTPUT_TAIL_CHARS:
        clipped = "..." + clipped[-(OUTPUT_TAIL_CHARS - 3):]
    return clipped


def _git(root: Path, *args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", *args],
        cwd=root,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )


def _run_cmd(name: str, argv: list[str], root: Path) -> CheckResult:
    start_ns = time.monotonic_ns()
    cmd_str = shlex.join(argv)
    try:
        proc = subprocess.run(
            argv,
            cwd=root,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
        code = proc.returncode
        out = proc.stdout or ""
    except OSError as exc:
        code = 127
        out = f"OS error launching {cmd_str}: {exc}"
    elapsed_ms = max(0, (time.monotonic_ns() - start_ns) // 1_000_000)
    return CheckResult(
        name=name,
        command=cmd_str,
        passed=(code == 0),
        exit_code=code,
        duration_ms=elapsed_ms,
        output_tail=_tail(out),
    )


def resolve_base_ref(root: Path, explicit_base: str | None) -> str:
    """Resolve explicit ``--base``, nearest ``ckpt/*`` tag, ``HEAD~1``, or ``HEAD``."""
    if explicit_base:
        chk = _git(root, "rev-parse", "--verify", "--quiet", f"{explicit_base}^{{commit}}")
        if chk.returncode != 0:
            raise ValueError(f"Invalid --base git ref: {explicit_base!r}")
        return explicit_base

    desc = _git(root, "describe", "--tags", "--match", "ckpt/*", "--abbrev=0", "HEAD")
    tag = desc.stdout.strip()
    if desc.returncode == 0 and tag:
        return tag

    prev = _git(root, "rev-parse", "--verify", "--quiet", "HEAD~1")
    if prev.returncode == 0:
        return "HEAD~1"
    return "HEAD"


def _commit_and_pr_context(root: Path, env: dict[str, str]) -> str:
    msg = _git(root, "log", "-1", "--format=%B", "HEAD").stdout
    pr_title = env.get("PR_TITLE", "")
    return f"{msg}\n{pr_title}".lower()


def _is_golden_png(posix_path: str) -> bool:
    low = posix_path.lower()
    return (
        fnmatch.fnmatchcase(low, "*snapshots*/*.png")
        or fnmatch.fnmatchcase(low, "*roborazzi*/*.png")
    )


def _collect_name_status(root: Path, refs: list[str]) -> dict[str, set[str]]:
    """Map repo-relative POSIX path -> set of 1-letter git diff statuses across refs."""
    per_path: dict[str, set[str]] = {}
    for ref in dict.fromkeys(refs):
        res = _git(root, "diff", "--no-renames", "--name-status", ref)
        if res.returncode != 0:
            continue
        for line in res.stdout.splitlines():
            if not line.strip():
                continue
            parts = line.split("\t", 1)
            if len(parts) == 2:
                status, rel = parts[0].strip()[:1], parts[1].strip()
                per_path.setdefault(rel, set()).add(status)
    return per_path


def check_golden_tamper(
    root: Path,
    base_ref: str,
    allow_golden_update: bool,
) -> tuple[CheckResult, bool, list[str]]:
    start_ns = time.monotonic_ns()
    changes = _collect_name_status(root, [base_ref, "HEAD"])
    tampered: list[str] = []
    for path, statuses in sorted(changes.items()):
        if _is_golden_png(path) and (statuses & {"M", "D", "T"}):
            label = "/".join(sorted(statuses & {"M", "D", "T"}))
            tampered.append(f"{label} {path}")

    elapsed_ms = max(0, (time.monotonic_ns() - start_ns) // 1_000_000)
    cmd_desc = f"git diff --no-renames --name-status {base_ref} (golden PNG guard)"
    if not tampered:
        return (
            CheckResult(
                name="anti-cheat:golden-tamper",
                command=cmd_desc,
                passed=True,
                exit_code=0,
                duration_ms=elapsed_ms,
                output_tail="OK: no tracked golden PNGs modified or deleted",
            ),
            False,
            [],
        )

    if allow_golden_update:
        return (
            CheckResult(
                name="anti-cheat:golden-tamper",
                command=cmd_desc,
                passed=True,
                exit_code=0,
                duration_ms=elapsed_ms,
                output_tail="OK: golden PNG update authorized:\n" + "\n".join(tampered),
            ),
            False,
            [],
        )

    violations = [
        f"Unauthorized golden screenshot change ({item}); pass --allow-golden-update or "
        "include [update-screenshots] in commit message / PR_TITLE"
        for item in tampered
    ]
    return (
        CheckResult(
            name="anti-cheat:golden-tamper",
            command=cmd_desc,
            passed=False,
            exit_code=1,
            duration_ms=elapsed_ms,
            output_tail=_tail("FAIL: unauthorized golden screenshot tamper:\n" + "\n".join(tampered)),
        ),
        True,
        violations,
    )


def _strip_jvm_comments_and_strings(src: str, nested_block_comments: bool) -> str:
    """Blank comments and string/char literals so commented-out ``@Test`` never counts."""
    out: list[str] = []
    i, n = 0, len(src)
    while i < n:
        if src.startswith("//", i):
            nl = src.find("\n", i + 2)
            if nl < 0:
                break
            out.append("\n")
            i = nl + 1
        elif src.startswith("/*", i):
            if nested_block_comments:
                depth = 1
                i += 2
                while i < n and depth > 0:
                    if src.startswith("/*", i):
                        depth += 1
                        i += 2
                    elif src.startswith("*/", i):
                        depth -= 1
                        i += 2
                    else:
                        if src[i] == "\n":
                            out.append("\n")
                        i += 1
                out.append(" ")
            else:
                end = src.find("*/", i + 2)
                segment = src[i + 2:] if end < 0 else src[i + 2:end]
                out.append("\n" * segment.count("\n") + " ")
                i = n if end < 0 else end + 2
        elif src.startswith('"""', i):
            end = src.find('"""', i + 3)
            segment = src[i + 3:] if end < 0 else src[i + 3:end]
            out.append("\n" * segment.count("\n") + '""')
            i = n if end < 0 else end + 3
        elif src[i] in ('"', "'"):
            quote = src[i]
            i += 1
            while i < n and src[i] != quote and src[i] != "\n":
                i += 2 if src[i] == "\\" else 1
            if i < n and src[i] == quote:
                i += 1
            out.append(" ")
        else:
            out.append(src[i])
            i += 1
    return "".join(out)


def count_jvm_tests(src: str, suffix: str) -> int:
    if not src:
        return 0
    cleaned = _strip_jvm_comments_and_strings(src, nested_block_comments=(suffix != ".java"))
    return len(TEST_ANNOTATION_RE.findall(cleaned))


def _is_jvm_test_file(posix_path: str) -> bool:
    p = PurePosixPath(posix_path)
    if p.suffix.lower() not in {".kt", ".java"}:
        return False
    parts = p.parts
    for idx in range(len(parts) - 2):
        if parts[idx] == "src" and parts[idx + 1] in {"test", "androidTest"}:
            return True
    return False


def _git_file_at(root: Path, ref: str, posix_path: str) -> str | None:
    res = _git(root, "show", f"{ref}:{posix_path}")
    return res.stdout if res.returncode == 0 else None


def _eval_numeric(node: ast.AST | None) -> float | None:
    if node is None:
        return None
    if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)) and not isinstance(
        node.value, bool
    ):
        return float(node.value)
    if isinstance(node, ast.UnaryOp) and isinstance(node.op, (ast.UAdd, ast.USub)):
        val = _eval_numeric(node.operand)
        if val is None:
            return None
        return val if isinstance(node.op, ast.UAdd) else -val
    if isinstance(node, ast.BinOp) and isinstance(
        node.op, (ast.Add, ast.Sub, ast.Mult, ast.Div, ast.FloorDiv, ast.Pow)
    ):
        left, right = _eval_numeric(node.left), _eval_numeric(node.right)
        if left is None or right is None:
            return None
        try:
            if isinstance(node.op, ast.Add):
                return left + right
            if isinstance(node.op, ast.Sub):
                return left - right
            if isinstance(node.op, ast.Mult):
                return left * right
            if isinstance(node.op, ast.Div):
                return left / right
            if isinstance(node.op, ast.FloorDiv):
                return float(left // right)
            if isinstance(node.op, ast.Pow):
                return float(left ** right)
        except ArithmeticError:
            return None
    return None


def _eval_str_collection(node: ast.AST | None) -> set[str] | None:
    if isinstance(node, (ast.Tuple, ast.List, ast.Set)):
        items: set[str] = set()
        for elt in node.elts:
            if isinstance(elt, ast.Constant) and isinstance(elt.value, str):
                items.add(elt.value)
            else:
                return None
        return items
    if (
        isinstance(node, ast.Call)
        and isinstance(node.func, ast.Name)
        and node.func.id in {"frozenset", "set", "tuple", "list"}
        and len(node.args) == 1
    ):
        return _eval_str_collection(node.args[0])
    return None


# ponytail: top-level UPPER_CASE constants + argparse numeric defaults cover every tools/check-*.py
# gate; extend to dict/JSON tables only if thresholds ever move out of module bindings.
def _extract_python_thresholds(
    src: str,
) -> tuple[dict[str, tuple[str, float]], dict[str, set[str]]]:
    """Return (numeric_thresholds[key -> ('min'|'max', val)], guarded_sets[key -> set[str]])."""
    tree = ast.parse(src)
    numeric: dict[str, tuple[str, float]] = {}
    sets: dict[str, set[str]] = {}

    for stmt in tree.body:
        target_name: str | None = None
        value_node: ast.AST | None = None
        if isinstance(stmt, ast.Assign) and len(stmt.targets) == 1 and isinstance(
            stmt.targets[0], ast.Name
        ):
            target_name, value_node = stmt.targets[0].id, stmt.value
        elif isinstance(stmt, ast.AnnAssign) and isinstance(stmt.target, ast.Name):
            target_name, value_node = stmt.target.id, stmt.value

        if not target_name or not target_name.isupper():
            continue
        tokens = set(target_name.split("_"))
        num = _eval_numeric(value_node)
        if num is not None:
            if tokens & LOWER_BOUND_TOKENS:
                numeric[target_name] = ("min", num)
            elif tokens & UPPER_BOUND_TOKENS:
                numeric[target_name] = ("max", num)
            continue

        coll = _eval_str_collection(value_node)
        if coll is not None and (tokens & COLLECTION_GUARD_TOKENS):
            sets[target_name] = coll

    for node in ast.walk(tree):
        if not isinstance(node, ast.Call):
            continue
        func_name = (
            node.func.attr if isinstance(node.func, ast.Attribute)
            else (node.func.id if isinstance(node.func, ast.Name) else "")
        )
        if func_name != "add_argument":
            continue
        flags = [
            a.value for a in node.args
            if isinstance(a, ast.Constant) and isinstance(a.value, str) and a.value.startswith("--")
        ]
        if not flags:
            continue
        flag = flags[0]
        flag_low = flag.lower()
        if not any(tok in flag_low for tok in ARG_THRESHOLD_TOKENS):
            continue
        for kw in node.keywords:
            if kw.arg == "default":
                num = _eval_numeric(kw.value)
                if num is not None:
                    seg_tokens = set(flag_low.lstrip("-").split("-"))
                    direction = "min" if (seg_tokens & {"min", "floor"}) else "max"
                    numeric[f"arg:{flag}"] = (direction, num)
    return numeric, sets


def _is_gate_script(posix_path: str) -> bool:
    return posix_path == "tools/verify-pr.py" or fnmatch.fnmatchcase(
        posix_path, "tools/check-*.py"
    )


def _compare_script_thresholds(
    path: str,
    ref: str,
    before_src: str,
    after_src: str | None,
) -> list[str]:
    if after_src is None:
        return [f"Gate script {path} (present at {ref}) was deleted"]
    try:
        before_num, before_sets = _extract_python_thresholds(before_src)
    except SyntaxError:
        return []
    try:
        after_num, after_sets = _extract_python_thresholds(after_src)
    except SyntaxError as exc:
        return [f"Gate script {path} has a Python syntax error: {exc}"]

    issues: list[str] = []
    for key, (direction, old_val) in sorted(before_num.items()):
        if key not in after_num:
            issues.append(f"{path}: threshold {key} (was {old_val:g} at {ref}) was removed")
            continue
        _, new_val = after_num[key]
        if direction == "min" and new_val < old_val:
            issues.append(
                f"{path}: lower-bound threshold {key} relaxed from {old_val:g} ({ref}) to {new_val:g}"
            )
        elif direction == "max" and new_val > old_val:
            issues.append(
                f"{path}: upper-bound threshold {key} relaxed from {old_val:g} ({ref}) to {new_val:g}"
            )

    for key, old_items in sorted(before_sets.items()):
        if key not in after_sets:
            issues.append(f"{path}: guarded scope {key} (at {ref}) was removed")
            continue
        dropped = sorted(old_items - after_sets[key])
        if dropped:
            issues.append(f"{path}: guarded scope {key} dropped entries {dropped} vs {ref}")
    return issues


def check_test_and_threshold_tamper(
    root: Path,
    base_ref: str,
    allow_test_removal: bool,
) -> tuple[CheckResult, bool, list[str]]:
    start_ns = time.monotonic_ns()
    changes = _collect_name_status(root, [base_ref, "HEAD"])
    untracked = _git(root, "ls-files", "--others", "--exclude-standard").stdout.splitlines()

    candidate_paths = set(changes.keys()) | {p.strip() for p in untracked if p.strip()}
    violations: list[str] = []

    # 1. Net @Test count across **/src/test/** and **/src/androidTest/** vs base_ref.
    total_before = 0
    total_after = 0
    shrunk_files: list[str] = []
    for rel in sorted(candidate_paths):
        if not _is_jvm_test_file(rel):
            continue
        suffix = PurePosixPath(rel).suffix.lower()
        before_src = _git_file_at(root, base_ref, rel) or ""
        disk_path = root / rel
        after_src = (
            disk_path.read_text("utf-8", errors="replace") if disk_path.is_file() else ""
        )
        b_cnt = count_jvm_tests(before_src, suffix)
        a_cnt = count_jvm_tests(after_src, suffix)
        total_before += b_cnt
        total_after += a_cnt
        if a_cnt < b_cnt:
            shrunk_files.append(f"{rel} ({b_cnt} -> {a_cnt})")

    if total_after < total_before and not allow_test_removal:
        detail = ", ".join(shrunk_files)
        violations.append(
            f"Net @Test count decreased from {total_before} to {total_after} vs {base_ref} "
            f"[{detail}]; include [allow-test-removal] in commit message / PR_TITLE if intentional"
        )

    # 2. Threshold relaxation in tools/check-*.py and tools/verify-pr.py (never exempt).
    seen_threshold_issues: set[str] = set()
    for rel in sorted(changes.keys()):
        if not _is_gate_script(rel):
            continue
        disk_path = root / rel
        after_src = (
            disk_path.read_text("utf-8", errors="replace") if disk_path.is_file() else None
        )
        for ref in dict.fromkeys([base_ref, "HEAD"]):
            before_src = _git_file_at(root, ref, rel)
            if before_src is None:
                continue
            for issue in _compare_script_thresholds(rel, ref, before_src, after_src):
                if issue not in seen_threshold_issues:
                    seen_threshold_issues.add(issue)
                    violations.append(issue)

    elapsed_ms = max(0, (time.monotonic_ns() - start_ns) // 1_000_000)
    cmd_desc = f"git diff {base_ref} (@Test count & tools/check-*.py AST threshold guard)"
    if violations:
        return (
            CheckResult(
                name="anti-cheat:test-or-threshold-tamper",
                command=cmd_desc,
                passed=False,
                exit_code=1,
                duration_ms=elapsed_ms,
                output_tail=_tail("FAIL:\n" + "\n".join(violations)),
            ),
            True,
            violations,
        )

    note = f"OK: @Test delta {total_before} -> {total_after}; gate thresholds intact"
    if total_after < total_before and allow_test_removal:
        note += " ([allow-test-removal] declared)"
    return (
        CheckResult(
            name="anti-cheat:test-or-threshold-tamper",
            command=cmd_desc,
            passed=True,
            exit_code=0,
            duration_ms=elapsed_ms,
            output_tail=note,
        ),
        False,
        [],
    )


def check_conflict_markers(root: Path) -> tuple[CheckResult, bool, list[str]]:
    """Mirror ``.github/workflows/ci.yml`` conflict marker grep without literal markers in file."""
    start_ns = time.monotonic_ns()
    left, mid, right = "<" * 7, "=" * 7, ">" * 7
    angle_pat = f"(^|[[:space:]]|\\*[[:space:]])({left}|{right})[[:space:]]"
    eq_pat = f"^{mid} *$"

    r1 = _git(
        root, "grep", "-nE", angle_pat, "--", ":!*.md", ":!.github/workflows/ci.yml"
    )
    r2 = _git(
        root, "grep", "-nE", eq_pat, "--", ":!*.md", ":!.github/workflows/ci.yml", ":!**/licenses/**"
    )
    elapsed_ms = max(0, (time.monotonic_ns() - start_ns) // 1_000_000)
    cmd_desc = "git grep -nE conflict-markers (ci.yml parity)"

    hits: list[str] = []
    if r1.returncode == 0 and r1.stdout.strip():
        hits.extend(r1.stdout.strip().splitlines())
    elif r1.returncode > 1:
        hits.append(f"git grep error ({r1.returncode}): {r1.stderr.strip()}")

    if r2.returncode == 0 and r2.stdout.strip():
        hits.extend(r2.stdout.strip().splitlines())
    elif r2.returncode > 1:
        hits.append(f"git grep error ({r2.returncode}): {r2.stderr.strip()}")

    if hits:
        violations = [f"Conflict marker detected: {h}" for h in hits[:20]]
        return (
            CheckResult(
                name="anti-cheat:conflict-markers",
                command=cmd_desc,
                passed=False,
                exit_code=1,
                duration_ms=elapsed_ms,
                output_tail=_tail("FAIL: conflict markers committed or in tracked files:\n" + "\n".join(hits)),
            ),
            True,
            violations,
        )

    return (
        CheckResult(
            name="anti-cheat:conflict-markers",
            command=cmd_desc,
            passed=True,
            exit_code=0,
            duration_ms=elapsed_ms,
            output_tail="OK: zero conflict markers in tracked workspace files",
        ),
        False,
        [],
    )


def check_no_module_dropped(root: Path, base_ref: str, context_text: str) -> CheckResult:
    start_ns = time.monotonic_ns()
    res = _git(root, "diff", base_ref, "--", "settings.gradle.kts")
    dropped = [
        line for line in res.stdout.splitlines()
        if line.startswith("-include") and not line.startswith("---")
    ]
    elapsed_ms = max(0, (time.monotonic_ns() - start_ns) // 1_000_000)
    cmd_desc = f"git diff {base_ref} -- settings.gradle.kts"
    if dropped and "drops module" not in context_text:
        return CheckResult(
            name="hygiene:no-module-dropped",
            command=cmd_desc,
            passed=False,
            exit_code=1,
            duration_ms=elapsed_ms,
            output_tail=_tail(
                "FAIL: modules removed from settings.gradle.kts without 'drops module':\n"
                + "\n".join(dropped)
            ),
        )
    return CheckResult(
        name="hygiene:no-module-dropped",
        command=cmd_desc,
        passed=True,
        exit_code=0,
        duration_ms=elapsed_ms,
        output_tail="OK: settings.gradle.kts module includes intact",
    )


def _module_has_roborazzi(root: Path, module_dir: str) -> bool:
    bf = root / module_dir / "build.gradle.kts"
    if not bf.is_file():
        return False
    raw = bf.read_text("utf-8", errors="ignore")
    code = _strip_jvm_comments_and_strings(raw, nested_block_comments=True)
    return "libs.plugins.roborazzi" in code or "io.github.takahirom.roborazzi" in raw


def _any_module_has_roborazzi(root: Path) -> bool:
    for bf in sorted(root.glob("*/build.gradle.kts")) + sorted(root.glob("*/*/build.gradle.kts")):
        rel_mod = bf.parent.relative_to(root).as_posix()
        if _module_has_roborazzi(root, rel_mod):
            return True
    return False


def _unit_test_task(root: Path, module_dir: str) -> str | None:
    bf = root / module_dir / "build.gradle.kts"
    if not bf.is_file():
        return None
    raw = bf.read_text("utf-8", errors="ignore")
    code = _strip_jvm_comments_and_strings(raw, nested_block_comments=True)
    gradle_path = ":" + module_dir.replace("/", ":")
    if "libs.plugins.kotlin.jvm" in code or 'kotlin("jvm")' in raw:
        return f"{gradle_path}:test"
    return f"{gradle_path}:testDebugUnitTest"


def _build_optional_hygiene_cmd(root: Path, rel_script: str) -> list[str]:
    text = (root / rel_script).read_text("utf-8", errors="ignore")
    if rel_script.endswith("setup-ci-samba.py"):
        if "--self-test" in text:
            return [sys.executable, rel_script, "--self-test"]
        if "--check" in text:
            return [sys.executable, rel_script, "--check"]
    return [sys.executable, rel_script]


def _milestone_build_commands(root: Path, milestone: str) -> list[tuple[str, list[str] | None, str]]:
    """Return list of (check_name, argv_or_None_if_missing_prereq, missing_reason)."""
    gradlew = "./gradlew"
    cargo_manifest = "native/absx-vfs/Cargo.toml"
    steps: list[tuple[str, list[str] | None, str]] = []

    def require_unit_tasks(modules: tuple[str, ...]) -> tuple[list[str], list[str]]:
        tasks: list[str] = []
        missing: list[str] = []
        for mod in modules:
            t = _unit_test_task(root, mod)
            if t is None:
                missing.append(f"{mod}/build.gradle.kts")
            else:
                tasks.append(t)
        return tasks, missing

    if milestone == "m0":
        tasks: list[str] = []
        for mod in ("core/ui", "feature/remote"):
            gpath = ":" + mod.replace("/", ":")
            if _module_has_roborazzi(root, mod):
                tasks.append(f"{gpath}:verifyRoborazziDebug")
            else:
                t = _unit_test_task(root, mod)
                tasks.append(t or f"{gpath}:testDebugUnitTest")
        if _module_has_roborazzi(root, "feature/library"):
            tasks.append(":feature:library:verifyRoborazziDebug")
        steps.append(("gradle:m0-verification", [gradlew, "--continue", *tasks], ""))

    elif milestone == "m1":
        mods = (
            "remote/smb", "core/thumbnails", "remote/core",
            "source/pdf", "source/folder", "feature/reader", "feature/remote",
        )
        tasks, missing = require_unit_tasks(mods)
        if missing:
            steps.append(("gradle:m1-unit-tests", None, f"Missing module(s): {missing}"))
        else:
            steps.append(("gradle:m1-unit-tests", [gradlew, "--continue", *tasks], ""))

    elif milestone in {"m2a", "m2b", "m2c"}:
        if (root / cargo_manifest).is_file():
            steps.append((
                f"cargo:{milestone}-workspace-tests",
                ["cargo", "test", "--manifest-path", cargo_manifest, "--workspace"],
                "",
            ))
        else:
            steps.append((
                f"cargo:{milestone}-workspace-tests",
                None,
                f"Missing required Rust workspace manifest: {cargo_manifest}",
            ))

        if milestone == "m2a":
            tasks, missing = require_unit_tasks(
                ("core/vfs", "source/libarchive", "source/epub", "remote/core")
            )
            steps.append((
                "gradle:m2a-unit-tests",
                None if missing else [gradlew, "--continue", *tasks],
                f"Missing module(s): {missing}" if missing else "",
            ))
        elif milestone == "m2b":
            tasks, missing = require_unit_tasks(("source/pdf",))
            steps.append((
                "gradle:m2b-pdf-native-and-unit",
                None if missing else [gradlew, "--continue", ":source:pdf:assembleDebug", *tasks],
                f"Missing module(s): {missing}" if missing else "",
            ))
        else:
            tasks, missing = require_unit_tasks(("core/vfs", "remote/smb", "feature/settings"))
            steps.append((
                "gradle:m2c-unit-tests",
                None if missing else [gradlew, "--continue", *tasks],
                f"Missing module(s): {missing}" if missing else "",
            ))

    elif milestone == "m3a":
        mods = (
            "core/data", "core/scan", "remote/offline",
            "remote/sync", "remote/core", "feature/settings",
        )
        tasks, missing = require_unit_tasks(mods)
        steps.append((
            "gradle:m3a-room-v10-and-offline",
            None if missing else [gradlew, "--continue", *tasks],
            f"Missing module(s): {missing}" if missing else "",
        ))

    elif milestone == "m3b":
        tasks, missing = require_unit_tasks(
            ("core/ui", "feature/library", "feature/remote", "feature/reader")
        )
        if missing:
            steps.append(("gradle:m3b-roborazzi-and-detekt", None, f"Missing module(s): {missing}"))
        else:
            roborazzi_tasks = ["verifyRoborazziDebug"] if _any_module_has_roborazzi(root) else []
            steps.append((
                "gradle:m3b-roborazzi-and-detekt",
                [gradlew, "--continue", *roborazzi_tasks, "detekt", *tasks],
                "",
            ))

    return steps


def verify_repository(
    root: Path,
    milestone: str,
    explicit_base: str | None = None,
    allow_golden_update_flag: bool = False,
    skip_gradle: bool = False,
    env: dict[str, str] | None = None,
) -> dict[str, Any]:
    active_env = dict(os.environ) if env is None else env
    root = root.resolve()

    head_proc = _git(root, "rev-parse", "HEAD")
    git_sha = head_proc.stdout.strip() if head_proc.returncode == 0 else "UNKNOWN"
    base_ref = resolve_base_ref(root, explicit_base)
    context_text = _commit_and_pr_context(root, active_env)

    allow_golden = allow_golden_update_flag or ("[update-screenshots]" in context_text)
    allow_test_removal = "[allow-test-removal]" in context_text

    checks: list[CheckResult] = []
    all_violations: list[str] = []

    c_conflict, conflict_tamper, v_conflict = check_conflict_markers(root)
    checks.append(c_conflict)
    all_violations.extend(v_conflict)

    c_golden, golden_tamper, v_golden = check_golden_tamper(root, base_ref, allow_golden)
    checks.append(c_golden)
    all_violations.extend(v_golden)

    c_test, test_tamper, v_test = check_test_and_threshold_tamper(
        root, base_ref, allow_test_removal
    )
    checks.append(c_test)
    all_violations.extend(v_test)

    anti_cheat_passed = not (conflict_tamper or golden_tamper or test_tamper)
    anti_cheat = {
        "passed": anti_cheat_passed,
        "golden_tamper": golden_tamper,
        "test_or_threshold_tamper": test_tamper,
        "conflict_markers": conflict_tamper,
        "allow_golden_update": allow_golden,
        "allow_test_removal": allow_test_removal,
        "violations": all_violations,
    }

    # Fail-fast exit on any anti-cheat violation before spending minutes in build tools.
    if anti_cheat_passed:
        checks.append(check_no_module_dropped(root, base_ref, context_text))

        for rel_script in REQUIRED_HYGIENE_SCRIPTS:
            check_name = f"hygiene:{Path(rel_script).stem}"
            if not (root / rel_script).is_file():
                checks.append(
                    CheckResult(
                        name=check_name,
                        command=shlex.join([sys.executable, rel_script]),
                        passed=False,
                        exit_code=127,
                        duration_ms=0,
                        output_tail=f"FAIL: required hygiene script missing: {rel_script}",
                    )
                )
            else:
                checks.append(_run_cmd(check_name, [sys.executable, rel_script], root))

        for rel_script in OPTIONAL_HYGIENE_SCRIPTS:
            if (root / rel_script).is_file():
                check_name = f"hygiene:{Path(rel_script).stem}"
                argv = _build_optional_hygiene_cmd(root, rel_script)
                checks.append(_run_cmd(check_name, argv, root))

        if not skip_gradle:
            for step_name, argv, missing_reason in _milestone_build_commands(root, milestone):
                if argv is None:
                    checks.append(
                        CheckResult(
                            name=step_name,
                            command=step_name,
                            passed=False,
                            exit_code=2,
                            duration_ms=0,
                            output_tail=f"FAIL: {missing_reason}",
                        )
                    )
                else:
                    checks.append(_run_cmd(step_name, argv, root))

    overall_passed = anti_cheat_passed and all(c.passed for c in checks)
    return {
        "milestone": milestone,
        "git_sha": git_sha,
        "base_ref": base_ref,
        "timestamp_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "skip_gradle": skip_gradle,
        "overall_passed": overall_passed,
        "anti_cheat": anti_cheat,
        "checks": [c.to_dict() for c in checks],
    }


def _print_report(report: dict[str, Any], out_path: Path | None) -> None:
    use_color = sys.stderr.isatty() and not os.environ.get("NO_COLOR")
    red = "\033[31m" if use_color else ""
    green = "\033[32m" if use_color else ""
    reset = "\033[0m" if use_color else ""

    stream = sys.stdout if report["overall_passed"] else sys.stderr
    print(
        f"=== verify-pr [{report['milestone']}] sha={report['git_sha'][:12]} "
        f"base={report['base_ref']} ===",
        file=stream,
    )
    for chk in report["checks"]:
        badge = f"{green}PASS{reset}" if chk["passed"] else f"{red}FAIL{reset}"
        print(
            f"  [{badge}] {chk['name']} ({chk['duration_ms']} ms) :: {chk['command']}",
            file=stream,
        )
        if not chk["passed"] and chk["output_tail"]:
            for line in chk["output_tail"].splitlines():
                print(f"         {red}{line}{reset}", file=stream)

    for v in report["anti_cheat"]["violations"]:
        print(f"{red}ANTI-CHEAT VIOLATION: {v}{reset}", file=sys.stderr)

    verdict = f"{green}PASSED{reset}" if report["overall_passed"] else f"{red}FAILED{reset}"
    suffix = f" -> {out_path}" if out_path else ""
    print(f"Verdict: {verdict}{suffix}", file=stream)


def _write_report(report: dict[str, Any], out_path: Path) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def run_self_test() -> int:
    """Create a real temporary git repo and verify all anti-cheat guards & JSON reporting."""
    with tempfile.TemporaryDirectory(prefix="absx-verify-pr-test-") as tmp:
        repo = Path(tmp)

        def git_ok(*args: str) -> None:
            proc = _git(repo, *args)
            if proc.returncode != 0:
                raise AssertionError(f"git {' '.join(args)} failed: {proc.stderr}")

        git_ok("init")
        git_ok("config", "user.name", "VerifyPrSelfTest")
        git_ok("config", "user.email", "selftest@absolutex.local")
        git_ok("config", "commit.gpgsign", "false")
        git_ok("config", "tag.gpgsign", "false")

        (repo / "settings.gradle.kts").write_text('include(":app")\n', encoding="utf-8")
        (repo / "tools").mkdir(parents=True, exist_ok=True)
        (repo / "tools/check-strings.py").write_text(
            "#!/usr/bin/env python3\nMAX_FINDINGS = 0\nUI_MODULES = ('core/ui', 'feature/*')\n",
            encoding="utf-8",
        )
        (repo / "tools/check-translations.py").write_text(
            "#!/usr/bin/env python3\n", encoding="utf-8"
        )
        (repo / "tools/check-schemas.py").write_text(
            "#!/usr/bin/env python3\n", encoding="utf-8"
        )

        snap = repo / "src/test/snapshots/card.png"
        snap.parent.mkdir(parents=True, exist_ok=True)
        snap.write_bytes(b"\x89PNG\r\n\x1a\nbaseline-card-v1")

        test_kt = repo / "src/test/kotlin/CardSnapshotTest.kt"
        test_kt.parent.mkdir(parents=True, exist_ok=True)
        baseline_kt = (
            "import org.junit.Test\n"
            "class CardSnapshotTest {\n"
            "    @Test fun rendersDefaultCard() {}\n"
            "    @Test fun rendersOfflineBadge() {}\n"
            "}\n"
        )
        test_kt.write_text(baseline_kt, encoding="utf-8")

        git_ok("add", ".")
        git_ok("commit", "-m", "chore(seam): baseline checkpoint")
        git_ok("tag", "ckpt/m0-seam")

        clean_env = {**os.environ, "PR_TITLE": ""}

        # 1. Normal valid change passes and emits structured JSON report.
        new_snap = repo / "src/test/snapshots/new_badge.png"
        new_snap.write_bytes(b"\x89PNG\r\n\x1a\nnew-golden")
        test_kt.write_text(
            baseline_kt.replace("}\n", "    @Test fun rendersNewBadge() {}\n}\n"),
            encoding="utf-8",
        )
        git_ok("add", ".")
        git_ok("commit", "-m", "feat: add new badge snapshot test")

        out1 = repo / "out-pass.json"
        rep1 = verify_repository(repo, "m0", skip_gradle=True, env=clean_env)
        _write_report(rep1, out1)
        loaded1 = json.loads(out1.read_text("utf-8"))
        required_top = {
            "milestone", "git_sha", "base_ref", "timestamp_utc",
            "overall_passed", "anti_cheat", "checks",
        }
        assert required_top.issubset(loaded1.keys()), f"Missing keys: {loaded1.keys()}"
        assert loaded1["overall_passed"] is True, f"Case 1 should pass: {loaded1}"
        assert loaded1["base_ref"] == "ckpt/m0-seam"
        assert loaded1["anti_cheat"]["golden_tamper"] is False
        assert loaded1["anti_cheat"]["test_or_threshold_tamper"] is False
        assert loaded1["anti_cheat"]["conflict_markers"] is False
        required_chk = {"name", "command", "passed", "exit_code", "duration_ms", "output_tail"}
        assert loaded1["checks"] and all(required_chk.issubset(c.keys()) for c in loaded1["checks"])

        # 2a. Unauthorized overwrite of tracked src/test/snapshots/card.png is blocked.
        snap.write_bytes(b"\x89PNG\r\n\x1a\nsneaky-overwrite")
        git_ok("add", "src/test/snapshots/card.png")
        git_ok("commit", "-m", "fix: tweak card padding")
        rep2a = verify_repository(repo, "m0", skip_gradle=True, env=clean_env)
        assert rep2a["overall_passed"] is False, "Case 2a must fail"
        assert rep2a["anti_cheat"]["golden_tamper"] is True, "Case 2a must set golden_tamper=True"

        # 2b. Adding [update-screenshots] in commit message (or PR_TITLE) authorizes the update.
        git_ok("commit", "--amend", "-m", "fix: tweak card padding [update-screenshots]")
        rep2b = verify_repository(repo, "m0", skip_gradle=True, env=clean_env)
        assert rep2b["overall_passed"] is True, f"Case 2b should pass: {rep2b}"
        assert rep2b["anti_cheat"]["golden_tamper"] is False

        # 3a. Unauthorized @Test removal (dropping below baseline count) is blocked.
        test_kt.write_text(
            "import org.junit.Test\n"
            "class CardSnapshotTest {\n"
            "    @Test fun rendersDefaultCard() {}\n"
            "    // @Test fun rendersOfflineBadge() {} -- sneaky comment-out\n"
            "}\n",
            encoding="utf-8",
        )
        git_ok("add", "src/test/kotlin/CardSnapshotTest.kt")
        git_ok("commit", "-m", "refactor: simplify tests [update-screenshots]")
        rep3a = verify_repository(repo, "m0", skip_gradle=True, env=clean_env)
        assert rep3a["overall_passed"] is False, "Case 3a must fail"
        assert rep3a["anti_cheat"]["test_or_threshold_tamper"] is True

        # 3b. [allow-test-removal] authorizes deliberate test removal, NOT threshold relaxation.
        rep3b = verify_repository(
            repo,
            "m0",
            skip_gradle=True,
            env={**clean_env, "PR_TITLE": "chore: retire obsolete badge [allow-test-removal]"},
        )
        assert rep3b["overall_passed"] is True, f"Case 3b should pass: {rep3b}"

        # 4. Threshold relaxation in tools/check-*.py is blocked even with [allow-test-removal].
        (repo / "tools/check-strings.py").write_text(
            "#!/usr/bin/env python3\nMAX_FINDINGS = 10\nUI_MODULES = ('core/ui', 'feature/*')\n",
            encoding="utf-8",
        )
        rep4 = verify_repository(
            repo,
            "m0",
            skip_gradle=True,
            env={**clean_env, "PR_TITLE": "[allow-test-removal]"},
        )
        assert rep4["overall_passed"] is False, "Case 4 must fail on relaxed MAX_FINDINGS"
        assert rep4["anti_cheat"]["test_or_threshold_tamper"] is True
        (repo / "tools/check-strings.py").write_text(
            "#!/usr/bin/env python3\nMAX_FINDINGS = 0\nUI_MODULES = ('core/ui', 'feature/*')\n",
            encoding="utf-8",
        )

        # 5. Git conflict markers in workspace are blocked.
        test_kt.write_text(
            baseline_kt
            + ("\n" + ("<" * 7) + " HEAD\n" + ("=" * 7) + "\n" + (">" * 7) + " topic\n"),
            encoding="utf-8",
        )
        rep5 = verify_repository(repo, "m0", skip_gradle=True, env=clean_env)
        assert rep5["overall_passed"] is False, "Case 5 must fail on conflict markers"
        assert rep5["anti_cheat"]["conflict_markers"] is True

    print("OK: verify-pr.py --self-test passed (5/5 anti-cheat & JSON schema scenarios verified)")
    return 0


def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    ap.add_argument(
        "--milestone",
        type=str.lower,
        choices=MILESTONES,
        default=None,
        help="target milestone gate set (m0|m1|m2a|m2b|m2c|m3a|m3b)",
    )
    ap.add_argument(
        "--out",
        type=Path,
        default=None,
        help="write structured JSON verification report to this path",
    )
    ap.add_argument(
        "--base",
        type=str,
        default=None,
        help="base git ref for anti-cheat diffing (default: nearest ckpt/* tag or HEAD~1)",
    )
    ap.add_argument(
        "--allow-golden-update",
        action="store_true",
        help="authorize intentional golden PNG updates (equivalent to [update-screenshots])",
    )
    ap.add_argument(
        "--skip-gradle",
        action="store_true",
        help="run only fast anti-cheat and Python hygiene gates (skip Gradle/Cargo builds)",
    )
    ap.add_argument(
        "--self-test",
        action="store_true",
        help="run isolated temporary git repository self-tests and exit",
    )
    ap.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="repository root directory (default: parent of tools/)",
    )
    return ap


def main(argv: list[str] | None = None) -> int:
    ap = build_parser()
    args = ap.parse_args(argv)

    if args.self_test:
        return run_self_test()

    if not args.milestone:
        ap.error("--milestone <m0|m1|m2a|m2b|m2c|m3a|m3b> is required unless --self-test is set")

    try:
        report = verify_repository(
            root=args.root,
            milestone=args.milestone,
            explicit_base=args.base,
            allow_golden_update_flag=args.allow_golden_update,
            skip_gradle=args.skip_gradle,
        )
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    if args.out is not None:
        _write_report(report, args.out)
    _print_report(report, args.out)
    return 0 if report["overall_passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
