# Absolutex 下一代高性能 SMB 架构、Ink Editorial OLED UI 与自动化验收/CI 蓝图

> **状态**：架构与工程实施规格已定稿（待按 Milestone 分阶段编码实施）。  
> **目标**：以“极致高性能 SMB 局域网阅读”为核心场景，系统性解决传输、缓存、格式兼容、PDF 并发、UI 美化统一、自动化/视觉验收与 GitHub CI 门禁问题。

---

## 0. 已锁定核心架构决策

1. **原生 SMB 引擎（方案 B）**：采用 **纯 Rust SMB2/3 引擎（Apache-2.0 / MIT，零 GPL/LGPL/AGPL 依赖）**，通过 `cargo-ndk` 编译 `arm64-v8a`，利用 `tokio` Multi-Credit 异步 Pipelining 与 ARMv8 Crypto 硬件 AES-GCM 加速彻底替代 JVM `SMBJ`。
2. **首页默认信息架构**：采用 **统一混合书架**——本地文件夹与挂载的 SMB 共享统一混排入书架、共享“继续阅读”沉浸式 Hero 卡片、系列堆叠与全局搜索，同时底部/侧边导航保留独立 `NAS` 文件浏览器 Tab。
3. **PDF 并发解锁策略**：保持纯 BSD 许可，采用 **独立 `:pdfworker` 进程隔离 PDFium**（经 Android 13+ `HardwareBuffer` 零拷贝跨进程传递纹理）+ 视口动态真矢量倍率渲染。

---

## 1. 目标与问题映射总览

| 问题域 | 现有瓶颈 | 目标架构解法 | 确定性验收红线 |
|---|---|---|---|
| **SMB 连接风暴** | 每次列目录新建并关闭连接；200 本封面 = 200 次 TCP + SMB 认证握手 | 全局 Rust `SmbSessionPool` 连接/Tree/句柄复用 + 心跳保活 | 浏览 200 本书目录，TCP/SMB 认证次数 = **1** |
| **封面无缓存与 OOM** | 封面原图 `ByteArray` 堆在 ViewModel 内存 Map，切目录清空，滑出重解 | 视口 LIFO 优先队列 + 统一 `ThumbDiskCache`(300px WebP) + `ThumbMemoryCache` | 二次进目录封面命中率 > **99%**，零网络读取；封面内存峰值 < **32 MB** |
| **SMBJ 软加密与串行读** | JVM 软加密吞吐低；单线程 `while` 同步读；4~5 次 `ByteArray` 拷贝 | Rust 异步 SMB2/3 Multi-Credit Pipelining + 硬件 AES-GCM / 局域网极速模式 + 零拷贝 | 局域网千兆/Wi-Fi 6 单文件吞吐 ≥ **60 MB/s**；单页(5MB)拉取 < **120 ms** |
| **SMB 格式严重残缺** | 仅支持非加密非 ZIP64 的 CBZ 与 PDF；CBR/CB7/CBT/EPUB/散图目录均不可用 | Native 统一 `AbsxStream` + `SparseBlockCache` 对接 `libarchive` 回调、ZIP64、EPUB、虚拟散图容器 | CBZ / ZIP64 / CBR(4&5) / CB7(Solid&Non-Solid) / CBT / PDF / EPUB / 散图文件夹 **100%** SMB 直开 |
| **预取与线程池耦合** | 远程 `batchPageBytes` 返回 `null`；网络阻塞占满大核 `extract` 池 | 双层解耦预取（Network Disk Prefetch + Decode/GPU Prefetch）+ 独立调度隔离 | 连续翻页 P99 帧耗时 < **8.3 ms**，命中缓存翻页 < **5 ms** |
| **PDF 全局锁与缩放模糊** | `g_pdfium` 持锁跨 JNI 做同步网络 I/O；固定 300 DPI 放大 >4× 变糊 | Native 块缓存脱离锁外预拉 + 独立 `:pdfworker` 进程隔离 + 动态视口矢量渲染 | 远程 PDF 缩放 8× 边缘锐利无锯齿；缩略图条不阻塞主画布 |
| **UI 风格与入口割裂** | SMB 入口偏弱；`feature:remote` 为简陋默认 M3；无修改日期/Guest 登录/进度显示 | **Ink Editorial OLED** 统一视觉体系；NAS 挂载一等公民书架；mDNS/WS-Discovery 零配置发现 | Roborazzi 视觉快照 Diff < **0.1%**；无障碍/触控热区 100% 合规 |

