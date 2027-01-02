#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Automated UI & regression acceptance gate (Issues #17-#27 & UI_DESIGN_SPEC).

Runs in seconds with zero Android SDK dependencies inside the CI hygiene job:

    python3 tools/check-ui-acceptance.py
    python3 tools/check-ui-acceptance.py --self-test

Invariants enforced:
1. No `AsciiTitle(` calls in `src/main/` (bilingual PageTitle only, UI_DESIGN_SPEC §2.3).
2. No Material 3 default purple hex leaks (`6750A4`, `D0BCFF`, `EADDFF`, `625B71`, `CCC2DC`)
   in UI `src/main/` sources (UI_DESIGN_SPEC §2.1).
3. Every `BackHandler(` and `PredictiveBackHandler(` in `src/main/` explicitly specifies
   `enabled =` so predictive back is never hijacked (#25, #26, #27).
4. `FloatingNavBar.kt` uses zero width/size layout animations (`animateDpAsState`,
   `animateContentSize`) to prevent 120Hz layout thrashing (#20).
5. Simplified Chinese (`values-zh-rCN/strings.xml`) maintains 100% key parity with
   every module's English `values/strings.xml` (UI_DESIGN_SPEC §2.3).
6. Regression guards for #17, #18, #22:
   - `SmbSessionPool.shared.onAppForeground()` & `onAppBackground()` wired in `MainActivity.kt`.
   - `android:largeHeap="true"` enabled in `app/src/main/AndroidManifest.xml`.
   - `PageTransition.NONE` declared and `MIN_PAGE_TURN_MS = 0`.
"""

from __future__ import annotations

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

FORBIDDEN_M3_PURPLE_HEX = (
    "6750A4",
    "D0BCFF",
    "EADDFF",
    "625B71",
    "CCC2DC",
)

BACK_HANDLER_CALL = re.compile(r"\b(?:Predictive)?BackHandler\s*\(([^)]*)\)", re.DOTALL)
ASCII_TITLE_CALL = re.compile(r"\bAsciiTitle\s*\(")


def strip_kotlin_comments(src: str) -> str:
    """Remove // and /* */ comments while preserving newlines."""
    src = re.sub(r"/\*.*?\*/", lambda m: "\n" * m.group(0).count("\n"), src, flags=re.DOTALL)
    src = re.sub(r"//[^\n]*", "", src)
    return src


def kt_main_files(root: Path) -> list[Path]:
    files: list[Path] = []
    for p in root.rglob("*.kt"):
        parts = p.relative_to(root).parts
        if "build" in parts:
            continue
        if "src" in parts and "main" in parts:
            files.append(p)
    return sorted(files)


def check_no_ascii_title(root: Path) -> list[str]:
    errors: list[str] = []
    for p in kt_main_files(root):
        rel = p.relative_to(root).as_posix()
        # Allow the deprecated stub declaration itself in core/ui/Ascii.kt
        if rel.endswith("core/ui/src/main/kotlin/com/inkvault/core/ui/AsciiTitle.kt"):
            continue
        clean = strip_kotlin_comments(p.read_text(encoding="utf-8"))
        if ASCII_TITLE_CALL.search(clean):
            errors.append(f"[no-ascii-title] {rel}: calls AsciiTitle(); use PageTitle() instead")
    return errors


def check_no_m3_purple(root: Path) -> list[str]:
    errors: list[str] = []
    pattern = re.compile(r"0x(?:FF)?(" + "|".join(FORBIDDEN_M3_PURPLE_HEX) + r")\b", re.IGNORECASE)
    for p in kt_main_files(root):
        rel = p.relative_to(root).as_posix()
        clean = strip_kotlin_comments(p.read_text(encoding="utf-8"))
        for m in pattern.finditer(clean):
            errors.append(f"[no-m3-purple] {rel}: forbidden M3 purple hex {m.group(0)}")
    return errors


def check_gated_back_handlers(root: Path) -> list[str]:
    errors: list[str] = []
    for p in kt_main_files(root):
        rel = p.relative_to(root).as_posix()
        clean = strip_kotlin_comments(p.read_text(encoding="utf-8"))
        for m in BACK_HANDLER_CALL.finditer(clean):
            args = m.group(1)
            if "enabled" not in args:
                line = clean.count("\n", 0, m.start()) + 1
                errors.append(
                    f"[gated-back-handler] {rel}:{line}: BackHandler/PredictiveBackHandler must "
                    "explicitly set `enabled = ...` so predictive back is not hijacked (#26/#27)"
                )
    return errors


def check_nav_bar_layout_stability(root: Path) -> list[str]:
    errors: list[str] = []
    nav = root / "feature/library/src/main/kotlin/com/inkvault/feature/library/FloatingNavBar.kt"
    if not nav.is_file():
        return [f"[nav-layout-stable] missing {nav.relative_to(root).as_posix()}"]
    clean = strip_kotlin_comments(nav.read_text(encoding="utf-8"))
    for forbidden in ("animateDpAsState", "animateContentSize"):
        if forbidden in clean:
            errors.append(
                f"[nav-layout-stable] FloatingNavBar.kt uses {forbidden}, which causes "
                "bottom-bar layout jitter (#20)"
            )
    return errors


def check_zh_cn_parity(root: Path) -> list[str]:
    errors: list[str] = []
    en_files = sorted(
        list(root.glob("*/src/main/res/values/strings.xml"))
        + list(root.glob("*/*/src/main/res/values/strings.xml"))
    )
    for en_path in en_files:
        zh_path = en_path.parent.parent / "values-zh-rCN" / "strings.xml"
        rel_en = en_path.relative_to(root).as_posix()
        if not zh_path.is_file():
            errors.append(f"[zh-cn-parity] missing {zh_path.relative_to(root).as_posix()} for {rel_en}")
            continue
        en_root = ET.fromstring(en_path.read_text(encoding="utf-8"))
        zh_root = ET.fromstring(zh_path.read_text(encoding="utf-8"))
        en_keys = {
            e.get("name")
            for e in en_root
            if e.tag in ("string", "plurals") and e.get("name") and e.get("translatable") != "false"
        }
        zh_keys = {
            e.get("name")
            for e in zh_root
            if e.tag in ("string", "plurals") and e.get("name")
        }
        missing = sorted(k for k in en_keys - zh_keys if k)
        if missing:
            errors.append(
                f"[zh-cn-parity] {zh_path.relative_to(root).as_posix()} missing {len(missing)} key(s): "
                + ", ".join(missing[:8])
            )
    return errors


def check_regression_invariants(root: Path) -> list[str]:
    errors: list[str] = []

    main_activity = root / "app/src/main/kotlin/com/inkvault/MainActivity.kt"
    if main_activity.is_file():
        src = strip_kotlin_comments(main_activity.read_text(encoding="utf-8"))
        if "onAppForeground()" not in src or "onAppBackground()" not in src:
            errors.append("[smb-lifecycle] MainActivity.kt must wire SmbSessionPool onAppForeground/onAppBackground (#17)")

    manifest = root / "app/src/main/AndroidManifest.xml"
    if manifest.is_file():
        if 'android:largeHeap="true"' not in manifest.read_text(encoding="utf-8"):
            errors.append('[oom-guard] app/src/main/AndroidManifest.xml must declare android:largeHeap="true" (#18)')

    reader_prefs = root / "core/data/src/main/kotlin/com/inkvault/core/data/settings/ReaderPrefs.kt"
    if reader_prefs.is_file():
        src = strip_kotlin_comments(reader_prefs.read_text(encoding="utf-8"))
        if not re.search(r"\bMIN_PAGE_TURN_MS\s*=\s*0\b", src):
            errors.append("[instant-page-turn] ReaderPrefs.kt must keep MIN_PAGE_TURN_MS = 0 (#22)")

    page_transition = root / "core/model/src/main/kotlin/com/inkvault/model/PageTransition.kt"
    if page_transition.is_file():
        src = strip_kotlin_comments(page_transition.read_text(encoding="utf-8"))
        if not re.search(r"\bNONE\b", src):
            errors.append("[instant-page-turn] PageTransition.kt must define NONE (#22)")

    return errors



def check_real_device_qa_invariants(root: Path) -> list[str]:
    """Static regression gates for real-device QA findings (OnePlus PJZ110 audit)."""
    errors: list[str] = []

    # 1. SourceFilterRow must count active sectionBooks (not allBooks) and bound chip width.
    sfr = root / "feature/library/src/main/kotlin/com/inkvault/feature/library/SourceFilterRow.kt"
    if sfr.is_file():
        src = strip_kotlin_comments(sfr.read_text(encoding="utf-8"))
        if "state.sectionBooks" not in src:
            errors.append("[qa-source-counts] SourceFilterRow.kt must bind counts to state.sectionBooks")
        if "widthIn(max =" not in src:
            errors.append("[qa-source-chip-width] SourceFilterRow.kt must constrain chip max width with widthIn(max = ...)")

    # 2. LibrarySourceFilter must guard against raw UUID chip labels.
    lsf = root / "feature/library/src/main/kotlin/com/inkvault/feature/library/LibrarySourceFilter.kt"
    if lsf.is_file():
        src = strip_kotlin_comments(lsf.read_text(encoding="utf-8"))
        if "RAW_UUID_REGEX" not in src:
            errors.append("[qa-no-raw-uuid] LibrarySourceFilter.kt must filter out raw server UUIDs from chip labels")

    # 3. ReaderChrome must register a gated BackHandler and keep SeekBarRow page labels >= 44.dp + clipToBounds().
    rc = root / "feature/reader/src/main/kotlin/com/inkvault/feature/reader/ReaderChrome.kt"
    if rc.is_file():
        src = strip_kotlin_comments(rc.read_text(encoding="utf-8"))
        if "BackHandler(enabled =" not in src:
            errors.append("[qa-reader-back] ReaderChrome.kt must register BackHandler(enabled = ...) for panel/HUD dismissal")
        if "widthIn(min = 44.dp)" not in src or "clipToBounds()" not in src:
            errors.append("[qa-reader-slider-overlap] ReaderChrome.kt SeekBarRow must keep widthIn(min = 44.dp) and clipToBounds()")

    # 4. BookCovers must support remote SMB/FTP covers via RemoteBookOpener.
    bc = root / "feature/reader/src/main/kotlin/com/inkvault/feature/reader/BookCovers.kt"
    if bc.is_file():
        src = strip_kotlin_comments(bc.read_text(encoding="utf-8"))
        if "RemoteBookOpener" not in src or "REMOTE_URI_SCHEME" not in src:
            errors.append("[qa-smb-covers] BookCovers.kt must support REMOTE_URI_SCHEME via RemoteBookOpener")

    # 5. Settings switch descriptions must never repeat their own switch title in en or zh-rCN.
    for lang_file in (
        root / "feature/settings/src/main/res/values/strings.xml",
        root / "feature/settings/src/main/res/values-zh-rCN/strings.xml",
    ):
        if not lang_file.is_file():
            continue
        tree = ET.fromstring(lang_file.read_text(encoding="utf-8"))
        strings = {e.get("name"): (e.text or "").strip() for e in tree if e.tag == "string" and e.get("name")}
        rel = lang_file.relative_to(root).as_posix()
        for key, desc in strings.items():
            if not key.endswith("_desc"):
                continue
            title = strings.get(key[:-5], "")
            if title and desc.startswith(title):
                errors.append(f"[qa-settings-no-repeat] {rel}: {key} repeats its title {title!r}")

    return errors




def check_phase3_issue_invariants(root: Path) -> list[str]:
    """Static regression gates for GitHub issues #29-#45."""
    errors: list[str] = []

    checks = [
        ("feature/reader/src/main/kotlin/com/inkvault/feature/reader/ReaderScreen.kt",
         "SCREEN_ORIENTATION_UNSPECIFIED", "[#29] ReaderScreen must reset orientation to UNSPECIFIED on exit"),
        ("feature/library/src/main/kotlin/com/inkvault/feature/library/LibraryRoute.kt",
         "shouldUseNavigationRailForShortHeight", "[#29] LibraryRoute must use NavigationRail on short landscape viewports"),
        ("feature/reader/src/main/kotlin/com/inkvault/feature/reader/ReaderChrome.kt",
         "readerPanelMaxHeightDp", "[#30] ReaderChrome must cap bottom panel height in landscape"),
        ("feature/library/src/main/kotlin/com/inkvault/feature/library/LibraryRecency.kt",
         "RecencyBucket", "[#33] LibraryRecency must bucket Recent items into Today / This week / Earlier"),
        ("feature/reader/src/main/kotlin/com/inkvault/feature/reader/ReaderOptionsViewModel.kt",
         "availablePageLayouts", "[#34] ReaderChrome must filter PDF-incompatible strip layout"),
        ("feature/remote/src/main/kotlin/com/inkvault/feature/remote/BrowseViewModel.kt",
         "toggleMountCurrent", "[#36] BrowseViewModel must support mounting remote folders as library sources"),
        ("core/model/src/main/kotlin/com/inkvault/model/PageLayout.kt",
         "autoDualInLandscape", "[#37] PageLayout must support landscape auto double-page spread"),
        ("core/model/src/main/kotlin/com/inkvault/model/ReaderLayout.kt",
         "TapZonePreset", "[#38] ReaderLayout must define customizable TapZonePreset"),
        ("feature/reader/src/main/kotlin/com/inkvault/feature/reader/ReaderTopBar.kt",
         "onAddToLibrary", "[#39] ReaderTopBar must expose external book Add to library action"),
        ("feature/settings/src/main/kotlin/com/inkvault/feature/settings/SettingsScreen.kt",
         "SettingsCategory", "[#40] SettingsScreen must implement two-level category IA"),
        ("core/data/src/main/kotlin/com/inkvault/core/data/settings/Preferences.kt",
         "enum class ColorPalette", "[#40] Preferences must separate ColorPalette from NightMode"),
        ("feature/library/src/main/kotlin/com/inkvault/feature/library/LibraryState.kt",
         "ReadStatusFilter", "[#41] LibraryState must support ReadStatusFilter"),
        ("remote/sync/src/main/kotlin/com/inkvault/remote/sync/RemoteServers.kt",
         "WEBDAV", "[#42] RemoteServers must support WEBDAV and OPDS protocols"),
        ("core/scan/src/main/kotlin/com/inkvault/core/scan/ComicInfoParser.kt",
         "ComicInfoMetadata", "[#42] ComicInfoParser must parse ComicInfo.xml metadata"),
        ("feature/reader/src/main/kotlin/com/inkvault/feature/reader/VolumePrefetchPolicy.kt",
         "shouldTriggerNextVolumePrefetch", "[#43] VolumePrefetchPolicy must gate Wi-Fi last-20% prefetch"),
        ("feature/reader/src/main/kotlin/com/inkvault/feature/reader/PdfSearch.kt",
         "searchPdfPages", "[#44] PdfSearch must provide PDF full-text search"),
        ("feature/library/src/main/kotlin/com/inkvault/feature/library/ReadingStatsRow.kt",
         "ReadingAnalyticsDialog", "[#45] ReadingStatsRow must open clickable ReadingAnalyticsDialog"),
        ("remote/sync/src/main/kotlin/com/inkvault/remote/sync/WebDavProgressSync.kt",
         "WebDavProgressSync", "[#45] WebDavProgressSync must provide LWW JSON progress sync"),
    ]

    for rel, needle, msg in checks:
        f = root / rel
        if not f.is_file():
            errors.append(f"{msg} (missing {rel})")
            continue
        if needle not in strip_kotlin_comments(f.read_text(encoding="utf-8")):
            errors.append(msg)

    # Phase 4 (#46-#49) regression gates
    main_act = root / "app/src/main/kotlin/com/inkvault/MainActivity.kt"
    if main_act.is_file():
        src = strip_kotlin_comments(main_act.read_text(encoding="utf-8"))
        if "READER_ROUTE" in src:
            errors.append("[#46] MainActivity.kt must unify all reader launches on OverlaySheet without READER_ROUTE")

    browse_screen = root / "feature/remote/src/main/kotlin/com/inkvault/feature/remote/BrowseScreen.kt"
    if browse_screen.is_file():
        src = strip_kotlin_comments(browse_screen.read_text(encoding="utf-8"))
        if "!paused &&" not in src:
            errors.append("[#46] BrowseScreen.kt must disable BackHandler while paused/covered by OverlaySheet")

    remote_nav = root / "feature/remote/src/main/kotlin/com/inkvault/feature/remote/RemoteNav.kt"
    if remote_nav.is_file():
        src = strip_kotlin_comments(remote_nav.read_text(encoding="utf-8"))
        if "serverFormRoute" not in src or "host={host}" not in src:
            errors.append("[#47] RemoteNav.kt must expose serverFormRoute with host/label prefill arguments")

    form_screen = root / "feature/remote/src/main/kotlin/com/inkvault/feature/remote/ServerFormScreen.kt"
    if form_screen.is_file():
        src = strip_kotlin_comments(form_screen.read_text(encoding="utf-8"))
        if "navigation =" not in src and "navigationIcon =" not in src:
            errors.append("[#48] ServerFormScreen.kt must include top bar navigation back arrow")
        for token, msg in (
            ("FlowRow(", "[#48] ServerFormScreen.kt must use wrapping FlowRow for protocol chips"),
            ("InkDefaults.outlinedTextFieldColors(", "[#48/#53] ServerFormScreen.kt must use shared OLED InkDefaults.outlinedTextFieldColors"),
            ("bottomBar =", "[#48] ServerFormScreen.kt must pin Test/Save actions in Scaffold bottomBar"),
        ):
            if token not in src:
                errors.append(msg)

    pdf_jni = root / "source/pdf/src/main/cpp/pdfium_jni.c"
    if pdf_jni.is_file():
        src = pdf_jni.read_text(encoding="utf-8")
        for token, msg in (
            ("REMOTE_CACHE_MAX_BYTES", "[#49] pdfium_jni.c must bound remote block cache with REMOTE_CACHE_MAX_BYTES LRU cap"),
            ("(256u * 1024u)", "[#49] pdfium_jni.c must align REMOTE_BLOCK_SIZE to 256 KiB SMB buffer"),
            ("nativePrefetchPage", "[#49] pdfium_jni.c must export nativePrefetchPage for background remote PDF warming"),
        ):
            if token not in src:
                errors.append(msg)

    # Phase 5 (#50-#54) regression gates
    lib_models = root / "feature/library/src/main/kotlin/com/inkvault/feature/library/LibraryModels.kt"
    if lib_models.is_file():
        src = strip_kotlin_comments(lib_models.read_text(encoding="utf-8"))
        if "DOCUMENTS" in src:
            errors.append("[#54] LibraryModels.kt must not define HomeSection.DOCUMENTS")

    pinned_strip = root / "feature/library/src/main/kotlin/com/inkvault/feature/library/PinnedFoldersStrip.kt"
    if not pinned_strip.is_file():
        errors.append("[#50/#51] PinnedFoldersStrip.kt must exist for pinned shortcuts and unified Favorites")
    else:
        src = strip_kotlin_comments(pinned_strip.read_text(encoding="utf-8"))
        for token, msg in (
            ("fun PinnedFoldersStrip(", "[#50] PinnedFoldersStrip must render pinned SMB folder shortcuts"),
            ("fun FavoriteTypeFilterRow(", "[#51] FavoriteTypeFilterRow must filter unified Favorites"),
            ("fun FavoriteRemoteFolderRow(", "[#51] FavoriteRemoteFolderRow must render favorited SMB folders"),
        ):
            if token not in src:
                errors.append(msg)

    lib_state = root / "feature/library/src/main/kotlin/com/inkvault/feature/library/LibraryState.kt"
    if lib_state.is_file():
        src = strip_kotlin_comments(lib_state.read_text(encoding="utf-8"))
        for token, msg in (
            ("val showLibraryControls", "[#51] LibraryUiState must expose showLibraryControls to hide empty Favorites toolbar"),
            ("val showFavoriteTypeFilterRow", "[#51] LibraryUiState must expose showFavoriteTypeFilterRow"),
        ):
            if token not in src:
                errors.append(msg)

    if browse_screen.is_file():
        src = strip_kotlin_comments(browse_screen.read_text(encoding="utf-8"))
        if "remote_browse_folder_type" in src:
            errors.append("[#52] BrowseScreen.kt must not render redundant generic Folder subtitle")
        if "BrowseOverflowMenu(" not in src and "BrowseOptionsSheet(" not in src:
            errors.append("[#52] BrowseScreen.kt must consolidate secondary actions into BrowseOptionsSheet")

    theme_kt = root / "core/ui/src/main/kotlin/com/inkvault/core/ui/Theme.kt"
    if theme_kt.is_file():
        src = strip_kotlin_comments(theme_kt.read_text(encoding="utf-8"))
        for token, msg in (
            ("object InkDefaults", "[#53] Theme.kt must define shared InkDefaults component tokens"),
            ("fun cardBorder(", "[#53] InkDefaults must define 1dp hairline cardBorder"),
            ("fun outlinedTextFieldColors(", "[#53] InkDefaults must define shared outlinedTextFieldColors"),
        ):
            if token not in src:
                errors.append(msg)

    return errors


def self_test() -> int:
    # Verify BackHandler detector catches ungated and accepts gated.
    ungated = 'BackHandler(onBack = { close() })'
    gated = 'BackHandler(enabled = open, onBack = { close() })'
    m1 = BACK_HANDLER_CALL.search(ungated)
    m2 = BACK_HANDLER_CALL.search(gated)
    assert m1 is not None and "enabled" not in m1.group(1), "failed to detect ungated BackHandler"
    assert m2 is not None and "enabled" in m2.group(1), "falsely flagged gated BackHandler"
    assert strip_kotlin_comments("// AsciiTitle(\"x\")\nval a = 1").strip() == "val a = 1"
    print("OK: check-ui-acceptance.py self-test passed")
    return 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--root", type=Path, default=Path("."), help="repository root")
    ap.add_argument("--self-test", action="store_true", help="run detector self-tests")
    args = ap.parse_args(argv)

    if args.self_test:
        return self_test()

    root = args.root.resolve()
    errors: list[str] = []
    errors += check_no_ascii_title(root)
    errors += check_no_m3_purple(root)
    errors += check_gated_back_handlers(root)
    errors += check_nav_bar_layout_stability(root)
    errors += check_zh_cn_parity(root)
    errors += check_regression_invariants(root)
    errors += check_real_device_qa_invariants(root)
    errors += check_phase3_issue_invariants(root)

    if errors:
        for err in errors:
            print(f"FAIL  {err}", file=sys.stderr)
        print(f"\n{len(errors)} UI/regression acceptance violation(s) found.", file=sys.stderr)
        return 1

    print("OK: all UI & regression acceptance gates passed (0 violations).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
