#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Isolated real-`smbd` orchestrator and deterministic multi-format corpus stager for local & CI E2E.

    python3 tools/setup-ci-samba.py --self-test
    python3 tools/setup-ci-samba.py --self-test --require-smbd
    python3 tools/setup-ci-samba.py stage   --workdir /tmp/absx-samba --port 14450
    python3 tools/setup-ci-samba.py start   --workdir /tmp/absx-samba --port 14450
    python3 tools/setup-ci-samba.py status  --workdir /tmp/absx-samba
    python3 tools/setup-ci-samba.py restart --workdir /tmp/absx-samba
    python3 tools/setup-ci-samba.py stop    --workdir /tmp/absx-samba

What it stages
--------------
1. An isolated ``smb.conf`` listening on a non-privileged TCP port (default ``14450``) on
   ``127.0.0.1``, with ``pid directory``, ``lock directory``, ``state directory``,
   ``cache directory``, ``private dir``, ``ncalrpc dir`` and ``log file`` all confined to
   ``--workdir`` so unprivileged and root runners alike can launch
   ``smbd -F -S --no-process-group -s <smb.conf>`` without touching ``/etc/samba`` or ``/var``.
2. Three shares matching ``docs/architecture-smb-next.md`` §4.1 L2:
     * ``encrypted`` — SMB 3.1.1 with ``server smb encrypt = required``, authenticated;
     * ``fastlan``   — SMB 2.1 ~ 3.1.1 with ``server smb encrypt = off``, authenticated;
     * ``guest``     — ``guest ok = yes``, anonymous read-only.
3. Byte-for-byte deterministic corpus files inside every share:
     * ``minimal.cbz``                  — standard ZIP CBZ (ComicInfo.xml + 3 PNG pages)
     * ``zip64.cbz``                    — true ZIP64 CBZ (0x0001 extra fields + PK\\x06\\x06 + PK\\x06\\x07)
     * ``sample.pdf``                   — 3-page PDF 1.7 with /Outlines (incl. CJK bookmark) & vector ops
     * ``comic.epub``                   — fixed-layout RTL comic EPUB (SVG-wrapped page images)
     * ``novel_text.epub``              — reflowable prose text EPUB (3 chapters + EPUB3 nav TOC)
     * ``archive.cbt``                  — deterministic USTAR TAR comic archive
     * ``scatter_manga/cover.png``      — companion cover image
     * ``scatter_manga/001.png..003.png`` — loose image folder sequence
     * ``storm_200/book_001.cbz..book_200.cbz`` — 200 distinct mini CBZs for session-reuse E2E
4. ``<workdir>/samba-env.json`` carrying host, port, credentials, share paths, and all 210 file
   SHA-256 digests.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tarfile
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile
import zlib
from pathlib import Path

try:
    import pwd
except ImportError:  # pragma: no cover - non-POSIX fallback
    pwd = None  # type: ignore[assignment]

# --------------------------------------------------------------------------------------
# Determinism constants
# --------------------------------------------------------------------------------------

DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 14450
DEFAULT_PASSWORD = "absx-ci-pass-2026"
DEFAULT_WORKDIR = Path(tempfile.gettempdir()) / "absolutex-ci-samba"

FIXED_MTIME = 978307200              # 2001-01-01T00:00:00Z
ZIP_EPOCH = (2001, 1, 1, 0, 0, 0)
DOS_DATE = ((2001 - 1980) << 9) | (1 << 5) | 1
DOS_TIME = 0
ZLIB_LEVEL = 6
UNIX_MODE = 0o644 << 16
CREATE_SYSTEM_UNIX = 3
STORM_BOOK_COUNT = 200


# --------------------------------------------------------------------------------------
# Pure-stdlib deterministic corpus builders
# --------------------------------------------------------------------------------------

def _png_chunk(tag: bytes, data: bytes) -> bytes:
    crc = zlib.crc32(tag + data) & 0xFFFF_FFFF
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)