---

## 2. 核心技术架构与工程规格

### 2.1 分层模块与 Rust Workspace 布局

清理重复的 `SmbStreamingSource` / `CoreComicSource` 冗余实现，正式打通 `:remote:offline`，新增纯 Rust Workspace `native/absx-vfs/`（不依赖 Android SDK 即可在 Host Linux 上独立 `cargo test`）：

```text
native/absx-vfs/
├── Cargo.toml                  # Workspace root (resolver = "2")
└── crates/
    ├── absx-smb/               # 纯 Rust SMB 2.1~3.1.1 客户端 (tokio, Multi-Credit Pipelining, SessionPool)
    ├── absx-cache/             # L1 RAM Ring (32MB) + L2 Disk Sparse File + Bitset + Single-Flight
    ├── absx-container/         # ZIP/ZIP64 解析器 + 虚拟散图目录 + EPUB 元数据流式索引
    ├── absx-vfs-capi/          # C-ABI 静态/共享导出 (供 libarchive 与 pdfium 零 JNI 回调直连)
    └── absx-vfs-jni/           # 粗粒度 JNI 桥接 (供 Kotlin :core:vfs 调用)
core/vfs/                       # Android Library: cargo-ndk 集成与 Kotlin VFS 封装
```

```mermaid
flowchart TB
    subgraph AppAndFeature["UI & Feature 层 (Jetpack Compose)"]
        App[":app (Shell / Adaptive Nav / Hilt Root)"]
        Lib[":feature:library (统一混合书架: Local + Mounted SMB)"]
        Rem[":feature:remote (NAS 发现 / 连接管理 / 直连文件浏览器)"]
        Rdr[":feature:reader (120Hz 漫画/PDF/EPUB 阅读器)"]
        Set[":feature:settings"]
    end

    subgraph DomainAndData["业务与索引层"]
        CoreUI[":core:ui (Ink Editorial OLED 设计系统与共享原子组件)"]
        Data[":core:data (Room vNext 统一书籍/SMB挂载/快照/离线表 + DataStore)"]
        Thumb[":core:thumbnails (统一 L1 内存 + L2 WebP 磁盘 + 视口 LIFO 队列)"]
        Prefetch[":core:decode (双层解耦预取: NetPrefetch + DecodePrefetch + TileCache)"]
        GPU[":core:gpu (AGSL RuntimeShader / 裁切 / 自动背景)"]
    end

    subgraph NativeEngine["核心原生引擎 (:core:vfs + :source:*)"]
        VFS["Unified Rust VFS (absx-vfs)"]
        SmbNative["absx-smb: SessionPool + Multi-Credit Async Pipelining"]
        Sparse["absx-cache: Disk Sparse Block Cache (mmap + Bitset)"]
        Archive["libarchive (自定义 read/seek 回调) + ZIP64 + 散图目录"]
        Pdf["PDFium + 独立 :pdfworker 进程 (HardwareBuffer 零拷贝)"]
    end

    App --> Lib & Rem & Rdr & Set
    Lib & Rem & Rdr & Set --> CoreUI
    Lib & Rem --> Data & Thumb
    Rdr --> Prefetch & GPU & Thumb & Data
    Prefetch & Thumb --> VFS
    VFS --> SmbNative & Sparse & Archive & Pdf
```

### 2.2 纯 Rust SMB2/3 传输与连接池规格（`absx-smb`）

