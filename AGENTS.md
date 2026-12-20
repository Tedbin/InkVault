# AGENTS.md — InkVault Multi-Agent GitHub Collaboration Protocol

Welcome, Agent. **InkVault** (`com.inkvault`) is a high-performance Android 13+ (`arm64-v8a`) OLED comic, manga, PDF & EPUB reader engineered for multi-agent development over GitHub.

## 1. Cold-Start Orientation (30-Second Resume)

Before writing code, run:

```bash
git status --short && git log --oneline -8 && git tag -l 'ckpt/*'
```

- **Architecture spec**: [docs/architecture-smb-next.md](docs/architecture-smb-next.md)
- **Stage Ledger & Lane map**: [docs/implementation-plan-smb-next.md](docs/implementation-plan-smb-next.md)
- **Transport ADR**: [docs/adr/0001-smb-transport-engine.md](docs/adr/0001-smb-transport-engine.md)

## 2. GitHub Issue-to-PR Multi-Agent Workflow

1. **Pick or claim a task**: Look for open GitHub Issues labeled `agent:ready` and one `lane:*` label (`lane:smb`, `lane:vfs`, `lane:pdf`, `lane:data`, `lane:ui`, `lane:ci`). Add label `agent:in-progress` before branching.
2. **Branch naming**: `agent/<lane>/<issue-number>-<short-slug>` branched from `main`.
3. **Strict Write Allowlist**: Never edit files outside your assigned module/lane. Global single-writer hotspots (`settings.gradle.kts`, `gradle/libs.versions.toml`, `app/**`, `InkVaultDatabase` version & `core/data/schemas/**`, `.github/workflows/**`) belong to the Lead/Coordinator PR only.
4. **UI String Isolation**: `tools/check-translations.py` scans only each module's `src/main/res/values/strings.xml` and `tools/check-strings.py` blocks all new hardcoded UI strings. One parallel UI agent = one Gradle UI module.

## 3. Mandatory Local Gates Before Opening a PR

```bash
python3 tools/check-strings.py
python3 tools/check-translations.py
python3 tools/check-schemas.py
python3 tools/check-licenses.py
cargo test --manifest-path native/absx-vfs/Cargo.toml --workspace
./gradlew :app:assembleDebug test testDebugUnitTest verifyRoborazziDebug detekt
```

- **Golden screenshots**: Never overwrite `**/src/test/snapshots/*.png` without `[update-screenshots]` in your PR title/commit message (otherwise `tools/verify-pr.py` and CI will reject the PR).
- **Room schemas**: Always commit exported `core/data/schemas/com.inkvault.core.data.InkVaultDatabase/<N>.json` in the same PR.
- **License redline**: Zero `GPL` / `LGPL` / `AGPL` / `SSPL` runtime dependencies (enforced by `tools/check-licenses.py`).
- **Keep it minimal (`ponytail`)**: Reuse existing abstractions (`SmbSessionPool`, `ThumbnailPipeline`, `MemoryBudget`, `SparseCachedVfsStream`, `AbsxComponents`); mark deliberate shortcuts with `// ponytail: <ceiling & upgrade trigger>`.
