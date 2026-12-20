#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Reject copyleft (GPL / LGPL / AGPL / SSPL) and unaudited dependencies across Gradle, CMake and Cargo.

    python3 tools/check-licenses.py                # audit repository dependencies (CI gate)
    python3 tools/check-licenses.py --self-test    # in-memory & synthetic fixture self-tests (offline)

Why this exists
---------------
Absolutex ships under Apache-2.0 and links native archive/PDF decoders plus (in M2+) a Rust VFS.
A single transitive GPL, LGPL, AGPL or SSPL dependency — or an UnRAR-derived RAR reader — would
either violate binary redistribution terms or force copyleft obligations onto the whole app.

This gate runs in the fast ``hygiene`` CI job with zero third-party Python packages (Python 3.11+
stdlib only). It inspects every dependency surface in the repository:

  1. ``gradle/libs.versions.toml`` (plus a bypass check over ``**/build.gradle.kts`` for raw
     Maven coordinates) cross-checked against BOTH an audited catalog allowlist AND any POMs
     cached under ``~/.gradle/caches/modules-2/files-2.1`` (walking ``<parent>`` and transitive
     non-test, non-optional ``<dependencies>``).
  2. ``**/CMakeLists.txt`` ``FetchContent_Declare`` blocks (requiring pinned ``SHA256=`` hashes
     and audited permissive licences), ``LICENSE``, ``NOTICE``, and ``**/LICENSES.md`` tables.
  3. ``native/**/Cargo.toml`` & ``Cargo.lock`` (running ``cargo metadata`` when present, falling
     back to TOML inspection, and cleanly reporting ``0 crates`` before M2 lands).
"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import subprocess
import sys
import tempfile
import tomllib
import xml.etree.ElementTree as ET
from collections import deque
from dataclasses import dataclass
from pathlib import Path

# --------------------------------------------------------------------------------------
# Audited Maven & Native allowlists
#
# Why an allowlist alongside POM scanning:
# The `hygiene` job runs before Gradle downloads anything, so `~/.gradle/caches` is empty on a
# cold CI runner and populated on developer machines / `verify-pr.py`. Every coordinate in
# `gradle/libs.versions.toml` must match an audited entry here; when cached POMs ARE present,
# both the POM `<licenses>` (including transitive POMs) and this allowlist must agree that the
# dependency is free of GPL/LGPL/AGPL/SSPL.
# --------------------------------------------------------------------------------------

# Exact `group:artifact` or plugin `id` -> audited SPDX expression.
AUDITED_MAVEN_EXACT: dict[str, str] = {
    "commons-net:commons-net": "Apache-2.0",
    "com.hierynomus:smbj": "Apache-2.0",
    "com.hierynomus:asn-one": "Apache-2.0",
    "com.hierynomus:sshj": "Apache-2.0",
    "net.engio:mbassador": "MIT",
    "junit:junit": "EPL-1.0",
    "org.hamcrest:hamcrest-core": "BSD-3-Clause",
    "org.slf4j:slf4j-api": "MIT",
    "org.robolectric:robolectric": "MIT",
    "dev.detekt": "Apache-2.0",
    "com.google.devtools.ksp": "Apache-2.0",
}

# `group` prefix (matched on dot boundary) -> audited SPDX expression.
AUDITED_MAVEN_PREFIXES: tuple[tuple[str, str], ...] = (
    ("androidx.", "Apache-2.0"),
    ("com.android.", "Apache-2.0"),
    ("com.google.android.", "Apache-2.0"),
    ("com.google.dagger", "Apache-2.0"),
    ("com.google.devtools.ksp", "Apache-2.0"),
    ("com.google.guava", "Apache-2.0"),
    ("com.google.code.findbugs", "Apache-2.0"),
    ("com.google.errorprone", "Apache-2.0"),
    ("com.google.j2objc", "Apache-2.0"),
    ("com.squareup.okhttp3", "Apache-2.0"),
    ("com.squareup.okio", "Apache-2.0"),
    ("io.github.takahirom.roborazzi", "Apache-2.0"),
    ("org.apache.", "Apache-2.0"),
    ("org.bouncycastle", "MIT"),
    ("org.jetbrains.", "Apache-2.0"),
    ("org.robolectric", "MIT"),
)

# Explicitly banned Maven coordinates even if someone tried to wrap them.
BANNED_MAVEN_PREFIXES: tuple[tuple[str, str], ...] = (
    ("com.github.junrar", "UnRAR-derived licence (forbidden; use clean-room libarchive)"),
)

# Audited CMake FetchContent targets -> expected SPDX licence.
AUDITED_CMAKE_TARGETS: dict[str, str] = {
    "xz": "0BSD",
    "libarchive": "BSD-2-Clause",
    "pdfium_prebuilt": "BSD-3-Clause",
}


# --------------------------------------------------------------------------------------
# Licence expression parser & copyleft detector
# --------------------------------------------------------------------------------------

# Strip `WITH <exception>` before testing the base licence, so `Apache-2.0 WITH LLVM-exception`
# tests `Apache-2.0`, while `GPL-2.0-only WITH Classpath-exception` still tests `GPL-2.0-only`
# (and fails unless paired with an approved alternative via `OR`, e.g. `CDDL-1.1 OR GPL-2.0...`).
WITH_EXCEPTION_RE = re.compile(r"\s+WITH\s+[A-Za-z0-9._-]+(?:\s+exception)?\b", re.IGNORECASE)

FORBIDDEN_PATTERNS: tuple[tuple[re.Pattern[str], str], ...] = (
    (re.compile(r"\bAGPL(?:v?\d+(?:\.\d+)*)?(?:-only|-or-later|\+)?\b", re.IGNORECASE), "AGPL"),
    (re.compile(r"\bAffero\b", re.IGNORECASE), "AGPL"),
    (re.compile(r"\bLGPL(?:v?\d+(?:\.\d+)*)?(?:-only|-or-later|\+)?\b", re.IGNORECASE), "LGPL"),
    (re.compile(r"GNU\s+(?:Lesser|Library)\s+General\s+Public", re.IGNORECASE), "LGPL"),
    (re.compile(r"\bLibrary\s+General\s+Public\s+License\b", re.IGNORECASE), "LGPL"),
    (re.compile(r"\bLesser\s+General\s+Public\s+License\b", re.IGNORECASE), "LGPL"),
    (re.compile(r"\bSSPL(?:v?\d+(?:\.\d+)*)?\b", re.IGNORECASE), "SSPL"),
    (re.compile(r"Server\s+Side\s+Public\s+License", re.IGNORECASE), "SSPL"),
    (re.compile(r"\bGPL(?:v?\d+(?:\.\d+)*)?(?:-only|-or-later|\+)?\b", re.IGNORECASE), "GPL"),
    (re.compile(r"GNU\s+General\s+Public\s+License", re.IGNORECASE), "GPL"),
    (re.compile(r"\bUnRAR\b", re.IGNORECASE), "UnRAR"),
)

