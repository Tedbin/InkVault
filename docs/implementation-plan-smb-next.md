# Absolutex 下一代远程/SMB 架构：多 Agent 协作与阶段保存实施方案

> **配套架构蓝图**：[docs/architecture-smb-next.md](architecture-smb-next.md)（v2 已定稿）  
> **适用协作模式**：主控 Agent + 多并行子 Agent（`invoke_subagent` `Workspace="share"|"branch"`、`/teamwork` 或多 `git worktree`），支持 `/compact` 压缩、跨天中断与 `/goal` 长时自治续跑。

---

## 1. 阶段状态账本（Stage Ledger — 跨会话单一事实源）

> **维护铁律**：主控（Lead）每完成一个 Seam 或 Wave 存档点，**必须在同一笔 Checkpoint Commit 中更新下表状态与 Commit SHA**。任何新会话或恢复执行前，先读此表。

| 波次 ID | 阶段名称 | 状态 | 前置依赖 | 并行度 | 存档标签 / Commit | 验收产物 |
|---|---|---|---|---|---|---|
| `ckpt/plan-v2` | 架构蓝图 v2 与多 Agent 实施方案定稿 | `DONE` | `ad64b00` | Lead | `ckpt/plan-v2` | `docs/architecture-smb-next.md` |
| `ckpt/m0` | **M0**：CI、Roborazzi、Samba 容器与防作弊底座 | `DONE` | `ckpt/plan-v2` | 1 Seam + 3 Lanes | `ckpt/m0` | `docs/checkpoints/m0-report.json` |
| `ckpt/m1` | **M1**：连接池、硬件 GCM、封面 LIFO 与 PDF 倍率快赢 | `DONE` | `ckpt/m0` | 1 Seam + 4 Lanes | `ckpt/m1` | `docs/checkpoints/m1-report.json` |
| `ckpt/spike-smb` | **Spike**：`SMBJ Async+GCM` vs `smb-rs` 实测裁决 | `DONE` | `ckpt/m1` | 2 Lanes + Lead 裁决 | `ckpt/spike-smb` | `docs/adr/0001-smb-transport-engine.md` |
| `ckpt/m2a` | **M2a**：掉电安全 `SparseCache` 与 7 格式流式管线 | `DONE` | `ckpt/m1` | 1 Seam + 3 Lanes | `ckpt/m2a` | `docs/checkpoints/m2a-report.json` |
| `ckpt/m2b` | **M2b**：PDF `FPDFAvail` 锁外拉块与 `IFSDK_PAUSE` 抢占 | `DONE` | `ckpt/m2a` | 2 Lanes | `ckpt/m2b` | `docs/checkpoints/m2b-report.json` |
| `ckpt/m2c` | **M2c**（条件）：Rust `absx-smb` 合入与 Feature Flag | `SKIPPED (ADR-0001: 固化 SMBJ Async+GCM)` | `ckpt/spike-smb` (净胜≥30%) & `ckpt/m2a` | 2 Lanes | — | `docs/adr/0001-smb-transport-engine.md` |
| `ckpt/m3a` | **M3a**：Room v10 整体迁移、Scan Safety 与离线转正 | `DONE` | `ckpt/m2a` | 1 Seam + 3 Lanes | `ckpt/m3a` | `docs/checkpoints/m3a-report.json` |
| `ckpt/m3b` | **M3b**：Ink Editorial OLED v2 与统一混合书架 UI | `DONE` | `ckpt/m2b` & `ckpt/m3a` | 1 Seam + 3 Lanes | `ckpt/m3b` | `docs/checkpoints/m3b-report.json` |

### 30 秒跨会话冷启动恢复指令（Cold-Start Resume）

新会话接手或上下文压缩后，主控 Agent 第一步执行：

```bash
git status --short && git log --oneline -8 && git tag -l 'ckpt/*'
```

核对上表中最后一个 `DONE` 的 `ckpt/*` 标签与当前 `HEAD` 一致后，直接从下一个 `PENDING` 波次的 **Seam 步骤**启动，无需重读历史已完成模块源码。

---

## 2. 多 Agent 协作拓扑与零冲突分线铁律

### 2.1 三类角色与工作区隔离