* **许可证合规**：全部依赖严格限定 `Apache-2.0` / `MIT` / `BSD`（`tokio`、`aes-gcm`、`cmac`、`hmac`、`sha2`、`md4`、`flate2`、`jni`），开启 arm64 `target-feature=+aes,+neon` 硬件加解密。
* **持久化连接池（`SmbSessionPool`）**：
  * `MAX_SESSIONS_PER_HOST = 2`（1 条高优先级数据通道 + 1 条目录/封面元数据通道，避免大页读取阻塞目录切换）；
  * `MAX_OPEN_HANDLES_PER_SHARE = 16`（LRU 复用）；
  * `ECHO_KEEPALIVE_SECS = 45`，`CONNECT_TIMEOUT_MS = 5000`，`READ_TIMEOUT_MS = 15000`；
  * `MAX_IN_FLIGHT_CREDITS = 32`，每块读请求 `1 MiB`（动态对齐服务端协商的 `MaxReadSize`）；
  * Wi-Fi 漫游/断网由 `ConnectivityManager` 触发 `invalidatePool(serverId)` 并自动无缝重连。
* **局域网智能安全与认证**：
  * RFC1918 私有网段默认推荐“局域网极速模式（SMB 3.1.1/2.1，不强制加密）”，同时支持一键开启“强制 SMB3 加密（硬件 AES-GCM）”；
  * 完整支持 **Guest / 匿名共享**（解除现表单强校验非空用户名/密码的限制）；
  * 补齐 `SmbEntry.lastModifiedMs`（从 `FileIdBothDirectoryInformation.lastWriteTime` 提取）。
* **局域网零配置发现（`LanSmbDiscovery`）**：
  * 并行启动 `NsdManager`（mDNS `_smb._tcp.`）+ UDP 3702 WS-Discovery（Windows 10/11）+ `/24` 子网 445 端口限流快速探活。

### 2.3 Native 统一 VFS、C-ABI 与二级 Sparse Block Cache（`absx-cache`）

```c
// include/absx_vfs.h — 供 libarchive 与 PDFium 零 JNI 回调直连
typedef struct AbsxStream AbsxStream;

typedef enum {
    ABSX_PRIO_VISIBLE  = 0,  // 当前可见页：最高优先级，抢占带宽
    ABSX_PRIO_PREFETCH = 1,  // 下一页/预取窗口
    ABSX_PRIO_COVER    = 2,  // 封面缩略图：可随时被翻页取消
} AbsxPriority;

int64_t absx_stream_pread_exact(
    AbsxStream *stream,
    uint64_t offset,
    uint8_t *dst,
    size_t len,
    AbsxPriority prio
);
void absx_stream_prefetch_hint(AbsxStream *stream, uint64_t offset, size_t len);
void absx_stream_cancel_prefetch(AbsxStream *stream);

typedef struct {
    uint64_t bytes_per_sec;
    uint64_t l1_hit_bytes;
    uint64_t l2_hit_bytes;
    uint64_t net_fetched_bytes;
    uint32_t in_flight_credits;
} AbsxStreamMetrics;
void absx_stream_metrics(const AbsxStream *stream, AbsxStreamMetrics *out);
```

* **二级块缓存参数**：
  * `BLOCK_SIZE = 512 KiB`；
  * **L1 RAM Ring**：`32 MiB` Native 内存（16 分片锁 + Single-Flight 条件变量，零 JVM GC 压力）；
  * **L2 Disk Sparse File**：`<cacheDir>/vfs-blocks/<sha256(serverId+path+size+mtime)>.sparse` + `.bits` 持久化位图，默认 `1 GiB`（设置可调 `512 MiB ~ 4 GiB`），书籍级 LRU 淘汰；
  * **与离线一体化**：`:remote:offline` 下载整本书时直接复用 L2 已下载位图，拉满剩余块后原子移入 `filesDir/offline/`，零重复流量。

### 2.4 全格式统一流式管线

* **CBZ / ZIP / ZIP64**：Rust `absx-container` 原生解析 ZIP64 与 ZipCrypto，Central Directory 索引持久化至本地，批量预测 `localDataOffset` 消除每页额外 RTT。
* **CBR (RAR4/5) / CB7 / CBT**：`archive_jni.c` 通过 `archive_read_open2` 注册 `read_cb / skip_cb / seek_cb` 直连 `AbsxStream`。非 Solid 归档按需 Range Read；Solid 7z/RAR 后台单遍流式解压落盘，边下边看。
* **SMB 散图文件夹**：识别包含图片序列的 SMB 目录，构造虚拟 `SmbFolderComicSource`，并发 Pipelining 预取后续图片。
* **EPUB（漫画 & 文本小说）**：通过统一 ZIP64 `AbsxStream` 按需流式读取 OPF/章节与内嵌图片。