# Approved non-GPL licence families. Every atomic clause that passes MUST match at least one of
# these AND none of FORBIDDEN_PATTERNS, so `UNKNOWN` or half of `"GNU Lesser/Library General..."`
# never sneaks through as an approved branch of an `OR`.
APPROVED_PATTERNS: tuple[re.Pattern[str], ...] = (
    re.compile(r"\bApache\b", re.IGNORECASE),
    re.compile(r"\bMIT(?:-0)?\b", re.IGNORECASE),
    re.compile(r"\b0BSD\b", re.IGNORECASE),
    re.compile(r"\bBSD\b", re.IGNORECASE),
    re.compile(r"\bISC\b", re.IGNORECASE),
    re.compile(r"\bZlib\b", re.IGNORECASE),
    re.compile(r"\bFTL\b|\bFreeType\b", re.IGNORECASE),
    re.compile(r"\bUnicode\b|\bICU\b", re.IGNORECASE),
    re.compile(r"\bIJG\b|\bIndependent\s+JPEG\s+Group\b", re.IGNORECASE),
    re.compile(r"\blibpng\b|\bPNG\s+Reference\b", re.IGNORECASE),
    re.compile(r"\bMPL\b|\bMozilla\s+Public\s+License\b", re.IGNORECASE),
    re.compile(r"\bEPL\b|\bEclipse\s+Public\s+License\b", re.IGNORECASE),
    re.compile(r"\bEDL\b|\bEclipse\s+Distribution\s+License\b", re.IGNORECASE),
    re.compile(r"\bCDDL\b|\bCommon\s+Development\s+and\s+Distribution\b", re.IGNORECASE),
    re.compile(r"\bCC0(?:-1\.0)?\b|\bPublic\s+Domain\b|\bUnlicense\b", re.IGNORECASE),
    re.compile(r"\bBouncy\s+Castle\b", re.IGNORECASE),
    re.compile(r"\bPSF(?:-2\.0)?\b|\bPython(?:-2\.0)?\b", re.IGNORECASE),
    re.compile(r"\bBSL-1\.0\b|\bBoost\s+Software\s+License\b", re.IGNORECASE),
)

# Exact audited prose string in `source/pdf/LICENSES.md` (Anti-Grain Geometry 2.3), which contains
# parentheses and slashes that are English prose rather than SPDX grouping operators.
PERMISSIVE_CUSTOM_PROSE_RE = re.compile(
    r"^\s*Permissive\s+custom\s*\(copy/use/modify/sell\s+granted,\s*notice\s+retained\)\s*$",
    re.IGNORECASE,
)