```mermaid
flowchart TB
    Lead["Lead / Coordinator Agent (主工作区)<br/>独占全局热点文件 · 先落 Seam 契约 · 逐线合入 · 打 ckpt 标签"]
    W1["Worker Lane A (Workspace: share/branch)<br/>严格限制在目录白名单 A 内修改与自测"]
    W2["Worker Lane B (Workspace: share/branch)<br/>严格限制在目录白名单 B 内修改与自测"]
    W3["Worker Lane C (Workspace: share/branch)<br/>严格限制在目录白名单 C 内修改与自测"]
    QA["Verifier Agent (只读 Workspace: inherit)<br/>核查越界 diff · 跑 verify-pr.py · 审计红线用例"]

    Lead -->|"1. 提交 Seam Commit (可编译契约)"| W1 & W2 & W3
    W1 & W2 & W3 -->|"2. 本地自测全绿 + 独立 Commit SHA"| Lead
    Lead -->|"3. 逐线合入 + 跑门禁"| QA
    QA -->|"4. 通过后写入 report.json + 更新账本 + git tag ckpt/*"| Lead
```

### 2.2 全局单写热点文件（Worker 禁改清单）

以下文件在并行开发中最易引发合并冲突或门禁雪崩，**仅允许主控 Lead 在 Seam 阶段或 Integration 阶段修改**，所有并行 Worker 严禁触碰：

1. **构建与依赖根文件**：`settings.gradle.kts`（注意 CI 有 `No module dropped` 检查）、根 `build.gradle.kts`、`gradle/libs.versions.toml`、`gradle.properties`。
2. **CI 工作流与全局基线**：`.github/workflows/*.yml`、`tools/strings-baseline.json`、`tools/translations-status.json`、APK 体积基线。
3. **App 壳层总装路由**：`app/src/main/**`（`AbsolutexApp.kt`、`MainActivity.kt`、`ShellViewModel.kt`、`ReaderDestination.kt`、`AndroidManifest.xml`）。
4. **Room 数据库版本与导出 Schema**：`AbsolutexDatabase.kt` 的 `version` 字段及 `core/data/schemas/com.absolutex.core.data.AbsolutexDatabase/*.json`（必须在 Seam 阶段由 Lead 一次性升版导出并提交，通过 `python3 tools/check-schemas.py`）。
5. **进度账本**：本文档 `docs/implementation-plan-smb-next.md` 的 §1 状态账本与 `docs/checkpoints/*.json`。

### 2.3 本仓特有的 4 条门禁避坑规则（所有 Agent 必守）

1. **多语言资源命名铁律**：`tools/check-translations.py` **仅扫描各模块固定的 `src/main/res/values/strings.xml`**（不识别 `strings_xxx.xml`），且 `tools/check-strings.py` 拦截一切新增硬编码 UI 字符串。因此：**UI 波次严格按“1 个 Gradle UI 模块 = 1 条并行 Lane”切分**，每条 Lane 独占本模块的 `values/strings.xml`；禁止删除旧英文 Key 而不清理 `values-<locale>/strings.xml`。
2. **不变量防退化铁律**：触碰 `:remote:smb` 的 Agent 必须保留认证失败锁存（`AUTH_LATCH_MESSAGE`）、读中文件大小复核（`baselineSize`）及密码 `CharArray.fill('\u0000')` 的全部既有单测通过。
3. **精简代码铁律（Ponytail 准则）**：优先复用仓内既有设施（`MemoryBudget`、`ThumbnailPipeline`、`SolidSession`、`OfflineCopier`），不为单一实现造空壳抽象；刻意留下的性能/复杂度边界在代码处标注 `// ponytail: <当前上限与后续触发升级条件>`。
4. **越界自动拒收**：Lead 合入任何 Worker 分支前先跑 `git diff --name-only <seam-sha>..<lane-sha>`，若包含该 Lane 白名单外的文件，直接打回或仅摘取白名单路径。

---

## 3. 三层“阶段保存（Stage Save）”防丢机制

为防止长周期实施中出现会话中断、单线编译挂死拖累全局、或实验结论丢失，强制执行三级保存：

### L1：子任务微存档（Lane-Local Commit）
* 每个并行 Worker 在其隔离工作区（`share` / `branch` / `worktree`）内完成编码后，**必须先跑通本模块单测**，并在其隔离分支提交干净 Commit：`feat(<lane-id>): <简述>`（确保 `git status` 为空）。
* Worker 返回给 Lead 的报文必须包含四项结构化信息：`commit_sha`、`changed_files`、`verified_commands`、`notes_or_ponytail_debt`。