### 2.5 双层解耦预取引擎

* **Layer 1（Network Byte Prefetch，磁盘预算 `1 GiB`）**：按阅读方向在后台通过 Rust Pipelining 预拉未来 **8~15 页**压缩字节写入 L1/L2 缓存；方向反转或急拖 Seek 时立即调用 `absx_stream_cancel_prefetch`。
* **Layer 2（Decode & GPU Prefetch，内存预算 `~120 MiB`）**：仅对当前页及前后 **2~3 页**从本地 L1/L2 零拷贝解码为 `HardwareBitmap` 并调用 `prepareToDraw()` 预上传 GPU 纹理。
* **线程隔离**：Rust `tokio` 异步 IO 池 / 磁盘 IO 池 / 大核 Decode 池完全隔离，网络抖动绝不阻塞解码与 UI。

### 2.6 独立 `:pdfworker` 进程隔离与真矢量缩放

* **进程隔离**：主进程 PDFium 专职渲染当前可见页 Base Layer 与缩放瓦片；`android:process=":pdfworker"` 子进程独立承载 `libpdfium.so`，专职缩略图条、SMB 书架 PDF 封面与高分辨率页面导出，通过 Android 13+ `HardwareBuffer` 经 Binder 零拷贝回传纹理。
* **网络脱离锁外**：主进程与 `:pdfworker` 读取已由 VFS 预拉至 L2 的 Sparse File，避免持有 `g_pdfium` 期间阻塞网络 I/O。
* **真矢量动态渲染**：废弃 `PdfPageImage` 写死的 `300 DPI` 上限，改按实时视口倍率 `fitScale * currentZoom * density` 动态渲染瓦片（限制单瓦片像素面积防 OOM），4× / 8× / 16× 放大均保持矢量级锐利。

### 2.7 统一混合书架数据模型（Room Schema vNext）

> 变更必须导出新的 Room `<version>.json` 并通过 `tools/check-schemas.py` 与迁移单测。

* `storage_locations`：新增 `source_type` (`SAF` / `FILE` / `SMB_MOUNT`)、`server_id`、`remote_share`、`remote_path`。
* `library_books`：新增 `source_type` (`LOCAL` / `SMB`)、`server_id`、`remote_path`、`last_modified_ms`、`is_folder_book`、`offline_status` (`NONE` / `DOWNLOADING` / `READY`)。
* 新增 `remote_dir_snapshots(server_id, path, last_modified_ms, entry_count, cached_entries_json, synced_at_ms)` 支持基于目录 `lastWriteTime` 的秒级增量 Diff。
* 新增 `offline_copies(book_id, local_path, size_bytes, downloaded_bytes, state, updated_at_ms)`。
* 封面管线：伴生封面优先（`cover.jpg` / `folder.jpg` / `poster.webp`）→ 归档首图 Range 提取 → 编码为 `300px WebP` 写入统一 `ThumbDiskCache`，列表按 `LazyGridState` 可见区域 LIFO 优先队列调度。

---

## 3. UI 架构与“Ink Editorial OLED”样式设计规范

### 3.1 标杆借鉴与美学升级

融合 **Mihon / Kotatsu / Panels / Infuse / Material Files** 优秀范式与项目既有 **True-Black + Pixel-Block** 视觉灵魂：

* **色彩与层级（扩展 `core/ui/Ink.kt`）**：
  * 纯黑底 `Canvas = #000000` + 三阶平阶灰面（`#0D0D0D` / `#161616` / `#202020`）+ **`1dp Hairline`（`white @ 9%`）** 替代厚重投影；
  * 克制语义状态色：`SignalOnline = #34D399`、`SignalCaching = #60A5FA`、`SignalOfflineReady = #A78BFA`、`SignalWarning = #FBBF24`、`Alarm = #FF6B5B`；
  * **Ambient Cover Glow**：首页“继续阅读”Hero 卡片与详情页顶部提取封面主色做 `alpha = 0.16` 径向极柔和渐变羽化到 `#000000`。