def build_png_bytes(seed_index: int, width: int = 96, height: int = 144) -> bytes:
    """Deterministic RGB PNG whose colour bands encode `seed_index`."""
    r = (seed_index * 41 + 19) & 0xFF
    g = (seed_index * 97 + 53) & 0xFF
    b = (seed_index * 151 + 107) & 0xFF
    band_h = max(1, height // 12)
    stride_mod = (seed_index % 7) + 2

    comp = zlib.compressobj(ZLIB_LEVEL)
    idat = bytearray()
    row_normal = bytes((r, g, b)) * width
    row_invert = bytes((255 - r, 255 - g, 255 - b)) * width
    for y in range(height):
        line = row_invert if ((y // band_h) % stride_mod == 0) else row_normal
        idat += comp.compress(b"\x00" + line)
    idat += comp.flush()

    out = bytearray(b"\x89PNG\r\n\x1a\n")
    out += _png_chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
    out += _png_chunk(b"IDAT", bytes(idat))
    out += _png_chunk(b"IEND", b"")
    return bytes(out)


def _zinfo(name: str, compress: int = zipfile.ZIP_DEFLATED) -> zipfile.ZipInfo:
    zi = zipfile.ZipInfo(name, date_time=ZIP_EPOCH)
    zi.compress_type = compress
    zi.create_system = CREATE_SYSTEM_UNIX
    zi.external_attr = UNIX_MODE
    return zi


def _comic_info_xml(title: str, number: int, page_count: int, manga: str = "No") -> bytes:
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<ComicInfo xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">\n'
        f"  <Title>{title}</Title>\n"
        "  <Series>Absolutex Samba E2E</Series>\n"
        f"  <Number>{number}</Number>\n"
        f"  <PageCount>{page_count}</PageCount>\n"
        "  <LanguageISO>en</LanguageISO>\n"
        f"  <Manga>{manga}</Manga>\n"
        "</ComicInfo>\n"
    ).encode("utf-8")


def build_standard_cbz(entries: list[tuple[str, bytes]]) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", allowZip64=False) as zf:
        for name, payload in entries:
            zf.writestr(_zinfo(name, zipfile.ZIP_DEFLATED), payload, compresslevel=ZLIB_LEVEL)
    return buf.getvalue()


def build_true_zip64_cbz(entries: list[tuple[str, bytes]]) -> bytes:
    """Emit a genuine, compact APPNOTE.TXT §4.3.14/§4.5.3 ZIP64 archive.

    Python's `zipfile.ZipFile.close()` omits `PK\\x06\\x06` (ZIP64 EOCD) and `PK\\x06\\x07`
    (ZIP64 EOCD Locator) unless the archive actually exceeds 2 GiB or 65,535 entries. Writing the
    headers directly lets CI test the full ZIP64 EOCD + Locator + `0x0001` 64-bit extra-field
    codepath in ~4 KiB instead of 2.1 GiB.
    """
    out = bytearray()
    cd_records = bytearray()

    for name, raw in entries:
        name_b = name.encode("utf-8")
        crc = zlib.crc32(raw) & 0xFFFF_FFFF
        comp = zlib.compressobj(ZLIB_LEVEL, zlib.DEFLATED, -zlib.MAX_WBITS)
        compressed = comp.compress(raw) + comp.flush()
        local_offset = len(out)

        # Local ZIP64 extra field (0x0001): Original Size (8B) + Compressed Size (8B).
        local_extra = struct.pack("<HHQQ", 0x0001, 16, len(raw), len(compressed))
        out += struct.pack(
            "<4sHHHHHIIIHH",
            b"PK\x03\x04",
            45,                     # version needed: 4.5 (ZIP64)
            0,                      # flags
            zipfile.ZIP_DEFLATED,   # method 8
            DOS_TIME,
            DOS_DATE,
            crc,
            0xFFFF_FFFF,            # compressed size -> deferred to 0x0001 extra
            0xFFFF_FFFF,            # uncompressed size -> deferred to 0x0001 extra
            len(name_b),
            len(local_extra),
        )
        out += name_b
        out += local_extra
        out += compressed

        # Central Directory ZIP64 extra field (0x0001): Orig (8B) + Comp (8B) + Offset (8B).
        cd_extra = struct.pack("<HHQQQ", 0x0001, 24, len(raw), len(compressed), local_offset)
        cd_records += struct.pack(
            "<4sHHHHHHIIIHHHHHII",
            b"PK\x01\x02",
            (CREATE_SYSTEM_UNIX << 8) | 45,
            45,
            0,
            zipfile.ZIP_DEFLATED,
            DOS_TIME,
            DOS_DATE,
            crc,
            0xFFFF_FFFF,
            0xFFFF_FFFF,
            len(name_b),
            len(cd_extra),
            0,                      # comment length
            0,                      # disk number start
            0,                      # internal attrs
            UNIX_MODE,
            0xFFFF_FFFF,            # local header offset -> deferred to 0x0001 extra
        )
        cd_records += name_b
        cd_records += cd_extra

    cd_offset = len(out)
    cd_size = len(cd_records)
    out += cd_records

    zip64_eocd_offset = len(out)
    count = len(entries)
    # ZIP64 End of Central Directory Record (56 bytes total; trailing size = 44).
    out += struct.pack(
        "<4sQHHIIQQQQ",
        b"PK\x06\x06",
        44,
        (CREATE_SYSTEM_UNIX << 8) | 45,
        45,
        0,
        0,
        count,
        count,
        cd_size,
        cd_offset,
    )
    # ZIP64 End of Central Directory Locator (20 bytes).
    out += struct.pack("<4sIQI", b"PK\x06\x07", 0, zip64_eocd_offset, 1)
    # Classic End of Central Directory Record with ZIP64 0xFFFF / 0xFFFFFFFF sentinels (22 bytes).
    out += struct.pack(
        "<4sHHHHIIH",
        b"PK\x05\x06",
        0,
        0,
        0xFFFF,
        0xFFFF,
        0xFFFF_FFFF,
        0xFFFF_FFFF,
        0,
    )
    return bytes(out)


def _pdf_str(text: str) -> bytes:
    try:
        raw = text.encode("ascii")
    except UnicodeEncodeError:
        utf16 = (b"\xfe\xff" + text.encode("utf-16-be")).hex().upper().encode("ascii")
        return b"<" + utf16 + b">"
    escaped = raw.replace(b"\\", b"\\\\").replace(b"(", b"\\(").replace(b")", b"\\)")
    return b"(" + escaped + b")"


def build_pdf_bytes() -> bytes:
    """Deterministic 3-page PDF 1.7 with vector strokes and an /Outlines tree (including CJK)."""
    titles = ["Chapter 1: Opening", "Chapter 2: Vector Grid", "第三章：远端流式校验"]
    page_objs = [4, 6, 8]
    item_objs = [10, 11, 12]
    objs: dict[int, bytes] = {
        1: b"<< /Type /Catalog /Pages 2 0 R /Outlines 3 0 R /PageMode /UseOutlines >>",
        2: b"<< /Type /Pages /Kids [4 0 R 6 0 R 8 0 R] /Count 3 >>",
        3: b"<< /Type /Outlines /First 10 0 R /Last 12 0 R /Count 3 >>",
        13: b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
    }
    for idx, pobj in enumerate(page_objs):
        stream = (
            f"BT /F1 28 Tf 64 710 Td (Absolutex SMB PDF Page {idx + 1}) Tj ET\n"
            f"0.15 0.55 0.85 RG 4 w 64 140 m 548 140 l 548 660 l 64 660 l h S\n"
        ).encode("ascii")
        objs[pobj] = (
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
            f"/Resources << /Font << /F1 13 0 R >> >> /Contents {pobj + 1} 0 R >>"
        ).encode("ascii")
        objs[pobj + 1] = (f"<< /Length {len(stream)} >>\nstream\n".encode("ascii") + stream + b"endstream")

    for idx, (iobj, pobj, title) in enumerate(zip(item_objs, page_objs, titles)):
        parts = [b"<< /Title ", _pdf_str(title), b" /Parent 3 0 R"]
        if idx > 0:
            parts.append(f" /Prev {item_objs[idx - 1]} 0 R".encode("ascii"))
        if idx + 1 < len(item_objs):
            parts.append(f" /Next {item_objs[idx + 1]} 0 R".encode("ascii"))
        parts.append(f" /Dest [{pobj} 0 R /Fit] >>".encode("ascii"))
        objs[iobj] = b"".join(parts)

    out = bytearray(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n")
    offsets: dict[int, int] = {}
    for num in sorted(objs):
        offsets[num] = len(out)
        out += f"{num} 0 obj\n".encode("ascii") + objs[num] + b"\nendobj\n"

    xref_offset = len(out)
    top = max(objs) + 1
    out += f"xref\n0 {top}\n0000000000 65535 f \n".encode("ascii")
    for num in range(1, top):
        out += f"{offsets.get(num, 0):010d} 00000 n \n".encode("ascii")
    fixed_id = b"5A" * 16
    out += (
        b"trailer\n<< /Size %d /Root 1 0 R /ID [<%s> <%s>] >>\nstartxref\n%d\n%%%%EOF\n"
        % (top, fixed_id, fixed_id, xref_offset)
    )
    return bytes(out)


def build_comic_epub_bytes(pages: list[bytes], cover: bytes) -> bytes:
    """Fixed-layout comic EPUB (`EpubBook.Pages` in `:source:epub`)."""
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", allowZip64=False) as zf:
        zf.writestr(_zinfo("mimetype", zipfile.ZIP_STORED), b"application/epub+zip")
        zf.writestr(
            _zinfo("META-INF/container.xml"),
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">'
            '<rootfiles><rootfile full-path="OEBPS/content.opf" '
            'media-type="application/oebps-package+xml"/></rootfiles></container>',
            compresslevel=ZLIB_LEVEL,
        )
        items = ['<item id="cover" href="img/cover.png" media-type="image/png" properties="cover-image"/>']
        refs = []
        for idx in range(1, len(pages) + 1):
            items.append(
                f'<item id="p{idx}" href="text/p{idx}.xhtml" media-type="application/xhtml+xml"/>'
                f'<item id="i{idx}" href="img/p{idx}.png" media-type="image/png"/>'
            )
            refs.append(f'<itemref idref="p{idx}"/>')
        zf.writestr(
            _zinfo("OEBPS/content.opf"),
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">'
            '<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">'
            "<dc:identifier id=\"uid\">urn:uuid:00000000-0000-4000-8000-000000000001</dc:identifier>"
            "<dc:title>Absolutex Comic EPUB</dc:title><dc:language>ja</dc:language></metadata>"
            f'<manifest>{"".join(items)}</manifest>'
            f'<spine page-progression-direction="rtl">{"".join(refs)}</spine></package>',
            compresslevel=ZLIB_LEVEL,
        )
        zf.writestr(_zinfo("OEBPS/img/cover.png"), cover, compresslevel=ZLIB_LEVEL)
        for idx, page_blob in enumerate(pages, 1):
            zf.writestr(
                _zinfo(f"OEBPS/text/p{idx}.xhtml"),
                '<html xmlns="http://www.w3.org/1999/xhtml" '
                'xmlns:xlink="http://www.w3.org/1999/xlink"><body>'
                f'<svg viewBox="0 0 96 144"><image xlink:href="../img/p{idx}.png"/></svg>'
                "</body></html>",
                compresslevel=ZLIB_LEVEL,
            )
            zf.writestr(_zinfo(f"OEBPS/img/p{idx}.png"), page_blob, compresslevel=ZLIB_LEVEL)
    return buf.getvalue()


def build_text_epub_bytes(cover: bytes) -> bytes:
    """Reflowable prose text EPUB (`EpubBook.Reflowable` / `TextEpubBook`).

    Spine XHTML documents intentionally carry prose paragraphs and no `<img>`/`<image>` tags so
    `EpubPackage.parse` classifies the container as `Reflowable` on chapter 1.
    """
    buf = io.BytesIO()
    chapters = [
        ("Chapter 1", "The session pool reuses one authenticated SMB3 connection across reads."),
        ("Chapter 2", "Sparse block caches commit ready bitmaps only after fdatasync completes."),
        ("Chapter 3", "True-black OLED surfaces preserve contrast without real-time blur."),
    ]
    with zipfile.ZipFile(buf, "w", allowZip64=False) as zf:
        zf.writestr(_zinfo("mimetype", zipfile.ZIP_STORED), b"application/epub+zip")
        zf.writestr(
            _zinfo("META-INF/container.xml"),
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">'
            '<rootfiles><rootfile full-path="OEBPS/content.opf" '
            'media-type="application/oebps-package+xml"/></rootfiles></container>',
            compresslevel=ZLIB_LEVEL,
        )
        items = [
            '<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>',
            '<item id="css" href="style/book.css" media-type="text/css"/>',
            '<item id="cover" href="img/cover.png" media-type="image/png" properties="cover-image"/>',
        ]
        refs = []
        nav_links = []
        for idx, (title, _) in enumerate(chapters, 1):
            items.append(f'<item id="ch{idx}" href="text/ch{idx}.xhtml" media-type="application/xhtml+xml"/>')
            refs.append(f'<itemref idref="ch{idx}"/>')
            nav_links.append(f'<li><a href="text/ch{idx}.xhtml">{title}</a></li>')

        zf.writestr(
            _zinfo("OEBPS/content.opf"),
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">'
            '<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">'
            "<dc:identifier id=\"uid\">urn:uuid:00000000-0000-4000-8000-000000000002</dc:identifier>"
            "<dc:title>Absolutex Novel Corpus</dc:title><dc:language>en</dc:language></metadata>"
            f'<manifest>{"".join(items)}</manifest>'
            f'<spine>{"".join(refs)}</spine></package>',
            compresslevel=ZLIB_LEVEL,
        )
        zf.writestr(
            _zinfo("OEBPS/style/book.css"),
            "body { line-height: 1.6; margin: 1em; }\n",
            compresslevel=ZLIB_LEVEL,
        )
        zf.writestr(
            _zinfo("OEBPS/nav.xhtml"),
            '<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">'
            f"<body><nav epub:type=\"toc\"><ol>{''.join(nav_links)}</ol></nav></body></html>",
            compresslevel=ZLIB_LEVEL,
        )
        zf.writestr(_zinfo("OEBPS/img/cover.png"), cover, compresslevel=ZLIB_LEVEL)
        for idx, (title, body) in enumerate(chapters, 1):
            zf.writestr(
                _zinfo(f"OEBPS/text/ch{idx}.xhtml"),
                '<html xmlns="http://www.w3.org/1999/xhtml"><head>'
                f"<title>{title}</title><link rel=\"stylesheet\" href=\"../style/book.css\"/></head>"
                f"<body><h1>{title}</h1><p>{body}</p></body></html>",
                compresslevel=ZLIB_LEVEL,
            )
    return buf.getvalue()


def build_cbt_tar_bytes(pages: list[bytes]) -> bytes:
    """Deterministic USTAR `.cbt` TAR archive with pinned uid/gid/mtime."""
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w", format=tarfile.USTAR_FORMAT) as tf:
        for idx, blob in enumerate(pages, 1):
            info = tarfile.TarInfo(f"page{idx:03d}.png")
            info.size = len(blob)
            info.mtime = FIXED_MTIME
            info.mode = 0o644
            info.uid = 0
            info.gid = 0
            info.uname = ""
            info.gname = ""
            tf.addfile(info, io.BytesIO(blob))
    return buf.getvalue()


def build_corpus_map() -> dict[str, bytes]:
    """Build the entire deterministic E2E corpus in memory (~480 KiB total)."""
    p1 = build_png_bytes(1)
    p2 = build_png_bytes(2)
    p3 = build_png_bytes(3)
    p4 = build_png_bytes(4)
    cover = build_png_bytes(99, width=120, height=180)

    cbz_entries = [
        ("ComicInfo.xml", _comic_info_xml("Minimal CBZ", 1, 3)),
        ("page001.png", p1),
        ("page002.png", p2),
        ("page003.png", p3),
    ]
    zip64_entries = [
        ("ComicInfo.xml", _comic_info_xml("ZIP64 CBZ", 2, 3)),
        ("page001.png", p1),
        ("page002.png", p2),
        ("page003.png", p3),
    ]

    files: dict[str, bytes] = {
        "minimal.cbz": build_standard_cbz(cbz_entries),
        "zip64.cbz": build_true_zip64_cbz(zip64_entries),
        "sample.pdf": build_pdf_bytes(),
        "comic.epub": build_comic_epub_bytes([p1, p2, p3], cover),
        "novel_text.epub": build_text_epub_bytes(cover),
        "archive.cbt": build_cbt_tar_bytes([p1, p2, p3, p4]),
        "scatter_manga/cover.png": cover,
        "scatter_manga/001.png": p1,
        "scatter_manga/002.png": p2,
        "scatter_manga/003.png": p3,
    }

    # 200 distinct mini CBZs so content-hash caches cannot short-circuit 200 separate opens.
    for idx in range(1, STORM_BOOK_COUNT + 1):
        sp1 = build_png_bytes(1000 + idx, width=48, height=72)
        sp2 = build_png_bytes(2000 + idx, width=48, height=72)
        storm_entries = [
            ("ComicInfo.xml", _comic_info_xml(f"Storm Book {idx:03d}", idx, 2)),
            ("page001.png", sp1),
            ("page002.png", sp2),
        ]
        files[f"storm_200/book_{idx:03d}.cbz"] = build_standard_cbz(storm_entries)

    return files


# --------------------------------------------------------------------------------------
# Execution mode & binary discovery (`root` | `uid_wrapper` | `unshare` | `direct`)
# --------------------------------------------------------------------------------------

def find_binary(*names: str) -> str | None:
    extra_dirs = ("/usr/sbin", "/sbin", "/usr/local/sbin", "/usr/local/bin")
    for name in names:
        hit = shutil.which(name)
        if hit:
            return hit
        for d in extra_dirs:
            cand = Path(d) / name
            if cand.is_file() and os.access(cand, os.X_OK):
                return str(cand)
    return None


def _find_shared_lib(soname: str) -> str | None:
    ldconfig = find_binary("ldconfig")
    if ldconfig:
        try:
            proc = subprocess.run([ldconfig, "-p"], capture_output=True, text=True, timeout=3)
            if proc.returncode == 0:
                for line in proc.stdout.splitlines():
                    if soname in line and "=>" in line:
                        cand = line.rsplit("=>", 1)[-1].strip()
                        if Path(cand).is_file():
                            return cand
        except (OSError, subprocess.SubprocessError):
            pass

    search_roots = (
        Path("/usr/lib"),
        Path("/usr/lib64"),
        Path("/lib"),
        Path("/usr/local/lib"),
    )
    for base in search_roots:
        if not base.is_dir():
            continue
        direct = base / soname
        if direct.is_file():
            return str(direct)
        for pattern in (f"*-linux-gnu/{soname}", f"samba/{soname}"):
            hits = sorted(base.glob(pattern))
            if hits:
                return str(hits[0])
    return None


def _can_unshare_root() -> bool:
    unshare = find_binary("unshare")
    if not unshare:
        return False
    try:
        proc = subprocess.run(
            [unshare, "--user", "--map-root-user", "true"],
            capture_output=True,
            timeout=3,
        )
        return proc.returncode == 0
    except (OSError, subprocess.SubprocessError):
        return False


def _current_posix_user() -> str:
    if pwd is not None:
        try:
            return pwd.getpwuid(os.geteuid()).pw_name
        except KeyError:
            pass
    return os.environ.get("USER") or "root"


def detect_execution_strategy(requested_user: str | None) -> tuple[str, str, str]:
    """Return `(mode, smb_user, guest_account)`.

    Modes:
      * `root`        — process already has euid 0.
      * `uid_wrapper` — `libuid_wrapper.so` (+ `libnss_wrapper.so`) preloaded; works on Ubuntu 24.04
                        even when unprivileged user namespaces are restricted by AppArmor.
      * `unshare`     — `unshare --user --map-root-user` maps current euid -> uid 0 (`root`).
      * `direct`      — raw unprivileged invocation (`smbd -F -S --no-process-group -s <smb.conf>`).
    # ponytail: auto-picks among root / uid_wrapper / unshare -r / direct rather than building a
    # container image; switch to a rootless podman/docker service only if distro smbd diverges.
    """
    uid_wrap = _find_shared_lib("libuid_wrapper.so")
    nss_wrap = _find_shared_lib("libnss_wrapper.so")

    if os.geteuid() == 0:
        default_u = os.environ.get("SUDO_USER") or _current_posix_user()
        if pwd is not None and requested_user:
            user = requested_user
        else:
            user = requested_user or default_u
        guest = "nobody"
        if pwd is not None:
            try:
                pwd.getpwnam("nobody")
            except KeyError:
                guest = user
        return "root", user, guest

    if uid_wrap and nss_wrap:
        user = requested_user or "absxtest"
        return "uid_wrapper", user, "nobody"

    if _can_unshare_root() and requested_user in (None, "root"):
        return "unshare", "root", "root"

    cur = _current_posix_user()
    user = requested_user or cur
    return "direct", user, user


def _build_command_env_and_prefix(
    mode: str, workdir: Path, smb_user: str
) -> tuple[list[str], dict[str, str]]:
    env = dict(os.environ)
    if mode == "uid_wrapper":
        uid_wrap = _find_shared_lib("libuid_wrapper.so")
        nss_wrap = _find_shared_lib("libnss_wrapper.so")
        assert uid_wrap and nss_wrap
        passwd_file = workdir / "private" / "nss_passwd"
        group_file = workdir / "private" / "nss_group"
        euid = os.geteuid()
        egid = os.getegid()
        passwd_lines = [
            f"root:x:0:0:root:{workdir}:/bin/false",
            f"{smb_user}:x:{euid or 1000}:{egid or 1000}:absx:{workdir}:/bin/false",
            f"nobody:x:65534:65534:nobody:{workdir}:/bin/false",
        ]
        group_lines = [
            "root:x:0:",
            f"{smb_user}:x:{egid or 1000}:{smb_user}",
            "nobody:x:65534:",
        ]
        passwd_file.write_text("\n".join(passwd_lines) + "\n", encoding="utf-8")
        group_file.write_text("\n".join(group_lines) + "\n", encoding="utf-8")
        existing_preload = env.get("LD_PRELOAD", "")
        preloads = f"{uid_wrap}:{nss_wrap}"
        env["LD_PRELOAD"] = f"{preloads}:{existing_preload}" if existing_preload else preloads
        env["UID_WRAPPER"] = "1"
        env["UID_WRAPPER_ROOT"] = "1"
        env["NSS_WRAPPER_PASSWD"] = str(passwd_file)
        env["NSS_WRAPPER_GROUP"] = str(group_file)
        return [], env

    if mode == "unshare":
        unshare = find_binary("unshare")
        assert unshare
        return [unshare, "--user", "--map-root-user"], env

    return [], env


# --------------------------------------------------------------------------------------
# Staging (`smb.conf`, corpus directories, `samba-env.json`)
# --------------------------------------------------------------------------------------

def render_smb_conf(
    workdir: Path,
    host: str,
    port: int,
    guest_account: str,
) -> str:
    run_dir = workdir / "run"
    lock_dir = workdir / "lock"
    state_dir = workdir / "state"
    cache_dir = workdir / "cache"
    private_dir = workdir / "private"
    ncalrpc_dir = workdir / "ncalrpc"
    log_file = workdir / "log" / "smbd.log"
    shares_dir = workdir / "shares"

    return (
        "[global]\n"
        "   workgroup = WORKGROUP\n"
        "   netbios name = ABSXCI\n"
        "   server string = Absolutex CI Samba\n"
        "   security = user\n"
        f"   passdb backend = tdbsam:{private_dir}/passdb.tdb\n"
        "   map to guest = Bad User\n"
        f"   guest account = {guest_account}\n"
        f"   smb ports = {port}\n"
        f"   interfaces = {host}\n"
        "   bind interfaces only = yes\n"
        "   disable netbios = yes\n"
        "   multicast dns register = no\n"
        "   server min protocol = SMB2_10\n"
        "   server max protocol = SMB3_11\n"
        "   server smb encrypt = default\n"
        "   load printers = no\n"
        "   printing = bsd\n"
        "   printcap name = /dev/null\n"
        "   disable spoolss = yes\n"
        "   usershare max shares = 0\n"
        f"   pid directory = {run_dir}\n"
        f"   lock directory = {lock_dir}\n"
        f"   state directory = {state_dir}\n"
        f"   cache directory = {cache_dir}\n"
        f"   private dir = {private_dir}\n"
        f"   ncalrpc dir = {ncalrpc_dir}\n"
        f"   log file = {log_file}\n"
        "   max log size = 10240\n"
        "   log level = 1 auth_audit:3\n"
        "\n"
        "[encrypted]\n"
        f"   path = {shares_dir / 'encrypted'}\n"
        "   browseable = yes\n"
        "   read only = yes\n"
        "   guest ok = no\n"
        "   server smb encrypt = required\n"
        "\n"
        "[fastlan]\n"
        f"   path = {shares_dir / 'fastlan'}\n"
        "   browseable = yes\n"
        "   read only = yes\n"
        "   guest ok = no\n"
        "   server smb encrypt = off\n"
        "\n"
        "[guest]\n"
        f"   path = {shares_dir / 'guest'}\n"
        "   browseable = yes\n"
        "   read only = yes\n"
        "   guest ok = yes\n"
        "   server smb encrypt = off\n"
    )


def stage_environment(
    workdir: Path,
    host: str = DEFAULT_HOST,
    port: int = DEFAULT_PORT,
    requested_user: str | None = None,
    password: str = DEFAULT_PASSWORD,
) -> dict:
    workdir = workdir.resolve()
    for sub in ("run", "lock", "state", "cache", "ncalrpc", "log"):
        d = workdir / sub
        d.mkdir(parents=True, exist_ok=True)
        d.chmod(0o755)
    priv = workdir / "private"
    priv.mkdir(parents=True, exist_ok=True)
    priv.chmod(0o700)  # Samba rejects private/msg.sock directories looser than 0700.

    share_names = ("encrypted", "fastlan", "guest")
    for sname in share_names:
        sdir = workdir / "shares" / sname
        sdir.mkdir(parents=True, exist_ok=True)
        sdir.chmod(0o755)

    mode, smb_user, guest_account = detect_execution_strategy(requested_user)
    smb_conf_path = workdir / "smb.conf"
    smb_conf_path.write_text(
        render_smb_conf(workdir, host, port, guest_account),
        encoding="utf-8",
    )

    corpus = build_corpus_map()
    digests: dict[str, str] = {}
    for rel_path, blob in sorted(corpus.items()):
        digests[rel_path] = hashlib.sha256(blob).hexdigest()
        for sname in share_names:
            dst = workdir / "shares" / sname / rel_path
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_bytes(blob)
            os.utime(dst, (FIXED_MTIME, FIXED_MTIME))

    env_manifest = {
        "schema_version": 1,
        "host": host,
        "port": port,
        "user": smb_user,
        "password": password,
        "guest_user": "guest",
        "execution_mode": mode,
        "workdir": str(workdir),
        "smb_conf": str(smb_conf_path),
        "pid_file": str(workdir / "run" / "smbd.pid"),
        "orchestrator_pid_file": str(workdir / "run" / "orchestrator.pid"),
        "log_file": str(workdir / "log" / "smbd.log"),
        "shares": {
            "encrypted": {
                "name": "encrypted",
                "path": str(workdir / "shares" / "encrypted"),
                "smb_url": f"smb://{host}:{port}/encrypted",
                "min_protocol": "SMB3_11",
                "max_protocol": "SMB3_11",
                "smb_encrypt": "required",
                "guest_ok": False,
            },
            "fastlan": {
                "name": "fastlan",
                "path": str(workdir / "shares" / "fastlan"),
                "smb_url": f"smb://{host}:{port}/fastlan",
                "min_protocol": "SMB2_10",
                "max_protocol": "SMB3_11",
                "smb_encrypt": "off",
                "guest_ok": False,
            },
            "guest": {
                "name": "guest",
                "path": str(workdir / "shares" / "guest"),
                "smb_url": f"smb://{host}:{port}/guest",
                "min_protocol": "SMB2_10",
                "max_protocol": "SMB3_11",
                "smb_encrypt": "off",
                "guest_ok": True,
            },
        },
        "sha256": digests,
        "corpus": {
            "storm_count": STORM_BOOK_COUNT,
            "total_files_per_share": len(digests),
            "files": digests,
        },
    }
    env_path = workdir / "samba-env.json"
    env_path.write_text(json.dumps(env_manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return env_manifest


# --------------------------------------------------------------------------------------
# SMB2 wire probe & process lifecycle (`start` / `stop` / `restart` / `status`)
# --------------------------------------------------------------------------------------

def build_smb2_negotiate_packet() -> bytes:
    """Build a minimal MS-SMB2 §2.2.3 NEGOTIATE packet offering 2.1, 3.0, 3.0.2 and 3.1.1."""
    smb2_hdr = struct.pack(
        "<4sHHIHHIIQIIQ16s",
        b"\xfeSMB",
        64,             # StructureSize
        0,              # CreditCharge
        0,              # Status
        0x0000,         # SMB2_NEGOTIATE
        1,              # CreditRequest
        0,              # Flags
        0,              # NextCommand
        0,              # MessageId
        0,              # Reserved
        0,              # TreeId
        0,              # SessionId
        b"\x00" * 16,   # Signature
    )
    dialects = struct.pack("<4H", 0x0210, 0x0300, 0x0302, 0x0311)
    # 64 (header) + 36 (fixed negotiate) + 8 (4 dialects) = 108 -> pad 4B -> context offset 112.
    neg_fixed = struct.pack(
        "<HHHHI16sIHH",
        36,                 # StructureSize
        4,                  # DialectCount
        0x0001,             # SecurityMode: signing enabled
        0,                  # Reserved
        0x0000_0040,        # Capabilities: SMB2_GLOBAL_CAP_ENCRYPTION
        b"\xab\x58" * 8,    # Deterministic ClientGuid
        112,                # NegotiateContextOffset
        1,                  # NegotiateContextCount
        0,                  # Reserved2
    )
    pad = b"\x00" * 4
    salt = b"S" * 32
    preauth_data = struct.pack("<HHH", 1, len(salt), 0x0001) + salt  # SHA-512 (0x0001)
    preauth_ctx = struct.pack("<HHI", 0x0001, len(preauth_data), 0) + preauth_data
    payload = smb2_hdr + neg_fixed + dialects + pad + preauth_ctx
    return struct.pack(">I", len(payload)) + payload


def probe_smb2_port(host: str, port: int, timeout: float = 1.0) -> tuple[bool, int]:
    """Connect to `host:port`, exchange SMB2 NEGOTIATE, and return `(ok, dialect_revision)`."""
    pkt = build_smb2_negotiate_packet()
    try:
        with socket.create_connection((host, port), timeout=timeout) as sock:
            sock.settimeout(timeout)
            sock.sendall(pkt)
            nb_hdr = _recv_exact(sock, 4)
            if len(nb_hdr) < 4:
                return False, 0
            length = struct.unpack(">I", nb_hdr)[0] & 0x00FF_FFFF
            if length < 68 or length > 65536:
                return False, 0
            body = _recv_exact(sock, length)
            if len(body) < 70 or body[:4] != b"\xfeSMB":
                return False, 0
            status = struct.unpack_from("<I", body, 8)[0]
            command = struct.unpack_from("<H", body, 12)[0]
            if status != 0 or command != 0:
                return False, 0
            dialect = struct.unpack_from("<H", body, 64 + 4)[0]
            return True, dialect
    except OSError:
        return False, 0


def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            break
        buf += chunk
    return bytes(buf)


def _pid_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True


def _read_pids(workdir: Path) -> list[int]:
    pids: list[int] = []
    for name in ("orchestrator.pid", "smbd.pid"):
        p = workdir / "run" / name
        if p.is_file():
            try:
                val = int(p.read_text(encoding="utf-8").strip())
                if val > 0 and val not in pids:
                    pids.append(val)
            except ValueError:
                pass
    return pids


def _provision_smb_user(
    smb_conf: Path,
    user: str,
    password: str,
    prefix: list[str],
    env: dict[str, str],
) -> None:
    smbpasswd = find_binary("smbpasswd")
    pdbedit = find_binary("pdbedit")
    stdin_payload = f"{password}\n{password}\n"

    if smbpasswd:
        cmd = [*prefix, smbpasswd, "-L", "-c", str(smb_conf), "-a", "-s", user]
    elif pdbedit:
        cmd = [*prefix, pdbedit, "-s", str(smb_conf), "-a", "-u", user, "-t"]
    else:
        raise RuntimeError("neither `smbpasswd` nor `pdbedit` is installed alongside `smbd`")

    proc = subprocess.run(
        cmd,
        input=stdin_payload,
        text=True,
        capture_output=True,
        env=env,
        timeout=15,
    )
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout).strip()
        raise RuntimeError(f"failed to provision Samba user {user!r} (exit {proc.returncode}): {detail}")


def start_samba(
    workdir: Path,
    host: str = DEFAULT_HOST,
    port: int = DEFAULT_PORT,
    requested_user: str | None = None,
    password: str = DEFAULT_PASSWORD,
) -> dict:
    smbd = find_binary("smbd")
    if not smbd:
        raise FileNotFoundError(
            "`smbd` binary not found on PATH or /usr/sbin (install `samba` package on Linux)"
        )

    workdir = workdir.resolve()
    env_file = workdir / "samba-env.json"
    if not env_file.is_file() or not (workdir / "smb.conf").is_file():
        manifest = stage_environment(workdir, host, port, requested_user, password)
    else:
        manifest = json.loads(env_file.read_text(encoding="utf-8"))
        if manifest.get("port") != port or manifest.get("host") != host:
            manifest = stage_environment(workdir, host, port, requested_user, password)

    for pid in _read_pids(workdir):
        if _pid_alive(pid):
            ok, dialect = probe_smb2_port(manifest["host"], manifest["port"])
            if ok:
                manifest["running_pid"] = pid
                manifest["negotiated_dialect"] = f"0x{dialect:04x}"
                return manifest

    mode = manifest["execution_mode"]
    smb_user = manifest["user"]
    smb_conf = Path(manifest["smb_conf"])
    prefix, env = _build_command_env_and_prefix(mode, workdir, smb_user)

    testparm = find_binary("testparm")
    if testparm:
        tp = subprocess.run(
            [*prefix, testparm, "-s", str(smb_conf)],
            capture_output=True,
            text=True,
            env=env,
            timeout=10,
        )
        if tp.returncode != 0:
            raise RuntimeError(f"`testparm` rejected {smb_conf}: {tp.stderr.strip()}")

    _provision_smb_user(smb_conf, smb_user, manifest["password"], prefix, env)

    stdio_log_path = workdir / "log" / "smbd-stdio.log"
    cmd = [*prefix, smbd, "-F", "--debug-stdout", "--no-process-group", "-s", str(smb_conf)]
    with stdio_log_path.open("ab") as log_fh:
        proc = subprocess.Popen(
            cmd,
            stdin=subprocess.DEVNULL,
            stdout=log_fh,
            stderr=subprocess.STDOUT,
            env=env,
            start_new_session=True,
        )

    orch_pid_path = workdir / "run" / "orchestrator.pid"
    orch_pid_path.write_text(f"{proc.pid}\n", encoding="utf-8")

    deadline = time.monotonic() + 10.0
    while time.monotonic() < deadline:
        rc = proc.poll()
        if rc is not None:
            tail = stdio_log_path.read_text(encoding="utf-8", errors="replace")[-1200:]
            raise RuntimeError(f"`smbd` exited prematurely with code {rc}:\n{tail}")
        ok, dialect = probe_smb2_port(manifest["host"], manifest["port"], timeout=0.5)
        if ok:
            manifest["running_pid"] = proc.pid
            manifest["negotiated_dialect"] = f"0x{dialect:04x}"
            return manifest
        time.sleep(0.1)

    stop_samba(workdir)
    tail = stdio_log_path.read_text(encoding="utf-8", errors="replace")[-1200:]
    raise RuntimeError(
        f"`smbd` did not answer SMB2 NEGOTIATE on {manifest['host']}:{manifest['port']} within 10s:\n{tail}"
    )


def stop_samba(workdir: Path) -> bool:
    workdir = workdir.resolve()
    pids = _read_pids(workdir)
    stopped_any = False

    for sig, wait_secs in ((signal.SIGTERM, 4.0), (signal.SIGKILL, 1.5)):
        alive = [p for p in pids if _pid_alive(p)]
        if not alive:
            break
        for pid in alive:
            stopped_any = True
            # Send to the process group started with `start_new_session=True` first, then the PID.
            try:
                os.killpg(pid, sig)
            except (ProcessLookupError, PermissionError, OSError):
                try:
                    os.kill(pid, sig)
                except (ProcessLookupError, PermissionError):
                    pass
        end = time.monotonic() + wait_secs
        while time.monotonic() < end:
            if not any(_pid_alive(p) for p in alive):
                break
            time.sleep(0.05)

    for name in ("orchestrator.pid", "smbd.pid"):
        (workdir / "run" / name).unlink(missing_ok=True)
    return stopped_any


def status_samba(workdir: Path) -> tuple[bool, dict]:
    workdir = workdir.resolve()
    env_file = workdir / "samba-env.json"
    if not env_file.is_file():
        return False, {"staged": False, "running": False, "workdir": str(workdir)}
    manifest = json.loads(env_file.read_text(encoding="utf-8"))
    pids = [p for p in _read_pids(workdir) if _pid_alive(p)]
    smb_ok, dialect = probe_smb2_port(manifest["host"], manifest["port"], timeout=0.5)
    running = bool(pids) and smb_ok
    return running, {
        "staged": True,
        "running": running,
        "pids": pids,
        "host": manifest["host"],
        "port": manifest["port"],
        "user": manifest["user"],
        "execution_mode": manifest.get("execution_mode", "unknown"),
        "negotiated_dialect": f"0x{dialect:04x}" if smb_ok else None,
        "samba_env": str(env_file),
    }


# --------------------------------------------------------------------------------------
# Self-test (config, binary headers, ZIP64 tail structures, SHA-256 determinism, optional live smbd)
# --------------------------------------------------------------------------------------

def _pick_free_port(host: str = DEFAULT_HOST) -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind((host, 0))
        return int(s.getsockname()[1])


def _verify_png(blob: bytes, label: str) -> None:
    if not blob.startswith(b"\x89PNG\r\n\x1a\n"):
        raise AssertionError(f"{label}: missing PNG signature")
    if not blob.endswith(_png_chunk(b"IEND", b"")):
        raise AssertionError(f"{label}: missing PNG IEND trailer")


def _verify_staged_corpus(workdir: Path, manifest: dict) -> None:
    # 1. Verify smb.conf isolation directives & 3 shares
    conf_text = (workdir / "smb.conf").read_text(encoding="utf-8")
    required_conf_snippets = (
        f"smb ports = {manifest['port']}",
        f"pid directory = {workdir / 'run'}",
        f"lock directory = {workdir / 'lock'}",
        f"state directory = {workdir / 'state'}",
        f"cache directory = {workdir / 'cache'}",
        f"private dir = {workdir / 'private'}",
        f"ncalrpc dir = {workdir / 'ncalrpc'}",
        f"log file = {workdir / 'log' / 'smbd.log'}",
        "[encrypted]",
        "server smb encrypt = required",
        "[fastlan]",
        "server smb encrypt = off",
        "[guest]",
        "guest ok = yes",
    )
    for snippet in required_conf_snippets:
        if snippet not in conf_text:
            raise AssertionError(f"smb.conf missing required directive: {snippet!r}")

    if (workdir / "private").stat().st_mode & 0o777 != 0o700:
        raise AssertionError("private dir must have 0700 permissions for smbd")

    # 2. Verify all 210 files exist across all 3 shares with matching SHA-256 and fixed mtime
    expected_count = 6 + 4 + STORM_BOOK_COUNT
    sha_map: dict[str, str] = manifest["sha256"]
    if len(sha_map) != expected_count:
        raise AssertionError(f"expected {expected_count} corpus files, got {len(sha_map)}")

    for sname, sinfo in manifest["shares"].items():
        sroot = Path(sinfo["path"])
        for rel, want_sha in sha_map.items():
            fpath = sroot / rel
            if not fpath.is_file():
                raise AssertionError(f"share {sname} missing {rel}")
            got_sha = hashlib.sha256(fpath.read_bytes()).hexdigest()
            if got_sha != want_sha:
                raise AssertionError(f"share {sname}/{rel} sha256 mismatch")
            if int(fpath.stat().st_mtime) != FIXED_MTIME:
                raise AssertionError(f"share {sname}/{rel} mtime not pinned to {FIXED_MTIME}")

    base = Path(manifest["shares"]["encrypted"]["path"])

    # 3. minimal.cbz
    with zipfile.ZipFile(base / "minimal.cbz", "r") as zf:
        if zf.testzip() is not None:
            raise AssertionError("minimal.cbz failed CRC check")
        if "ComicInfo.xml" not in zf.namelist() or len(zf.namelist()) != 4:
            raise AssertionError(f"minimal.cbz unexpected entries: {zf.namelist()}")
        _verify_png(zf.read("page001.png"), "minimal.cbz/page001.png")

    # 4. zip64.cbz — assert real PK\x06\x06, PK\x06\x07, 0x0001 extra fields, AND zipfile readability
    z64_raw = (base / "zip64.cbz").read_bytes()
    if z64_raw[-22:-18] != b"PK\x05\x06":
        raise AssertionError("zip64.cbz missing trailing EOCD signature")
    if z64_raw[-42:-38] != b"PK\x06\x07":
        raise AssertionError("zip64.cbz missing ZIP64 EOCD Locator (PK\\x06\\x07)")
    _, _, z64_eocd_off, total_disks = struct.unpack("<4sIQI", z64_raw[-42:-22])
    if total_disks != 1 or z64_raw[z64_eocd_off : z64_eocd_off + 4] != b"PK\x06\x06":
        raise AssertionError("zip64.cbz Locator does not point to valid PK\\x06\\x06 record")
    with zipfile.ZipFile(base / "zip64.cbz", "r") as zf:
        if zf.testzip() is not None:
            raise AssertionError("zip64.cbz failed stdlib zipfile CRC check")
        if len(zf.namelist()) != 4:
            raise AssertionError(f"zip64.cbz unexpected entries: {zf.namelist()}")
        for zi in zf.infolist():
            if b"\x01\x00" not in zi.extra:
                raise AssertionError(f"zip64.cbz entry {zi.filename} missing 0x0001 ZIP64 extra")
        _verify_png(zf.read("page003.png"), "zip64.cbz/page003.png")

    # 5. sample.pdf
    pdf_raw = (base / "sample.pdf").read_bytes()
    if not pdf_raw.startswith(b"%PDF-1.7\n") or not pdf_raw.endswith(b"%%EOF\n"):
        raise AssertionError("sample.pdf invalid PDF header/EOF")
    if b"/Outlines" not in pdf_raw or b"xref\n" not in pdf_raw or b"startxref\n" not in pdf_raw:
        raise AssertionError("sample.pdf missing /Outlines or xref table")

    # 6. comic.epub vs novel_text.epub
    for epub_name, expect_images_in_spine in (("comic.epub", True), ("novel_text.epub", False)):
        ep_raw = (base / epub_name).read_bytes()
        # OCF §3.3: first entry MUST be uncompressed `mimetype` at offset 30..58.
        if ep_raw[:4] != b"PK\x03\x04" or ep_raw[30:58] != b"mimetypeapplication/epub+zip":
            raise AssertionError(f"{epub_name}: invalid OCF uncompressed mimetype header")
        with zipfile.ZipFile(base / epub_name, "r") as zf:
            if zf.testzip() is not None:
                raise AssertionError(f"{epub_name}: failed zipfile CRC check")
            cxml = ET.fromstring(zf.read("META-INF/container.xml"))
            rootfiles = [e.attrib.get("full-path", "") for e in cxml.iter() if e.tag.endswith("rootfile")]
            if rootfiles != ["OEBPS/content.opf"]:
                raise AssertionError(f"{epub_name}: unexpected rootfile {rootfiles}")
            opf = ET.fromstring(zf.read("OEBPS/content.opf"))
            manifest_map = {
                e.attrib["id"]: e.attrib["href"]
                for e in opf.iter()
                if e.tag.endswith("item") and "id" in e.attrib and "href" in e.attrib
            }
            spine_ids = [
                e.attrib["idref"]
                for e in opf.iter()
                if e.tag.endswith("itemref") and "idref" in e.attrib
            ]
            if len(spine_ids) != 3:
                raise AssertionError(f"{epub_name}: expected 3 spine items, got {spine_ids}")
            for sid in spine_ids:
                doc = ET.fromstring(zf.read("OEBPS/" + manifest_map[sid]))
                has_img = any(
                    el.tag.endswith("image") or el.tag.endswith("img") for el in doc.iter()
                )
                if has_img != expect_images_in_spine:
                    raise AssertionError(
                        f"{epub_name}: spine item {sid} has_img={has_img}, expected {expect_images_in_spine}"
                    )

    # 7. archive.cbt (USTAR magic at byte 257)
    cbt_raw = (base / "archive.cbt").read_bytes()
    if cbt_raw[257:262] != b"ustar":
        raise AssertionError("archive.cbt missing USTAR magic at byte offset 257")
    with tarfile.open(base / "archive.cbt", "r:") as tf:
        names = tf.getnames()
        if names != ["page001.png", "page002.png", "page003.png", "page004.png"]:
            raise AssertionError(f"archive.cbt unexpected members: {names}")

    # 8. scatter_manga/
    for fname in ("cover.png", "001.png", "002.png", "003.png"):
        _verify_png((base / "scatter_manga" / fname).read_bytes(), f"scatter_manga/{fname}")

    # 9. storm_200/ uniqueness & ZIP validity
    storm_hashes = {sha_map[f"storm_200/book_{i:03d}.cbz"] for i in range(1, STORM_BOOK_COUNT + 1)}
    if len(storm_hashes) != STORM_BOOK_COUNT:
        raise AssertionError("storm_200 CBZ files must have 200 distinct SHA-256 digests")
    with zipfile.ZipFile(base / "storm_200" / "book_001.cbz", "r") as zf:
        if zf.testzip() is not None:
            raise AssertionError("storm_200/book_001.cbz failed CRC check")

    # 10. SMB2 Negotiate wire packet self-check
    neg_pkt = build_smb2_negotiate_packet()
    nb_len = struct.unpack(">I", neg_pkt[:4])[0]
    if nb_len != len(neg_pkt) - 4 or neg_pkt[4:8] != b"\xfeSMB":
        raise AssertionError("SMB2 Negotiate probe packet framing invalid")


def run_self_test(require_smbd: bool = False) -> int:
    with tempfile.TemporaryDirectory(prefix="absx-samba-test1-") as d1, tempfile.TemporaryDirectory(
        prefix="absx-samba-test2-"
    ) as d2:
        port = _pick_free_port()
        m1 = stage_environment(Path(d1), port=port)
        m2 = stage_environment(Path(d2), port=port)

        _verify_staged_corpus(Path(d1), m1)
        if m1["sha256"] != m2["sha256"]:
            print("FAIL: staged corpus SHA-256 digests are not deterministic across runs", file=sys.stderr)
            return 1

        smbd = find_binary("smbd")
        if not smbd:
            if require_smbd:
                print(
                    "FAIL: --require-smbd set, but `smbd` binary is not installed on this machine",
                    file=sys.stderr,
                )
                return 2
            print("smbd binary not installed; config & corpus staging verified")
            return 0

        # Live smbd lifecycle test: start -> status/SMB2-negotiate -> restart -> stop
        try:
            started = start_samba(Path(d1), port=port)
            running, st = status_samba(Path(d1))
            if not running:
                print(f"FAIL: smbd started but status reported not running: {st}", file=sys.stderr)
                return 1
            stop_samba(Path(d1))
            started = start_samba(Path(d1), port=port)
            running_after, st_after = status_samba(Path(d1))
            if not running_after:
                print(f"FAIL: smbd restart failed status probe: {st_after}", file=sys.stderr)
                return 1
            print(
                f"OK: live smbd ({smbd}, mode={started['execution_mode']}, "
                f"dialect={started.get('negotiated_dialect')}) & {len(m1['sha256'])}-file corpus verified"
            )
        finally:
            stop_samba(Path(d1))

    return 0


# --------------------------------------------------------------------------------------
# CLI entry point
# --------------------------------------------------------------------------------------

def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    ap.add_argument(
        "action",
        nargs="?",
        choices=("stage", "start", "stop", "restart", "status"),
        help="lifecycle subcommand (omit when using --self-test)",
    )
    ap.add_argument(
        "--workdir",
        type=Path,
        default=DEFAULT_WORKDIR,
        help=f"isolated runtime & share directory (default: {DEFAULT_WORKDIR})",
    )
    ap.add_argument("--host", default=DEFAULT_HOST, help=f"bind address (default: {DEFAULT_HOST})")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"SMB TCP port (default: {DEFAULT_PORT})")
    ap.add_argument("--user", default=None, help="SMB username (auto-selected for root/non-root if omitted)")
    ap.add_argument("--password", default=DEFAULT_PASSWORD, help="SMB password for authenticated shares")
    ap.add_argument("--self-test", action="store_true", help="verify staging, formats, determinism, and smbd if installed")
    ap.add_argument("--require-smbd", action="store_true", help="fail --self-test or status if smbd binary is missing")
    args = ap.parse_args(argv)

    if args.self_test:
        return run_self_test(require_smbd=args.require_smbd)

    if not args.action:
        ap.error("specify a subcommand (`stage`, `start`, `stop`, `restart`, `status`) or `--self-test`")

    try:
        if args.action == "stage":
            if args.require_smbd and not find_binary("smbd"):
                print("FAIL: --require-smbd specified, but `smbd` is not installed", file=sys.stderr)
                return 2
            manifest = stage_environment(args.workdir, args.host, args.port, args.user, args.password)
            print(
                f"OK: staged Samba environment at {manifest['workdir']} "
                f"(port={manifest['port']}, user={manifest['user']}, "
                f"files_per_share={len(manifest['sha256'])}, env={manifest['workdir']}/samba-env.json)"
            )
            return 0

        if args.action == "start":
            manifest = start_samba(args.workdir, args.host, args.port, args.user, args.password)
            print(
                f"OK: smbd listening on {manifest['host']}:{manifest['port']} "
                f"(pid={manifest.get('running_pid')}, mode={manifest['execution_mode']}, "
                f"dialect={manifest.get('negotiated_dialect')}, env={manifest['workdir']}/samba-env.json)"
            )
            return 0

        if args.action == "stop":
            stopped = stop_samba(args.workdir)
            print(f"OK: smbd {'stopped' if stopped else 'already stopped'} ({args.workdir.resolve()})")
            return 0

        if args.action == "restart":
            stop_samba(args.workdir)
            manifest = start_samba(args.workdir, args.host, args.port, args.user, args.password)
            print(
                f"OK: smbd restarted on {manifest['host']}:{manifest['port']} "
                f"(pid={manifest.get('running_pid')}, dialect={manifest.get('negotiated_dialect')})"
            )
            return 0

        if args.action == "status":
            if args.require_smbd and not find_binary("smbd"):
                print("FAIL: `smbd` binary not installed", file=sys.stderr)
                return 2
            running, info = status_samba(args.workdir)
            print(json.dumps(info, indent=2, sort_keys=True))
            return 0 if running else 1

    except (FileNotFoundError, RuntimeError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