### L2：波次增量落袋存档（Partial-Safe Wave Checkpoint）
* **部分成功先行落袋原则**：若同一波次派发了 4 条并行 Lane，其中 3 条自测全绿、1 条失败或超时，**Lead 必须先将已通过的 3 条合入主分支，跑通快速门禁后立即保存 `checkpoint(<wave>-partial)` 提交**，随后再单独修复或重派剩余 1 条 Lane——**严禁让已完成的多线成果停留在未合入内存态等待慢线**。
* 波次全部 Lane 合入后，Lead 执行**波次必过快速门禁包**：
  ```bash
  python3 tools/check-strings.py && \
  python3 tools/check-translations.py && \
  python3 tools/check-schemas.py
  ```
  外加本波次涉及模块的 `./gradlew <modules>:testDebugUnitTest`（及 `cargo test --workspace`）。
* 门禁全绿后，Lead 在**同一提交**内更新本文档 §1 账本状态并打轻量标签：
  ```bash
  git commit -m "checkpoint(<wave-id>): <交付摘要与通过门禁>"
  git tag -f ckpt/<wave-id>
  ```

### L3：里程碑封板快照（Milestone Snapshot & Artifacts）
* 每个大里程碑（`M0` / `M1` / `Spike` / `M2a` / `M2b` / `M2c` / `M3a` / `M3b`）结束时：
  1. 运行 `python3 tools/verify-pr.py --milestone <id> --out docs/checkpoints/<id>-report.json` 并随仓库提交该 JSON 报告；
  2. Spike 阶段必须将机器型号、NAS 型号、加密模式、实测吞吐/CPU/P99 原始表格写入 `docs/adr/0001-smb-transport-engine.md` 并入库保存，确保后续任何 Agent 无需重搭环境复测；
  3. 若配置了远端仓库且用户授权推送，可按里程碑推送分支备份。

---

## 4. 分阶段多 Agent 波次执行规格

---

### Milestone 0：CI 与自动化验收底座（目标存档：`ckpt/m0`）

1. **Seam 提交 `m0-seam`（Lead 独占）**：
   * 清理存量 WIP 提交（`202278d`）在 `feature/reader/.../ReaderChrome.kt:253,605` 遗留的 2 处硬编码格式串（迁入 `feature/reader/src/main/res/values/strings.xml`），使 `python3 tools/check-strings.py` 基线恢复全绿；
   * 在 `gradle/libs.versions.toml` 与根 `build.gradle.kts` 声明 Roborazzi 版本与插件（不改动业务代码）；
   * 创建 `docs/checkpoints/` 与 `docs/adr/` 目录占位，约定 `tools/verify-pr.py` 的 JSON Schema。
2. **并行 Worker Lanes（3 Agent 并行，`Workspace="share"`）**：
   * **Lane `M0-A`（Roborazzi & UI Health Harness）**
     * *写白名单*：`core/ui/build.gradle.kts`、`core/ui/src/test/**`、`feature/remote/build.gradle.kts`、`feature/remote/src/test/**`、`feature/library/build.gradle.kts`、`feature/library/src/test/**`
     * *任务*：封装无头 Compose 快照测试基座（4 设备/字号/RTL 矩阵）与 `assertUiHealth()`（可点击项 `≥ 48dp`、无障碍描述完整、同级文本边界盒零交叠），录制现有页面基线截图。
     * *自测*：`./gradlew :core:ui:testDebugUnitTest :feature:remote:testDebugUnitTest`
   * **Lane `M0-B`（真实 Samba 容器与许可证门禁）**
     * *写白名单*：`tools/check-licenses.py`、`tools/setup-ci-samba.py`、`tools/make-corpus.py`（仅增量补齐 7 格式远端测试种子）
     * *任务*：实现 Gradle/Cargo 传递依赖许可证扫描（阻断 GPL/LGPL/AGPL）；实现 Linux 一键拉起多配置 `smbd`（SMB 3.1.1 强制加密共享、SMB 2.1/3.0 兼容共享、Guest 共享，支持非特权高端口或 root 445 端口用于单测与 CI）。
     * *自测*：`python3 tools/check-licenses.py && python3 tools/setup-ci-samba.py --self-test`
   * **Lane `M0-C`（防作弊验收聚合器）**
     * *写白名单*：`tools/verify-pr.py`
     * *任务*：按 `--milestone` 串联 `hygiene`、单测、Samba E2E 与黄金图变更合法性检查（拦截无 `[update-screenshots]` 标记的 PNG 覆写及断言阈值放宽），输出 `verification-report.json`。
     * *自测*：`python3 tools/verify-pr.py --self-test`