* **排版与动效**：
  * 所有页码、文件大小、网速、日期强制启用 OpenType 等宽数字 `fontFeatureSettings = "tnum"`；
  * 封面加载 `180ms` 淡入；低对比度暗黑 Shimmer（`#141414 ↔ #1F1F1F`）；差异化 Haptics。
* **彻底消灭 `:feature:remote` 视觉割裂**：
  * 在 `:core:ui` 提炼统一组件：`AbsxBookCard`、`AbsxBookRow`、`AbsxFolderCard`、`AbsxHeroContinueCarousel`、`AbsxShimmerPlaceholder`、`AbsxNetworkRatePill`；
  * 单张封面状态细粒度订阅，杜绝更新全局 `Map` 导致整屏 Grid 重组。

### 3.2 核心页面规范

1. **统一混合首页**：底部悬浮胶囊（平板切左侧 `NavigationRail`）为 `SHELF` · `NAS` · `RECENT` · `SAVED`。顶部 Pixel-Block 标题 + 搜索/打开文件/设置；沉浸式继续阅读 Hero 轮播（本地与 SMB 混排）；横向 Source Filter Chips（`全部` / `本地` / 各已挂载 NAS / `离线可用`）；无边距 `2:3` 封面墙（贴底 `2dp` 进度条 + 格式胶囊 + 离线微点）。
2. **NAS 中心与零配置发现**：顶部已保存服务器卡片（在线绿点 + 实测延迟 + 挂载管理），下方局域网雷达发现列表；添加表单支持账号/Guest 分段切换、局域网极速模式与强加密对比说明、连接后可视化选择多个共享目录挂载进书架。
3. **美化后 SMB 文件浏览器**：`PageHeader` + 吸顶毛玻璃面包屑 + 按**修改时间/名称/大小**排序 + 散图文件夹自动识别行动横幅（`检测到 N 张图片 · 作为漫画阅读`）+ 长按多选浮动底栏（一键离线/挂载/标已读）+ Stale-While-Revalidate 目录快照秒开。
4. **120Hz 沉浸阅读器 Chrome**：顶部悬浮透明栏 + 缓冲期实时速率微胶囊（`84.2 MB/s · +8页`，满缓冲自动淡出）；拖动 Seek Slider 浮现目标页缩略图预览卡片；智能双页跨页识别/自动切分；亮度/极暗/HUD 开关持久化到 DataStore；优雅分级网络错误页（区分断网/休眠/密码失效/权限拒绝/损坏并提供一键操作）。

---

## 4. 面向 AI Agent 的四层确定性验收与 UI 视觉验收

### 4.1 四层门禁体系

* **L1 单元与契约测试**：Rust `cargo test`（缓存并发、Bitset、ZIP64）、Kotlin JVM 单测、Room Migration 与 Schema 检查。
* **L2 真实 Samba 端到端集成**：Linux Runner 启动真实 `smbd`（配置 SMB 3.1.1 加密共享 + SMB 2.1/3.0 非加密共享 + Guest 共享），验证 7 类格式真实流式读取、200 文件认证次数 = 1、中途重启 `smbd` 断连恢复与吞吐基准。
* **L3 性能与内存安全**：Rust `clippy -D warnings` + C/JNI ASan/UBSan 零告警；APK 体积红线；Macrobenchmark 翻页 P99 < 8.3ms / PSS ≤ 150MB。
* **L4 UI 视觉与无障碍验收（三道防线）**：
  1. **Roborazzi 无头 JVM 像素快照回归**（零模拟器，Robolectric RNG 渲染 Compose）：覆盖 `Library` / `ServerList` / `ServerForm` / `Browse` / `Reader` 核心状态 × `{Phone TrueBlack, Phone Light, SmallPhone 1.5xFont RTL, Tablet Landscape}` 矩阵，Diff 红线 < `0.1%`；
  2. **程序化布局与无障碍断言（`assertUiHealth()`）**：可点击项 ≥ `48dp`、无缺失 `contentDescription`、同容器文本边界盒零交叠、禁止硬编码颜色与文案；
  3. **AI Visual QA Rubric**：Agent 提交 UI PR 前必须审阅生成的 Roborazzi PNG，逐项核验纯黑 OLED 层级、2:3 封面对齐与遮罩对比度、长文件名省略与等宽数字对齐、悬浮栏防遮挡、Local/Remote 视觉一致性。