# Oracle/Jakarta POM prose string representing dual licensing (CDDL 1.1 OR GPL-2.0-with-CPE).
CDDL_DUAL_PROSE_RE = re.compile(
    r"^\s*(?:Dual\s+license\s+consisting\s+of\s+the\s+)?CDDL(?:\s+v?\d+(?:\.\d+)*)?\s*"
    r"(?:\+|\band\b|\bor\b)\s*GPLv?2(?:\.\d+)?\s+with\s+classpath\s+exception\s*$",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class Verdict:
    allowed: bool
    reason: str


def _eval_atom(raw_atom: str) -> Verdict:
    atom = raw_atom.strip()
    if not atom or atom in ("-", "—", "NONE", "NOASSERTION", "UNKNOWN"):
        return Verdict(False, f"missing or unknown licence ({raw_atom!r})")

    base = WITH_EXCEPTION_RE.sub("", atom).strip()
    for pat, family in FORBIDDEN_PATTERNS:
        if pat.search(base):
            return Verdict(False, f"forbidden {family} licence ({atom!r})")

    for pat in APPROVED_PATTERNS:
        if pat.search(base):
            return Verdict(True, atom)

    return Verdict(False, f"unapproved or unrecognised licence ({atom!r})")


def _tokenize_expr(expr: str) -> list[str]:
    """Tokenize an SPDX / Cargo / Maven licence expression into `(`, `)`, `AND`, `OR`, and atoms.

    # ponytail: lightweight one-pass tokenizer over SPDX/Cargo expressions (`OR`, `AND`, `/`, `()`)
    # rather than a full EBNF SPDX 3.0 parser; upgrade only if nested `WITH` expressions appear.
    """
    normalized = expr.strip()
    if CDDL_DUAL_PROSE_RE.match(normalized):
        normalized = "CDDL-1.1 OR GPL-2.0-only WITH Classpath-exception"
    # Strip URLs inside parentheses or standalone only if not needed; avoid splitting `http://` on `/`.
    normalized = re.sub(r"https?://\S+", lambda m: m.group(0).replace("/", "\x00"), normalized)

    raw_parts = re.split(
        r"(\(|\)|\s+OR\s+|\s+AND\s+|\s*/\s*)",
        normalized,
        flags=re.IGNORECASE,
    )
    tokens: list[str] = []
    for part in raw_parts:
        if not part or not part.strip():
            continue
        p = part.strip().replace("\x00", "/")
        up = p.upper()
        if p in ("(", ")"):
            tokens.append(p)
        elif up == "OR" or p == "/":
            tokens.append("OR")
        elif up == "AND":
            tokens.append("AND")
        else:
            tokens.append(p)
    return tokens


def evaluate_license(expr: str | None) -> Verdict:
    """Evaluate a licence expression (`AND` binds tighter than `OR`).

    Under dual licensing (`A OR B`), the dependency is allowed if AT LEAST ONE branch is an
    approved non-copyleft licence (e.g. `MIT OR GPL-2.0` -> elect `MIT`). Under conjunction
    (`A AND B`), EVERY branch must be approved (so `MIT AND GPL-2.0` is rejected).
    """
    if expr is None or not expr.strip():
        return Verdict(False, "empty licence declaration")

    stripped = expr.strip()
    if PERMISSIVE_CUSTOM_PROSE_RE.match(stripped):
        return Verdict(True, stripped)

    tokens = _tokenize_expr(stripped)
    if not tokens:
        return Verdict(False, "empty licence declaration")

    pos = 0

    def parse_or() -> Verdict:
        nonlocal pos
        left = parse_and()
        reasons = [left.reason]
        allowed = left.allowed
        elected = left.reason if left.allowed else ""
        while pos < len(tokens) and tokens[pos] == "OR":
            pos += 1
            right = parse_and()
            reasons.append(right.reason)
            if right.allowed and not allowed:
                allowed = True
                elected = right.reason
        if allowed:
            return Verdict(True, elected)
        return Verdict(False, "; ".join(reasons))

    def parse_and() -> Verdict:
        nonlocal pos
        left = parse_primary()
        while pos < len(tokens) and tokens[pos] == "AND":
            pos += 1
            right = parse_primary()
            if not left.allowed:
                continue
            if not right.allowed:
                left = Verdict(False, right.reason)
            else:
                left = Verdict(True, f"{left.reason} AND {right.reason}")
        return left

    def parse_primary() -> Verdict:
        nonlocal pos
        if pos >= len(tokens):
            return Verdict(False, f"truncated licence expression ({expr!r})")
        tok = tokens[pos]
        if tok == "(":
            pos += 1
            inner = parse_or()
            if pos >= len(tokens) or tokens[pos] != ")":
                return Verdict(False, f"unclosed '(' in licence expression ({expr!r})")
            pos += 1
            return inner
        if tok in (")", "AND", "OR"):
            return Verdict(False, f"malformed licence expression near {tok!r} ({expr!r})")
        pos += 1
        return _eval_atom(tok)

    verdict = parse_or()
    if pos != len(tokens):
        return Verdict(False, f"trailing tokens in licence expression ({expr!r})")
    return verdict


def evaluate_pom_licenses(names: list[str]) -> Verdict:
    """Evaluate a Maven POM `<licenses>` list.

    Multiple `<license>` entries in a Maven POM (such as JNA's `LGPL-2.1` + `Apache-2.0`) denote
    alternative licensing offers; each entry is wrapped in parentheses and joined with `OR`.
    """
    cleaned = [n.strip() for n in names if n and n.strip()]
    if not cleaned:
        return Verdict(False, "POM carries no <license> name or URL")
    verdicts = [evaluate_license(c) for c in cleaned]
    for v in verdicts:
        if v.allowed:
            return v
    return Verdict(False, "; ".join(v.reason for v in verdicts))


# --------------------------------------------------------------------------------------
# 1. Gradle / Maven audit (libs.versions.toml + build.gradle.kts + ~/.gradle/caches)
# --------------------------------------------------------------------------------------

RAW_DEP_CALL_RE = re.compile(
    r"\b(?:implementation|api|compileOnly|runtimeOnly|ksp|kapt|testImplementation|"
    r"testRuntimeOnly|androidTestImplementation)\s*\(\s*\"([^\"]+)\"\s*\)"
)


def _lookup_audited_maven(coord: str) -> tuple[bool, str]:
    """Return `(is_banned, license_or_reason)` for `group:artifact` or plugin `id`."""
    for prefix, why in BANNED_MAVEN_PREFIXES:
        if coord == prefix or coord.startswith(prefix + ".") or coord.startswith(prefix + ":"):
            return True, why
    if coord in AUDITED_MAVEN_EXACT:
        return False, AUDITED_MAVEN_EXACT[coord]
    group = coord.split(":", 1)[0]
    for prefix, spdx in AUDITED_MAVEN_PREFIXES:
        if prefix.endswith("."):
            if group.startswith(prefix) or group == prefix[:-1]:
                return False, spdx
        elif group == prefix or group.startswith(prefix + "."):
            return False, spdx
    return False, ""


def _strip_ns(tag: str) -> str:
    return tag.split("}", 1)[-1]


def _substitute_props(val: str, props: dict[str, str]) -> str:
    def repl(m: re.Match[str]) -> str:
        return props.get(m.group(1), m.group(0))

    return re.sub(r"\$\{([^}]+)\}", repl, val)


def _find_cached_pom(cache_dir: Path, group: str, artifact: str, version: str) -> Path | None:
    adir = cache_dir / group / artifact
    if not adir.is_dir():
        return None
    if version and not version.startswith("$") and not version.startswith("["):
        vdir = adir / version
        if vdir.is_dir():
            poms = sorted(vdir.rglob("*.pom"))
            return poms[0] if poms else None
        return None
    # BOM-managed (no explicit version in catalog/POM): inspect the latest cached version if any.
    poms = sorted(adir.rglob("*.pom"))
    return poms[-1] if poms else None


def _parse_pom_file(
    pom_path: Path,
) -> tuple[list[str], tuple[str, str, str] | None, list[tuple[str, str, str]], dict[str, str]]:
    root = ET.parse(pom_path).getroot()
    props: dict[str, str] = {}
    licenses: list[str] = []
    parent: tuple[str, str, str] | None = None
    raw_deps: list[tuple[str, str, str, str, str]] = []
    own_version = ""
    own_group = ""

    for child in root:
        t = _strip_ns(child.tag)
        if t == "version" and child.text:
            own_version = child.text.strip()
        elif t == "groupId" and child.text:
            own_group = child.text.strip()
        elif t == "properties":
            for p in child:
                if p.text:
                    props[_strip_ns(p.tag)] = p.text.strip()
        elif t == "licenses":
            for lic in child:
                if _strip_ns(lic.tag) != "license":
                    continue
                name = url = ""
                for f in lic:
                    ft = _strip_ns(f.tag)
                    if ft == "name" and f.text:
                        name = f.text.strip()
                    elif ft == "url" and f.text:
                        url = f.text.strip()
                if name or url:
                    licenses.append(name or url)
        elif t == "parent":
            pg = pa = pv = ""
            for f in child:
                ft = _strip_ns(f.tag)
                if ft == "groupId" and f.text:
                    pg = f.text.strip()
                elif ft == "artifactId" and f.text:
                    pa = f.text.strip()
                elif ft == "version" and f.text:
                    pv = f.text.strip()
            if pg and pa:
                parent = (pg, pa, pv)
        elif t == "dependencies":
            for dep in child:
                if _strip_ns(dep.tag) != "dependency":
                    continue
                dg = da = dv = scope = opt = ""
                for f in dep:
                    ft = _strip_ns(f.tag)
                    if ft == "groupId" and f.text:
                        dg = f.text.strip()
                    elif ft == "artifactId" and f.text:
                        da = f.text.strip()
                    elif ft == "version" and f.text:
                        dv = f.text.strip()
                    elif ft == "scope" and f.text:
                        scope = f.text.strip()
                    elif ft == "optional" and f.text:
                        opt = f.text.strip()
                raw_deps.append((dg, da, dv, scope, opt))

    eff_version = own_version or (parent[2] if parent else "")
    eff_group = own_group or (parent[0] if parent else "")
    if eff_version:
        props.setdefault("project.version", eff_version)
        props.setdefault("pom.version", eff_version)
    if eff_group:
        props.setdefault("project.groupId", eff_group)

    deps: list[tuple[str, str, str]] = []
    for dg, da, dv, scope, opt in raw_deps:
        if scope in ("test", "provided") or opt.lower() == "true":
            continue
        rg = _substitute_props(dg, props)
        ra = _substitute_props(da, props)
        rv = _substitute_props(dv, props)
        if rg and ra and not rg.startswith("$") and not ra.startswith("$"):
            deps.append((rg, ra, rv))
    return licenses, parent, deps, props


def _resolve_pom_licenses(
    cache_dir: Path, group: str, artifact: str, version: str, depth: int = 0
) -> list[str]:
    if depth > 8:
        return []
    pom = _find_cached_pom(cache_dir, group, artifact, version)
    if pom is None:
        return []
    try:
        lics, parent, _, _ = _parse_pom_file(pom)
    except ET.ParseError:
        return []
    if lics:
        return lics
    if parent is not None:
        return _resolve_pom_licenses(cache_dir, parent[0], parent[1], parent[2], depth + 1)
    return []


@dataclass
class AuditReport:
    catalog_entries: int = 0
    cached_poms_checked: int = 0
    allowlist_only_checked: int = 0
    cmake_targets_checked: int = 0
    doc_components_checked: int = 0
    cargo_crates_checked: int = 0
    errors: list[str] | None = None

    def __post_init__(self) -> None:
        if self.errors is None:
            self.errors = []


def scan_gradle(root: Path, gradle_cache: Path | None, report: AuditReport) -> None:
    catalog_path = root / "gradle" / "libs.versions.toml"
    if not catalog_path.is_file():
        report.errors.append(f"{catalog_path}: missing Gradle version catalog")
        return

    data = tomllib.loads(catalog_path.read_text(encoding="utf-8"))
    versions: dict[str, str] = {k: str(v) for k, v in data.get("versions", {}).items()}

    def resolve_ver(spec: dict) -> str:
        v = spec.get("version")
        if isinstance(v, str):
            return v
        if isinstance(v, dict) and "ref" in v:
            ref = v["ref"]
            if ref not in versions:
                report.errors.append(f"gradle/libs.versions.toml: unresolved version.ref={ref!r}")
                return ""
            return versions[ref]
        return ""

    roots: list[tuple[str, str, str, str]] = []  # (label, group, artifact, version)
    for alias, spec in sorted(data.get("libraries", {}).items()):
        module = spec.get("module", "")
        if ":" not in module:
            report.errors.append(f"gradle/libs.versions.toml: library {alias!r} invalid module {module!r}")
            continue
        group, artifact = module.split(":", 1)
        ver = resolve_ver(spec)
        roots.append((f"library:{alias} ({module}:{ver or 'BOM'})", group, artifact, ver))

    for alias, spec in sorted(data.get("plugins", {}).items()):
        pid = spec.get("id", "")
        if not pid:
            report.errors.append(f"gradle/libs.versions.toml: plugin {alias!r} missing id")
            continue
        ver = resolve_ver(spec)
        roots.append((f"plugin:{alias} ({pid}:{ver or 'unspecified'})", pid, f"{pid}.gradle.plugin", ver))

    # Guard against bypassing `libs.versions.toml` with raw string coordinates in build.gradle.kts.
    for kts in sorted(root.rglob("build.gradle.kts")):
        if any(part in (".gradle", "build") for part in kts.relative_to(root).parts):
            continue
        rel = kts.relative_to(root).as_posix()
        for lineno, line in enumerate(kts.read_text(encoding="utf-8").splitlines(), 1):
            stripped = line.split("//", 1)[0]
            for m in RAW_DEP_CALL_RE.finditer(stripped):
                raw_coord = m.group(1)
                parts = raw_coord.split(":")
                if len(parts) >= 2:
                    g, a = parts[0], parts[1]
                    v = parts[2] if len(parts) >= 3 else ""
                    roots.append((f"{rel}:{lineno} ({raw_coord})", g, a, v))

    report.catalog_entries = len(roots)
    cache_dir = gradle_cache if (gradle_cache and gradle_cache.is_dir()) else None

    queue: deque[tuple[str, str, str, str, bool]] = deque()
    for label, g, a, v in roots:
        coord = g if a == f"{g}.gradle.plugin" else f"{g}:{a}"
        is_banned, audited = _lookup_audited_maven(coord)
        if is_banned:
            report.errors.append(f"{label}: {audited}")
            continue
        if not audited:
            # Allow a cached POM to supply the licence only if it passes; otherwise fail closed.
            if cache_dir is None or _find_cached_pom(cache_dir, g, a, v) is None:
                report.errors.append(
                    f"{label}: unaudited dependency `{coord}` (not in AUDITED_MAVEN_* allowlist "
                    f"and no cached POM found)"
                )
                continue
        else:
            verdict = evaluate_license(audited)
            if not verdict.allowed:
                report.errors.append(f"{label}: allowlist entry rejected — {verdict.reason}")
                continue
        queue.append((label, g, a, v, True))

    visited: set[tuple[str, str, str]] = set()
    while queue:
        origin, g, a, v, is_direct = queue.popleft()
        key = (g, a, v)
        if key in visited:
            continue
        visited.add(key)

        is_banned, ban_why = _lookup_audited_maven(f"{g}:{a}")
        if is_banned:
            report.errors.append(f"{origin} -> {g}:{a}:{v}: {ban_why}")
            continue

        if cache_dir is None:
            if is_direct:
                report.allowlist_only_checked += 1
            continue

        pom = _find_cached_pom(cache_dir, g, a, v)
        if pom is None:
            if is_direct:
                report.allowlist_only_checked += 1
            continue

        report.cached_poms_checked += 1
        lics = _resolve_pom_licenses(cache_dir, g, a, v)
        if lics:
            verdict = evaluate_pom_licenses(lics)
            if not verdict.allowed:
                report.errors.append(
                    f"POM {g}:{a}:{v} (via {origin}): {verdict.reason}"
                )
        else:
            # Fall back to audited allowlist if a parent POM is outside the local cache.
            _, fallback = _lookup_audited_maven(f"{g}:{a}")
            if not fallback:
                report.errors.append(
                    f"POM {g}:{a}:{v} (via {origin}): no <licenses> in cached POM chain and not allowlisted"
                )
            else:
                verdict = evaluate_license(fallback)
                if not verdict.allowed:
                    report.errors.append(f"POM {g}:{a}:{v} (via {origin}): {verdict.reason}")

        try:
            _, _, deps, _ = _parse_pom_file(pom)
        except ET.ParseError as exc:
            report.errors.append(f"POM {pom}: malformed XML ({exc})")
            continue

        for dg, da, dv in deps:
            if (dg, da, dv) not in visited:
                queue.append((f"{g}:{a}", dg, da, dv, False))


# --------------------------------------------------------------------------------------
# 2. CMakeLists.txt, LICENSE, NOTICE & LICENSES.md audit
# --------------------------------------------------------------------------------------

FETCH_CONTENT_RE = re.compile(
    r"FetchContent_Declare\s*\(\s*([A-Za-z0-9_.-]+)(.*?)\)",
    re.DOTALL | re.IGNORECASE,
)
SHA256_RE = re.compile(r"URL_HASH\s+SHA256=[0-9a-fA-F]{64}\b")
CMAKE_SPDX_HINT_RE = re.compile(
    r"#\s*check-license:\s*([A-Za-z0-9_.-]+)\s*=\s*([^\n]+)",
    re.IGNORECASE,
)


def scan_cmake_and_docs(root: Path, report: AuditReport) -> None:
    root_license = root / "LICENSE"
    root_notice = root / "NOTICE"
    if not root_license.is_file():
        report.errors.append("LICENSE: missing root project LICENSE file")
    else:
        text = root_license.read_text(encoding="utf-8")
        if "Apache License" not in text or "Version 2.0" not in text:
            report.errors.append("LICENSE: root LICENSE does not appear to be Apache-2.0")

    if not root_notice.is_file():
        report.errors.append("NOTICE: missing root NOTICE file")

    for cmake in sorted(root.rglob("CMakeLists.txt")):
        rel_parts = cmake.relative_to(root).parts
        if any(p in ("build", ".cxx", ".gradle", "target") for p in rel_parts):
            continue
        rel = cmake.relative_to(root).as_posix()
        src = cmake.read_text(encoding="utf-8")
        inline_hints = {}
        for m_hint in CMAKE_SPDX_HINT_RE.finditer(src):
            inline_hints[m_hint.group(1).strip()] = m_hint.group(2).strip()

        for m in FETCH_CONTENT_RE.finditer(src):
            target = m.group(1)
            body = m.group(2)
            report.cmake_targets_checked += 1
            if not SHA256_RE.search(body):
                report.errors.append(
                    f"{rel}: FetchContent_Declare({target}) lacks a pinned 64-hex URL_HASH SHA256=..."
                )
            spdx = inline_hints.get(target) or AUDITED_CMAKE_TARGETS.get(target)
            if not spdx:
                report.errors.append(
                    f"{rel}: FetchContent_Declare({target}) is unaudited; declare "
                    f"`# check-license: {target} = <SPDX>` or add to AUDITED_CMAKE_TARGETS"
                )
                continue
            verdict = evaluate_license(spdx)
            if not verdict.allowed:
                report.errors.append(
                    f"{rel}: FetchContent_Declare({target}) licence rejected — {verdict.reason}"
                )

    # Parse Markdown inventory tables (`| Component | Licence | SPDX |`) in any `LICENSES.md`.
    for lic_md in sorted(root.rglob("LICENSES.md")):
        rel_parts = lic_md.relative_to(root).parts
        if any(p in ("build", ".cxx", ".gradle", "target") for p in rel_parts):
            continue
        rel = lic_md.relative_to(root).as_posix()
        lines = lic_md.read_text(encoding="utf-8").splitlines()
        in_table = False
        spdx_col = -1
        lic_col = -1
        for lineno, line in enumerate(lines, 1):
            s = line.strip()
            if not s.startswith("|") or not s.endswith("|"):
                in_table = False
                continue
            cells = [c.strip().strip("`") for c in s.strip("|").split("|")]
            lower = [c.lower() for c in cells]
            if not in_table:
                if "component" in lower and ("licence" in lower or "license" in lower or "spdx" in lower):
                    in_table = True
                    spdx_col = lower.index("spdx") if "spdx" in lower else -1
                    lic_col = (
                        lower.index("licence")
                        if "licence" in lower
                        else (lower.index("license") if "license" in lower else -1)
                    )
                continue
            if all(set(c) <= {"-", ":", " "} for c in cells):
                continue
            component = cells[0] if cells else f"row-{lineno}"
            spdx_val = cells[spdx_col] if (0 <= spdx_col < len(cells)) else ""
            lic_val = cells[lic_col] if (0 <= lic_col < len(cells)) else ""
            candidate = spdx_val if spdx_val not in ("", "-", "—") else lic_val
            report.doc_components_checked += 1
            verdict = evaluate_license(candidate)
            if not verdict.allowed:
                report.errors.append(
                    f"{rel}:{lineno} ({component}): {verdict.reason}"
                )


# --------------------------------------------------------------------------------------
# 3. Rust / Cargo audit (`native/**/Cargo.toml` & `Cargo.lock`)
# --------------------------------------------------------------------------------------

def scan_cargo(root: Path, report: AuditReport) -> None:
    manifests: list[Path] = []
    native_dir = root / "native"
    if native_dir.is_dir():
        manifests.extend(
            p for p in sorted(native_dir.rglob("Cargo.toml"))
            if "target" not in p.relative_to(root).parts
        )
    root_cargo = root / "Cargo.toml"
    if root_cargo.is_file():
        manifests.insert(0, root_cargo)

    if not manifests:
        return

    cargo_bin = shutil.which("cargo")
    workspace_roots: list[Path] = []
    member_subdirs: set[Path] = set()

    # First pass: inspect every Cargo.toml directly via tomllib so workspace & member manifests
    # are checked even when `cargo` is unavailable or `--offline` metadata is used.
    workspace_inherited_license: dict[Path, str] = {}
    for mf in manifests:
        data = tomllib.loads(mf.read_text(encoding="utf-8"))
        ws = data.get("workspace")
        if isinstance(ws, dict):
            workspace_roots.append(mf)
            ws_pkg = ws.get("package", {})
            if isinstance(ws_pkg, dict) and isinstance(ws_pkg.get("license"), str):
                workspace_inherited_license[mf.parent.resolve()] = ws_pkg["license"]
            for member_glob in ws.get("members", []):
                for member_dir in mf.parent.glob(member_glob):
                    if (member_dir / "Cargo.toml").is_file():
                        member_subdirs.add((member_dir / "Cargo.toml").resolve())

    if not workspace_roots:
        workspace_roots = [mf for mf in manifests if mf.resolve() not in member_subdirs]

    seen_crates: set[tuple[str, str]] = set()

    if cargo_bin:
        for ws_mf in workspace_roots:
            rel = ws_mf.relative_to(root).as_posix()
            # Try `--offline` first so CI hygiene stays fast and offline-safe; fall back to
            # standard `cargo metadata` only if the local cache hasn't been hydrated yet.
            proc: subprocess.CompletedProcess[str] | None = None
            try:
                proc = subprocess.run(
                    [cargo_bin, "metadata", "--format-version", "1", "--manifest-path", str(ws_mf), "--offline"],
                    capture_output=True,
                    text=True,
                    timeout=30,
                )
                if proc.returncode != 0:
                    proc = subprocess.run(
                        [cargo_bin, "metadata", "--format-version", "1", "--manifest-path", str(ws_mf)],
                        capture_output=True,
                        text=True,
                        timeout=60,
                    )
            except (subprocess.TimeoutExpired, OSError):
                proc = None
            if proc is not None and proc.returncode == 0:
                meta = json.loads(proc.stdout)
                for pkg in meta.get("packages", []):
                    name = pkg.get("name", "")
                    ver = pkg.get("version", "")
                    if (name, ver) in seen_crates:
                        continue
                    seen_crates.add((name, ver))
                    report.cargo_crates_checked += 1
                    lic = pkg.get("license")
                    verdict = evaluate_license(lic)
                    if not verdict.allowed:
                        report.errors.append(
                            f"Cargo crate {name} v{ver} (via {rel}): {verdict.reason}"
                        )
                continue
            # If cargo metadata failed (e.g. offline without vendor/cache), fall through to TOML scan
            # if there is no external dependency, or report the metadata failure if Cargo.lock has deps.

    # Direct TOML fallback / supplement for every in-tree Cargo.toml & Cargo.lock.
    for mf in manifests:
        rel = mf.relative_to(root).as_posix()
        data = tomllib.loads(mf.read_text(encoding="utf-8"))
        pkg = data.get("package")
        if isinstance(pkg, dict):
            name = str(pkg.get("name", rel))
            ver = str(pkg.get("version", "0.0.0"))
            if (name, ver) not in seen_crates:
                seen_crates.add((name, ver))
                report.cargo_crates_checked += 1
                raw_lic = pkg.get("license")
                if isinstance(raw_lic, dict) and raw_lic.get("workspace") is True:
                    # Resolve inherited `license.workspace = true` from nearest workspace parent.
                    lic_str = ""
                    for parent_dir in [mf.parent.resolve(), *mf.parent.resolve().parents]:
                        if parent_dir in workspace_inherited_license:
                            lic_str = workspace_inherited_license[parent_dir]
                            break
                else:
                    lic_str = raw_lic if isinstance(raw_lic, str) else ""
                verdict = evaluate_license(lic_str)
                if not verdict.allowed:
                    report.errors.append(f"{rel} ({name}): {verdict.reason}")

        lock_path = mf.with_name("Cargo.lock")
        if lock_path.is_file():
            lock_data = tomllib.loads(lock_path.read_text(encoding="utf-8"))
            unverified = []
            for lpkg in lock_data.get("package", []):
                lname = str(lpkg.get("name", ""))
                lver = str(lpkg.get("version", ""))
                if (lname, lver) not in seen_crates and lpkg.get("source"):
                    unverified.append(f"{lname}@{lver}")
            if unverified:
                report.errors.append(
                    f"{lock_path.relative_to(root).as_posix()}: {len(unverified)} external crate(s) "
                    f"could not be verified via `cargo metadata` ({', '.join(unverified[:5])})"
                )


# --------------------------------------------------------------------------------------
# Self-test (offline, zero network, in-memory expressions + synthetic repo fixtures)
# --------------------------------------------------------------------------------------

EXPRESSION_FIXTURES: tuple[tuple[str, str, bool], ...] = (
    # Permissive & weak-copyleft allowed cases
    ("plain Apache-2.0", "Apache-2.0", True),
    ("plain MIT", "MIT", True),
    ("plain 0BSD", "0BSD", True),
    ("plain BSD-3-Clause", "BSD-3-Clause", True),
    ("dual MIT OR Apache-2.0", "MIT OR Apache-2.0", True),
    ("dual MPL-2.0 OR Apache-2.0", "MPL-2.0 OR Apache-2.0", True),
    ("Cargo slash dual MIT/Apache-2.0", "MIT/Apache-2.0", True),
    ("dual MIT OR GPL-2.0-only (elect MIT)", "MIT OR GPL-2.0-only", True),
    ("dual LGPL-2.1-or-later OR Apache-2.0", "LGPL-2.1-or-later OR Apache-2.0", True),
    ("grouped (MIT AND GPL-2.0) OR Apache-2.0", "(MIT AND GPL-2.0) OR Apache-2.0", True),
    ("grouped Apache-2.0 AND (MIT OR GPL-3.0)", "Apache-2.0 AND (MIT OR GPL-3.0)", True),
    ("Apache-2.0 WITH LLVM-exception", "Apache-2.0 WITH LLVM-exception", True),
    ("IJG AND BSD-3-Clause", "IJG AND BSD-3-Clause", True),
    ("FreeType FTL", "FTL", True),
    ("Unicode-3.0", "Unicode-3.0", True),
    ("Zlib", "Zlib", True),
    ("Oracle CDDL + GPLv2 with classpath exception", "CDDL + GPLv2 with classpath exception", True),
    (
        "AGG 2.3 permissive custom prose",
        "Permissive custom (copy/use/modify/sell granted, notice retained)",
        True,
    ),
    # Copyleft / unapproved rejected cases
    ("pure GPL-2.0", "GPL-2.0", False),
    ("pure GPL-2.0-only", "GPL-2.0-only", False),
    ("pure GPL-3.0-or-later", "GPL-3.0-or-later", False),
    ("pure GPLv3+", "GPLv3+", False),
    ("pure LGPL-2.1", "LGPL-2.1", False),
    ("pure LGPL-2.1-only", "LGPL-2.1-only", False),
    ("pure LGPL-3.0-or-later", "LGPL-3.0-or-later", False),
    ("prose GNU Lesser General Public License v2.1", "GNU Lesser General Public License, Version 2.1", False),
    ("slash prose GNU Lesser/Library General Public License", "GNU Lesser/Library General Public License", False),
    ("pure AGPL-3.0", "AGPL-3.0", False),
    ("prose GNU Affero General Public License", "GNU Affero General Public License v3", False),
    ("pure SSPL-1.0", "SSPL-1.0", False),
    ("prose Server Side Public License", "Server Side Public License, v 1", False),
    ("conjunction MIT AND GPL-2.0", "MIT AND GPL-2.0", False),
    ("conjunction Apache-2.0 AND LGPL-2.1", "Apache-2.0 AND LGPL-2.1", False),
    ("dual both forbidden LGPL-2.1 OR GPL-3.0", "LGPL-2.1 OR GPL-3.0", False),
    ("UNKNOWN OR GPL-3.0 must not pass via UNKNOWN", "UNKNOWN OR GPL-3.0", False),
    ("UnRAR restriction", "UnRAR", False),
    ("empty licence", "", False),
    ("unknown proprietary string", "Acme Proprietary 1.0", False),
)


def _write_minimal_fixture_repo(root: Path) -> Path:
    (root / "LICENSE").write_text("Apache License\nVersion 2.0, January 2004\n", encoding="utf-8")
    (root / "NOTICE").write_text("Absolutex Notice\n", encoding="utf-8")
    (root / "gradle").mkdir(parents=True, exist_ok=True)
    (root / "gradle" / "libs.versions.toml").write_text(
        '[versions]\nsmbj = "0.15.0"\n[libraries]\n'
        'smbj = { module = "com.hierynomus:smbj", version.ref = "smbj" }\n',
        encoding="utf-8",
    )
    cache = root / ".fake-gradle-cache"
    return cache


def _write_fake_pom(cache: Path, group: str, artifact: str, version: str, lic_names: list[str]) -> None:
    pdir = cache / group / artifact / version / "deadbeef"
    pdir.mkdir(parents=True, exist_ok=True)
    lic_xml = "".join(f"<license><name>{n}</name></license>" for n in lic_names)
    (pdir / f"{artifact}-{version}.pom").write_text(
        f"<project><groupId>{group}</groupId><artifactId>{artifact}</artifactId>"
        f"<version>{version}</version><licenses>{lic_xml}</licenses></project>",
        encoding="utf-8",
    )


def self_test() -> int:
    failures = 0
    for name, expr, want_ok in EXPRESSION_FIXTURES:
        verdict = evaluate_license(expr)
        if verdict.allowed != want_ok:
            failures += 1
            print(f"FAIL  expr: {name}: {expr!r} -> {verdict} (expected allowed={want_ok})")

    # Multi-license POM fixtures
    if not evaluate_pom_licenses(["LGPL, version 2.1", "Apache License v2.0"]).allowed:
        failures += 1
        print("FAIL  pom: dual LGPL-2.1 + Apache-2.0 should be allowed")
    if evaluate_pom_licenses(["LGPL, version 2.1", "GPL-3.0-only"]).allowed:
        failures += 1
        print("FAIL  pom: LGPL-2.1 + GPL-3.0 should be rejected")

    # Synthetic repository integration checks (no network, isolated temp dirs)
    synthetic_checks = 0

    # Case 1: Clean repo + dual-licensed cached POM passes
    synthetic_checks += 1
    with tempfile.TemporaryDirectory() as tmp:
        r = Path(tmp)
        cache = _write_minimal_fixture_repo(r)
        _write_fake_pom(cache, "com.hierynomus", "smbj", "0.15.0", ["LGPL-2.1-only", "Apache-2.0"])
        rep = AuditReport()
        scan_gradle(r, cache, rep)
        scan_cmake_and_docs(r, rep)
        scan_cargo(r, rep)
        if rep.errors or rep.cargo_crates_checked != 0:
            failures += 1
            print(f"FAIL  synthetic clean repo: {rep.errors}")

    # Case 2: Cached transitive POM carrying pure LGPL-2.1 fails
    synthetic_checks += 1
    with tempfile.TemporaryDirectory() as tmp:
        r = Path(tmp)
        cache = _write_minimal_fixture_repo(r)
        pdir = cache / "com.hierynomus" / "smbj" / "0.15.0" / "deadbeef"
        pdir.mkdir(parents=True, exist_ok=True)
        (pdir / "smbj-0.15.0.pom").write_text(
            "<project><groupId>com.hierynomus</groupId><artifactId>smbj</artifactId>"
            "<version>0.15.0</version>"
            "<licenses><license><name>Apache-2.0</name></license></licenses>"
            "<dependencies><dependency><groupId>org.bad</groupId>"
            "<artifactId>copyleft-lib</artifactId><version>1.0.0</version></dependency></dependencies>"
            "</project>",
            encoding="utf-8",
        )
        _write_fake_pom(cache, "org.bad", "copyleft-lib", "1.0.0", ["GNU Lesser General Public License v2.1"])
        rep = AuditReport()
        scan_gradle(r, cache, rep)
        if not any("LGPL" in e for e in rep.errors):
            failures += 1
            print(f"FAIL  synthetic transitive LGPL POM was not caught: {rep.errors}")

    # Case 3: Future M2 `native/absx-vfs/Cargo.toml` carrying AGPL-3.0 fails, MIT OR Apache-2.0 passes
    synthetic_checks += 1
    with tempfile.TemporaryDirectory() as tmp:
        r = Path(tmp)
        _write_minimal_fixture_repo(r)
        crate_dir = r / "native" / "absx-vfs"
        crate_dir.mkdir(parents=True)
        (crate_dir / "Cargo.toml").write_text(
            '[package]\nname = "absx-bad"\nversion = "0.1.0"\nedition = "2021"\nlicense = "AGPL-3.0-only"\n',
            encoding="utf-8",
        )
        rep_bad = AuditReport()
        scan_cargo(r, rep_bad)
        if not any("AGPL" in e for e in rep_bad.errors):
            failures += 1
            print(f"FAIL  synthetic AGPL Cargo.toml was not caught: {rep_bad.errors}")

        (crate_dir / "Cargo.toml").write_text(
            '[package]\nname = "absx-good"\nversion = "0.1.0"\nedition = "2021"\nlicense = "MIT OR Apache-2.0"\n',
            encoding="utf-8",
        )
        rep_good = AuditReport()
        scan_cargo(r, rep_good)
        if rep_good.errors or rep_good.cargo_crates_checked != 1:
            failures += 1
            print(f"FAIL  synthetic permissive Cargo.toml failed: {rep_good}")

    # Case 4: CMake FetchContent_Declare without SHA256 or with SSPL fails
    synthetic_checks += 1
    with tempfile.TemporaryDirectory() as tmp:
        r = Path(tmp)
        _write_minimal_fixture_repo(r)
        cpp = r / "source" / "foo"
        cpp.mkdir(parents=True)
        (cpp / "CMakeLists.txt").write_text(
            "# check-license: badlib = SSPL-1.0\n"
            "FetchContent_Declare(\n  badlib\n  URL https://example.com/bad.tar.gz\n)\n",
            encoding="utf-8",
        )
        rep = AuditReport()
        scan_cmake_and_docs(r, rep)
        if not (any("SHA256" in e for e in rep.errors) and any("SSPL" in e for e in rep.errors)):
            failures += 1
            print(f"FAIL  synthetic CMake SSPL/unpinned check failed: {rep.errors}")

    total = len(EXPRESSION_FIXTURES) + 2 + synthetic_checks
    if failures:
        print(f"\nFAIL: {failures} of {total} licence self-test cases failed", file=sys.stderr)
        return 1
    print(
        f"OK: {total} licence self-test cases pass "
        f"({len(EXPRESSION_FIXTURES)} SPDX/Maven expressions, 2 POM multi-licence, {synthetic_checks} synthetic repo gates)"
    )
    return 0


# --------------------------------------------------------------------------------------
# CLI entry point
# --------------------------------------------------------------------------------------

def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    ap.add_argument("--root", type=Path, default=Path("."), help="repository root (default: .)")
    ap.add_argument(
        "--gradle-cache",
        type=Path,
        default=Path.home() / ".gradle" / "caches" / "modules-2" / "files-2.1",
        help="Gradle modules-2 POM cache directory (used when present)",
    )
    ap.add_argument(
        "--self-test",
        action="store_true",
        help="run offline expression & synthetic repository self-tests and exit",
    )
    ap.add_argument(
        "--summary",
        type=Path,
        default=None,
        help="append a Markdown summary table here (e.g. GITHUB_STEP_SUMMARY)",
    )
    args = ap.parse_args(argv)

    if args.self_test:
        return self_test()

    root = args.root.resolve()
    report = AuditReport()
    scan_gradle(root, args.gradle_cache, report)
    scan_cmake_and_docs(root, report)
    scan_cargo(root, report)

    cargo_note = (
        f"{report.cargo_crates_checked} crates"
        if report.cargo_crates_checked
        else "0 crates (no native/**/Cargo.toml present; skipped)"
    )

    if args.summary:
        status = "PASS" if not report.errors else f"FAIL ({len(report.errors)} violation(s))"
        md = [
            "### Licence compliance audit",
            f"- **Verdict**: **{status}**",
            f"- **Gradle catalog roots**: {report.catalog_entries} "
            f"({report.cached_poms_checked} cached direct/transitive POMs verified, "
            f"{report.allowlist_only_checked} uncached roots verified via allowlist)",
            f"- **Native CMake & docs**: {report.cmake_targets_checked} `FetchContent` target(s), "
            f"{report.doc_components_checked} documented component(s)",
            f"- **Rust Cargo**: {cargo_note}",
        ]
        if report.errors:
            md.append("\n#### Violations")
            md.extend(f"- `{err}`" for err in report.errors)
        with args.summary.open("a", encoding="utf-8") as fh:
            fh.write("\n".join(md) + "\n")

    if report.errors:
        print("FAIL: licence compliance gate found violation(s):", file=sys.stderr)
        for err in report.errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(
        f"OK: licence compliance verified — "
        f"{report.catalog_entries} Gradle catalog entries "
        f"({report.cached_poms_checked} cached POMs + {report.allowlist_only_checked} allowlist-only), "
        f"{report.cmake_targets_checked} CMake FetchContent targets, "
        f"{report.doc_components_checked} LICENSES.md components, "
        f"Cargo: {cargo_note}; 0 GPL/LGPL/AGPL/SSPL violations."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