3. **主控集成与阶段保存 `ckpt/m0`（Lead）**：
   * 合入 3 条 Lane，升级 `.github/workflows/ci.yml` 与 `.github/workflows/update-goldens.yml`；
   * 跑通 `python3 tools/verify-pr.py --milestone m0 --out docs/checkpoints/m0-report.json`；
   * 更新 §1 账本，提交并打标 `ckpt/m0`。

---

### Milestone 1：P0 止血与架构快赢（目标存档：`ckpt/m1`）

1. **Seam 提交 `m1-seam`（Lead 独占，≤ 120 行）**：
   * 在 `SmbTransport.kt` 的 `SmbEntry` 增加 `val lastModifiedMs: Long = 0L`，并在 `SmbLocation` / `SmbServer` 补充 `isGuest: Boolean = false` 与 `securityMode` 枚举（默认 `ENCRYPTED_SMB3`）；
   * 删除未接线的重复类 `SmbStreamingSource.kt`（或其冗余入口，统一收敛至 `CoreComicSource`）；
   * 在 `ThumbnailPipeline.kt` 声明 `suspend fun load(request: ThumbRequest, config: Bitmap.Config = Bitmap.Config.HARDWARE, fetcher: suspend () -> ByteArray)` 签名桩；
   * 在 `PageImage.kt` 增加默认属性 `val estimatedResidentBytes: Long get() = MemoryBudget.bytesForPage(width, height)`（供矢量 PDF 覆写）。
2. **并行 Worker Lanes（4 Agent 并行，`Workspace="share"`）**：
   * **Lane `M1-A`（SMB SessionPool + Conscrypt 硬件 GCM + Guest）**
     * *写白名单*：`remote/smb/**`
     * *任务*：实现 `(serverId, share)` 级 `SmbSessionPool`（`MAX_SESSIONS_PER_HOST = 2`、句柄 LRU `16`、前台 45s Echo 保活 / 后台息屏 60s 释放连接、网络切换自动失效）；实现优先走 Android Conscrypt 硬件 `AES/GCM/NoPadding`（API 34+ 含 `AESCMAC`）的混合 `SecurityProvider`；支持旧设备兼容降级模式、Guest 登录与 `lastWriteTime → lastModifiedMs` 提取；**完整保留 `AUTH_LATCH` 与 `baselineSize` 单测**。
     * *自测*：`./gradlew :remote:smb:testDebugUnitTest`
   * **Lane `M1-B`（缩略图视口 LIFO 队列与封面提取优化）**
     * *写白名单*：`core/thumbnails/**`、`remote/core/**`
     * *任务*：在 `ThumbnailPipeline` 实现视口 LIFO 优先栈调度与惰性 `fetcher` 落盘 WebP；在 `TransportCoverFetcher` 实现同目录伴生封面（`cover.jpg/png/webp`、`folder.jpg`）优先直读与 ZIP 首图快速提取。
     * *自测*：`./gradlew :core:thumbnails:testDebugUnitTest :remote:core:testDebugUnitTest`
   * **Lane `M1-C`（PDF 真矢量动态倍率与阅读器显示偏好持久化）**
     * *写白名单*：`source/pdf/src/main/kotlin/**`、`feature/reader/**`
     * *任务*：解除 `PdfPageImage` 固定 `300 DPI` 限制（支持至 `16×` 缩放倍率桶，单瓦片 `512×512` 封顶），覆写 `estimatedResidentBytes` 仅按 Base Layer 计费以确保 `PrefetchEngine` 正常预取；将阅读器亮度/极暗/HUD 开关持久化至 DataStore。
     * *自测*：`./gradlew :source:pdf:testDebugUnitTest :feature:reader:testDebugUnitTest`
   * **Lane `M1-D`（远程散图文件夹 + 文件浏览器接线）**
     * *写白名单*：`source/folder/**`、`feature/remote/**`
     * *任务*：支持远程图片序列目录作为 `ComicSource` 打开；`BrowseViewModel` 废除整屏 `Map<String, CoverState>` 改接 `ThumbnailPipeline` 单项加载；增加按修改时间/名称/大小排序、Guest 与兼容减负模式表单项（文案写入 `feature/remote/src/main/res/values/strings.xml`）。
     * *自测*：`./gradlew :source:folder:testDebugUnitTest :feature:remote:testDebugUnitTest && python3 tools/check-strings.py`
3. **主控集成与阶段保存 `ckpt/m1`（Lead）**：
   * 逐线合入，对真实 `smbd` 跑 200 本书目录浏览集成测试（断言认证握手 `≤ 2`、二次进目录网络读 `= 0`）；
   * 生成 `docs/checkpoints/m1-report.json`，更新 §1 账本，打标 `ckpt/m1`。