### 4.2 防作弊一键验收工具（`tools/verify-pr.py`）

执行 `python3 tools/verify-pr.py --milestone <m0|m1|m2|m3>`，输出结构化 `verification-report.json`；若检测到未声明 `[update-screenshots]` 的黄金截图覆写、删减断言或放宽阈值，自动标红阻断。

---

## 5. GitHub Actions CI/CD 升级蓝图

在现有 `.github/workflows/ci.yml` 基础上并行扩展为 6 个门禁 Job，并新增 `.github/workflows/update-goldens.yml`（云端统一下发 Roborazzi 黄金截图，消除跨 OS 字体差异）：

1. **`hygiene`**：保留冲突标记/文案/翻译/Schema/防删模块检查，新增 **`tools/check-licenses.py`**（严格拦截 GPL/LGPL/AGPL）。
2. **`corpus`**：保留恶意压缩包可复现语料校验。
3. **`rust-native`**：`cargo fmt --check`、`cargo clippy -D warnings`、`cargo test --workspace` + `aarch64-linux-android` 交叉编译校验（配 `Swatinem/rust-cache`）。
4. **`smb-e2e`**：Runner 安装并启动真实 `smbd`（通过 `tools/setup-ci-samba.py` 生成测试共享与 7 类格式语料），跑真实 SMB2/3 端到端集成、连接复用与吞吐测试。
5. **`visual-regression`**：执行 `./gradlew --continue verifyRoborazziDebug`，失败时上传 `*_compare.png` 并通过 PR Sticky Comment 贴出差异对比图。
6. **`android`**：保留 `detekt` SARIF、`lintRelease`、JVM 单测、`:app:assembleRelease` 与 APK 体积报告，并增加 NDK `FetchContent` 产物缓存提速。

---

## 6. 分阶段实施路线图

| 阶段 | 核心交付物 | 退出验收门禁 |
|---|---|---|
| **Milestone 0：验收与 CI 底座** | 接入 Roborazzi 视觉框架与基线截图、`tools/check-licenses.py`、`tools/setup-ci-samba.py`、`tools/verify-pr.py`、升级 `.github/workflows/ci.yml` & `update-goldens.yml` | CI 全绿；Samba E2E 与视觉快照稳定可复现 |
| **Milestone 1：P0 止血与快赢** | SMB 连接池与句柄复用、封面接入 `ThumbDiskCache` + 视口 LIFO 队列、局域网非强加密默认与 Guest 登录、`lastModified` 排序、散图文件夹支持、亮度/HUD 持久化 | 200 文件测试认证数 = 1；二次加载封面网络读 = 0；无 OOM |
| **Milestone 2：Rust VFS 与 `:pdfworker` 颠覆** | 落地 `native/absx-vfs`（Rust SMB2/3 Pipelining + `SparseBlockCache` + ZIP64/EPUB/散图）、`libarchive` 回调流打通 CBR/CB7/CBT、双层解耦预取、独立 `:pdfworker` 进程与 PDF 真矢量缩放 | 7 类格式真实 SMB 端到端 100% 通过；Rust Clippy & C ASan 零告警；吞吐达标 |
| **Milestone 3：Ink Editorial OLED 美化与统一书架** | `:core:ui` 共享原子组件、统一混合书架与 Hero Carousel、Room vNext 增量扫描、mDNS/WS-Discovery 发现页、全面美化 `BrowseScreen` & `ReaderChrome`、接通 `:remote:offline` | 全套 Roborazzi 黄金图通过 + AI Visual QA Rubric 达标 + 无障碍零告警 |
