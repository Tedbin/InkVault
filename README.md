# InkVault

[![CI](https://github.com/Tedbin/InkVault/actions/workflows/ci.yml/badge.svg)](https://github.com/Tedbin/InkVault/actions/workflows/ci.yml)
[![Nightly](https://github.com/Tedbin/InkVault/actions/workflows/nightly.yml/badge.svg)](https://github.com/Tedbin/InkVault/releases/tag/nightly)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)

**InkVault** (`com.inkvault`) is a high-performance, true-black **Ink Editorial OLED** reader for comics, manga, PDFs, and EPUBs on Android 13+ (`arm64-v8a`), engineered for zero-compromise LAN SMB/NAS streaming and multi-agent development.

## Highlights

- **High-Throughput SMB2/3 & LAN Discovery**: Shared `SmbSessionPool` (connection & LRU-16 handle reuse, foreground keepalive, auth-failure latch), Android Conscrypt hardware `AES-128-GCM` encryption by default, Guest/legacy router compatibility mode, and on-demand mDNS / WS-Discovery / `/24` LAN discovery.
- **Crash-Safe VFS & Full Format Support**: Pure-Rust stdlib `absx-cache` (`fdatasync` + CRC32C `.bits` sparse block cache) & `absx-container` (ZIP64 / ZipCrypto), `libarchive` callback streaming with first-image early-exit and persisted offset checkpoints (CBZ / CBR / CB7 / CBT), comic & reflowable EPUB routing, and remote image-folder comics.
- **Preemptible Vector PDF**: Out-of-lock PDFium `FPDFAvail_*` byte staging + `IFSDK_PAUSE` preemptible progressive rendering + crisp deep-zoom vector tiling up to `16×`.
- **Unified Hybrid Bookshelf & Offline**: Room v10 unified local + SMB shelf with strict SMB Scan Safety (sleeping NAS never wipes favourites), zero-duplicate L2 sparse offline promotion, and seamless `bookId` continuity.
- **Ink Editorial OLED v2**: `#000000` true-black canvas, `1dp` hairlines, tabular numerals (`tnum`), `>= 48dp` verified touch targets, and headless Roborazzi visual regression gates.

## Multi-Agent GitHub Collaboration

See [AGENTS.md](AGENTS.md), [docs/architecture-smb-next.md](docs/architecture-smb-next.md), and [docs/implementation-plan-smb-next.md](docs/implementation-plan-smb-next.md) for the multi-agent lane workflow, stage checkpoints (`ckpt/*`), and deterministic verification gates (`tools/verify-pr.py`).

## Licensing & Attribution

Licensed under the [Apache License 2.0](LICENSE).  
InkVault is a derivative work based on [Absolutex](https://github.com/therahul-yo/Absolutex) (Copyright 2026 Rahul / `therahul-yo`, Apache-2.0); see [NOTICE](NOTICE) and `source/pdf/LICENSES.md` for full third-party attributions. Zero GPL/LGPL/AGPL runtime dependencies (`python3 tools/check-licenses.py`).