---

### Spike Gate：SMB 传输引擎定量裁决（目标存档：`ckpt/spike-smb`）

> **隔离原则**：两条实验原型均在 `Workspace="branch"` 独立克隆分支中编写，**不直接污染主线**；只有胜出方案的干净生产代码才进入后续主线，而**实验数据与 ADR 永久提交入主线存档**。

1. **并行实验 Lanes（2 Agent 并行，`Workspace="branch"`）**：
   * **Lane `S-A`（`SMBJ` `readAsync` 多 Credit 流水线原型）**：在 `M1-A` Conscrypt 硬件 GCM 基础上，用 `DiskShare`/`File.readAsync` 实现 32-Credit 并发 `1 MiB` 流水线读取基准。
   * **Lane `S-B`（纯 Rust `smb-rs` 最小流水线原型）**：基于 MIT `smb-rs` + `tokio` + ARMv8 `+aes,+pmull` 实现同规格 32-Credit `1 MiB` 读取与连接复用基准。
2. **主控基准实测与 ADR 存档 `ckpt/spike-smb`（Lead）**：
   * 在相同环境（SMB 3.1.1 GCM 开启 & 兼容模式；100 MB 连续读 + 200 次随机 64 KiB 头探测 + 200 封面并发）采集吞吐（MB/s）、CPU 时间、内存峰值与首屏 TTFP；
   * 编写并提交 **`docs/adr/0001-smb-transport-engine.md`**：
     * 若 `S-B` 净胜 `≥ 30%`：标记 §1 账本 `ckpt/m2c` 为 `ACTIVE`，并在 M1/M2a 先合入 `S-A` 的 `readAsync` 改进作为回退基线；
     * 若差距 `< 30%`：标记 `ckpt/m2c` 为 `SKIPPED (SMBJ Async 已满足)`，直接合入 `S-A` 生产化代码，省去双协议栈长期维护成本；
   * 更新 §1 账本并打标 `ckpt/spike-smb`。**（注：M2a 不阻塞等待 Spike，可在 `ckpt/m1` 后与 Spike 并行推进！）**

---

### Milestone 2a：掉电安全块缓存与全格式流式管线（目标存档：`ckpt/m2a`）

1. **Seam 提交 `m2a-seam`（Lead 独占）**：
   * 在 `settings.gradle.kts` 注册 `:core:vfs`，创建 `core/vfs/build.gradle.kts`；
   * 初始化 `native/absx-vfs/Cargo.toml`（锁死 `[profile.release]` `lto = "fat"`, `codegen-units = 1`, `panic = "abort"`, `strip = "symbols"`）与 `native/absx-vfs/include/absx_vfs.h`（定义 `AbsxStream`、`AbsxPriority` 与 JVM `RangeTransport` 回调挂接接口）。
2. **并行 Worker Lanes（3 Agent 并行，`Workspace="share"`）**：
   * **Lane `M2a-A`（掉电安全 `SparseBlockCache` + 无屏障网络预取）**
     * *写白名单*：`native/absx-vfs/crates/absx-cache/**`、`native/absx-vfs/crates/absx-vfs-capi/**`、`native/absx-vfs/crates/absx-vfs-jni/**`、`core/vfs/**`
     * *任务*：实现 `32 MiB` L1 分片锁缓存 + `1 GiB` L2 `.sparse/.bits`（内存 `ready_bits` 与 `fdatasync` 后带 CRC32C 原子提交 `.bits`，严禁裸 `mmap` 写持久化位图；按 `popcount * BLOCK_SIZE` 计配额；支持 `ABSX_PRIO_HEADER` `32~64 KiB` 小读防放大）；实现独立于 `PrefetchEngine.WindowStage` 之外的后台 8~15 页无屏障字节预拉器。
     * *自测*：`cargo test --manifest-path native/absx-vfs/Cargo.toml -p absx-cache -p absx-vfs-capi && ./gradlew :core:vfs:testDebugUnitTest`
   * **Lane `M2a-B`（`libarchive` C-ABI 直连 + RAR/TAR 偏移索引与首图即停）**
     * *写白名单*：`source/libarchive/**`
     * *任务*：`archive_jni.c` 新增基于 `AbsxStream` 的 `archive_read_open2`（`read_cb/skip_cb/seek_cb`）；实现**封面首图即停**（读完 ordinal 0 立即关闭，流量 `< 512 KiB`）、**前 8 页渐进放行开书**、**`(ordinal -> header_offset)` 索引持久化与定点提取**（彻底消除 200 RTT 重扫），对接非 Solid 与 `SolidSession` 边下边看。
     * *自测*：Host C/Rust 联测 + `./gradlew :source:libarchive:testDebugUnitTest`
   * **Lane `M2a-C`（`absx-container` ZIP64/ZipCrypto + 漫画/文本 EPUB 分治）**
     * *写白名单*：`native/absx-vfs/crates/absx-container/**`、`source/epub/**`、`remote/core/**`
     * *任务*：实现 ZIP64 Central Directory 解析与偏移预测 1-RTT 页读取（含 ZipCrypto 流式解密）；漫画型 `EpubComicSource` 走远程 ZIP64 按需读；重排文本型 EPUB（`< 20 MB`）快速拉满至 L2/本地缓存文件后无缝转交 `TextEpubBook`。
     * *自测*：`cargo test --manifest-path native/absx-vfs/Cargo.toml -p absx-container && ./gradlew :source:epub:testDebugUnitTest :remote:core:testDebugUnitTest`
3. **主控集成与阶段保存 `ckpt/m2a`（Lead）**：
   * 在 `:feature:reader` / `:feature:remote` 完成 `RemoteBookOpener` 到 VFS 的总装（同时惠及 SMB / FTP / Cloud）；
   * 在真实 `smbd` 上跑通 Host `x86_64` 7 类格式流式 E2E、RAR 封面流量红线与掉电崩溃注入测试（断言零 `0x00` 损坏页）；
   * 校验 `tools/check-apk-size.py`，保存 `docs/checkpoints/m2a-report.json`，更新 §1 账本，打标 `ckpt/m2a`。

---

### Milestone 2b：PDF `FPDFAvail` 锁外拉块与可抢占渲染（目标存档：`ckpt/m2b`）

1. **并行协作 Lanes（2 Agent 并行，`Workspace="share"`）**：
   * **Lane `M2b-A`（`pdfium_jni.c` `FPDFAvail` + `IFSDK_PAUSE` 改造）**
     * *写白名单*：`source/pdf/src/main/cpp/**`、`source/pdf/src/main/kotlin/**`
     * *任务*：移除 `g_pdfium` 锁内跨 JNI 阻塞网络回调，改为锁外执行 `FPDFAvail_IsDocAvail` / `FPDFAvail_IsPageAvail` 收集 `FX_DOWNLOADHINTS` 并经 `AbsxStream` 并发补齐缓存块后再入锁解析；缩略图/后台瓦片接入 `FPDF_RenderPageBitmap_Start/Continue` 分段暂停，支持可见页高优抢占。
     * *自测*：`./gradlew :source:pdf:assembleDebug :source:pdf:testDebugUnitTest`
   * **Lane `M2b-B`（Host Linux PDF 流式压测与 ASan 门禁）**
     * *写白名单*：`tools/**`（Host PDF E2E runner）、`native/absx-vfs/tests/**`
     * *任务*：链接 `pdfium-linux-x64` 与 `absx-vfs-capi` 对真实 `smbd` 上的非线性化大图 PDF 执行“高频缩放翻页 + 并发连抓 50 张缩略图”抢占延迟测试，并开启 `ASan/UBSan` 校验零内存错误。
     * *自测*：运行 Host PDF E2E & ASan 脚本全绿。
2. **主控集成与阶段保存 `ckpt/m2b`（Lead）**：
   * 评估抢占延迟实测值（确认主画布锁等待 `< 4 ms` 后正式关闭 `:pdfworker` 备选分支，保持单进程极简架构）；
   * 保存 `docs/checkpoints/m2b-report.json`，更新 §1 账本，打标 `ckpt/m2b`。

---

### Milestone 2c（条件触发）：Rust `absx-smb` 生产化替换（目标存档：`ckpt/m2c`）

> 仅当 `docs/adr/0001-smb-transport-engine.md` 裁决触发时执行；否则跳过直入 M3a。

1. **并行 Worker Lanes（2 Agent 并行，`Workspace="share"`）**：
   * **Lane `M2c-A`（`absx-smb` 加固与 Fuzz）**：白名单 `native/absx-vfs/crates/absx-smb/**` → 完整落地连接池、认证锁存防封 IP、`baselineSize` 校验、断连无缝恢复与 `cargo-fuzz` 协议解析回归集。
   * **Lane `M2c-B`（Feature Flag 双擎路由）**：白名单 `core/vfs/**`、`feature/settings/**` → 默认启用 `absx-smb`，在高级设置保留 `SMBJ` 一键回退开关一个版本周期，校验单 `.so` 体积增量 `≤ 1.6 MiB`。
2. **主控集成与阶段保存 `ckpt/m2c`（Lead）**：双引擎参数化同跑全套 `smb-e2e` 100% 通过，更新 APK 体积基线与 §1 账本，打标 `ckpt/m2c`。

---

### Milestone 3a：Room v10 整体迁移、Scan Safety 与离线转正（目标存档：`ckpt/m3a`）

1. **Seam 提交 `m3a-seam`（Lead 独占 Schema 升版！）**：
   * 在 `:core:data` 一次性修改 `AbsolutexDatabase.kt` 升级至 `version = 10`；
   * 定义 `remote_server`、`storage_location`、`remote_dir_snapshot`、`offline_copy` 四张新表实体与 DAO 接口，扩展 `library_book` 新列，编写 `MIGRATION_9_10`，编译生成并提交 **`core/data/schemas/com.absolutex.core.data.AbsolutexDatabase/10.json`**；
   * 跑通 `python3 tools/check-schemas.py` 后提交 Seam。**此后 3 条并行 Lane 均无需也不允许再改数据库版本号！**
2. **并行 Worker Lanes（3 Agent 并行，`Workspace="share"`）**：
   * **Lane `M3a-A`（DataStore → Room v10 单事务幂等迁移）**
     * *写白名单*：`core/data/src/**`（不含 `AbsolutexDatabase.kt` 版本号）、`remote/sync/**`、`feature/settings/**`
     * *任务*：实现首次启动单事务幂等迁移（将 `appPrefs.locations` 与 `remote_servers` DataStore 迁入 `storage_location` / `remote_server` 并清理旧键，密码与 Token 严格留存 Keystore `SyncSecrets`）；切换 `LocationStore` 与 `RemoteServers` 读写底座至 Room Flow，支持级联删除。
     * *自测*：`./gradlew :core:data:testDebugUnitTest :remote:sync:testDebugUnitTest :feature:settings:testDebugUnitTest`
   * **Lane `M3a-B`（SMB 挂载树增量扫描与 Scan Safety 防误删）**
     * *写白名单*：`core/scan/**`
     * *任务*：基于 `remote_dir_snapshot` 实现逐层 `lastWriteTime` Diff 增量扫描；硬性编码并测试 **SMB Scan Safety**（任何 IOException / 超时 / NAS 休眠 / 凭据失效均提前中止清理，绝不误删 `library_book` 中的收藏 `isFavorite` 与 `addedAt`）。
     * *自测*：`./gradlew :core:scan:testDebugUnitTest`
   * **Lane `M3a-C`（`:remote:offline` L2 零重复转正与透明路由）**
     * *写白名单*：`remote/offline/**`、`remote/core/**`
     * *任务*：下载整书时直接读取 L2 `.sparse/.bits` 仅拉缺失块，`fdatasync` + 满位校验后原子移入 `filesDir/offline/` 写 `offline_copy` 表；`RemoteBookOpener` 保持 `absolutex-remote://` 逻辑 `bookId` 不变，透明优先打开本地离线文件。
     * *自测*：`./gradlew :remote:offline:testDebugUnitTest :remote:core:testDebugUnitTest`
3. **主控集成与阶段保存 `ckpt/m3a`（Lead）**：
   * 联合验证 `v9 → v10` 升级、NAS 断网零误删、离线前后阅读进度/书签/备份 100% 连续；
   * 保存 `docs/checkpoints/m3a-report.json`，更新 §1 账本，打标 `ckpt/m3a`。

---

### Milestone 3b：Ink Editorial OLED v2 与全端 UI 统一（目标存档：`ckpt/m3b`）

1. **Seam 提交 `m3b-seam`（Lead 独占 `:core:ui` 设计底座）**：
   * 修订 `core/ui/src/main/kotlin/com/absolutex/core/ui/Ink.kt` 设计宣言与调色板（`#000000` 纯黑底、三阶深灰、`1dp Hairline`、5 个克制语义微信号色、`#E6000000` 无模糊高不透明悬浮底）；
   * 在 `:core:ui` 交付共享原子组件：`AbsxBookCard`（内置按 `bookKey` 细粒度独立封面订阅）、`AbsxBookRow`、`AbsxFolderCard`、`AbsxHeroContinueCarousel`（含确定性静态 Ambient Cover Glow）、`AbsxShimmerPlaceholder`、`AbsxNetworkRatePill`，并通过 `:core:ui` 单测与快照。
2. **并行 Worker Lanes（3 Agent 按 UI 模块物理隔离并行，`Workspace="share"`）**：
   * **Lane `M3b-A`（统一混合书架首页 `:feature:library`）**
     * *写白名单*：`feature/library/**`（独占 `feature/library/src/main/res/values/strings.xml`）
     * *任务*：接入混合书架数据流、沉浸式“继续阅读”Hero 卡片（本地 + SMB 混排）、横向 Source Filter Chips（全部 / 本地 / 各 NAS / 离线可用）、无边距 `2:3` 封面网格（贴底进度条 + 格式胶囊 + 离线微点）及 Roborazzi 多矩阵快照。
     * *自测*：`./gradlew :feature:library:testDebugUnitTest && python3 tools/check-strings.py`
   * **Lane `M3b-B`（NAS 发现中心与美化文件浏览器 `:feature:remote`）**
     * *写白名单*：`feature/remote/**`（独占 `feature/remote/src/main/res/values/strings.xml`）
     * *任务*：实现 `LanSmbDiscovery`（按需 mDNS + 受控 WS-Discovery + `/24` 445 探活）；重构 NAS 中心卡片与多共享目录挂载选择器；全面换装 `BrowseScreen`（纯黑吸顶面包屑、散图横幅、长按多选离线/挂载/标已读浮动底栏、目录快照 Stale-While-Revalidate 秒开）及 Roborazzi 快照。
     * *自测*：`./gradlew :feature:remote:testDebugUnitTest && python3 tools/check-strings.py`
   * **Lane `M3b-C`（120Hz 阅读器 Chrome 升级 `:feature:reader`）**
     * *写白名单*：`feature/reader/**`（独占 `feature/reader/src/main/res/values/strings.xml`）
     * *任务*：缓冲期顶部实时速率微胶囊（满缓冲自动淡出）、拖动进度条目标页缩略图预览卡、分级可操作网络错误页（断网 / NAS 休眠 / 密码失效重登 / 权限拒绝 / 损坏）及 Roborazzi 快照。
     * *自测*：`./gradlew :feature:reader:testDebugUnitTest && python3 tools/check-strings.py`
3. **主控总装与最终封板 `ckpt/m3b`（Lead）**：
   * 在 `:app` 总装自适应导航（手机悬浮胶囊 / 平板 `NavigationRail`：`SHELF` · `NAS` · `RECENT` · `SAVED`）；
   * 统一生成/核验 Roborazzi 黄金截图，全量执行 `python3 tools/verify-pr.py --milestone m3b --out docs/checkpoints/m3b-report.json` 与 `./gradlew assembleRelease` + `check-apk-size.py`；
   * 更新 §1 账本全部标记为 `DONE`，打标 `ckpt/m3b`。

---

## 5. 标准 Worker 子 Agent 派发模板（供 Lead 复制调用）

每次通过 `invoke_subagent(TypeName="self", Workspace="share", Role="...", Prompt="...")` 派发并行 Lane 时，使用以下最小完备契约模板：

```markdown
你负责波次 `<WAVE_ID>` 的独立并行分线 `<LANE_ID>`。
架构规范见 `docs/architecture-smb-next.md`，全局进度见 `docs/implementation-plan-smb-next.md`。

1. 【写权限严格白名单】：仅允许创建或修改 `<ALLOWED_GLOBS>` 下的文件。
   严禁修改 `settings.gradle.kts`、`gradle/libs.versions.toml`、`app/**`、`AbsolutexDatabase.kt` 版本号或其他模块的 `strings.xml`。
   若发现上游 Seam 契约缺少必要签名，立即停止并向主控回报，不得越界硬改。
2. 【交付目标】：
   - <具体功能点与不变量要求>
   - 所有新增用户可见文案必须放入本模块 `src/main/res/values/strings.xml`。
3. 【完成与阶段保存定义（必须全部满足再结束回合）】：
   - 跑通自测命令：`<TEST_COMMANDS>` + `python3 tools/check-strings.py` + `python3 tools/check-translations.py`；
   - 确认 `git diff --name-only` 100% 落在白名单内；
   - 在你的工作区执行 `git add` 并生成干净提交：`feat(<LANE_ID>): <简述>`（确保 `git status --short` 为空）；
   - 回复主控四项结果：① `commit_sha`；② `changed_files`；③ 实测通过命令与关键指标；④ 任何 `ponytail:` 边界备注。
```
