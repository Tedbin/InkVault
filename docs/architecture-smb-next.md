# Absolutex 下一代高性能远程/SMB 架构、Ink Editorial OLED v2 与自动化验收/CI 蓝图

> **状态**：v2 架构与工程实施规格已定稿（完成二轮全仓代码校准，按修订后 Milestone 分阶段编码实施）。  
> **目标**：以“高性能 SMB 局域网阅读”为核心场景并兼顾 `:remote:ftp` / `:remote:cloud` 统一演进，系统性解决连接复用、封面缓存、安全与吞吐平衡、全格式流式兼容、PDF 锁外并发与矢量缩放、混合书架统一存储、Ink Editorial OLED v2 视觉升级以及确定性 CI 门禁问题。

---

## 0. 已锁定核心架构决策（v2）

1. **SMB 传输引擎演进（Spike 门禁制 + 后端无关 VFS）**：
   * 先行落地**后端无关统一块缓存与会话池**，确保 `:remote:smb`、`:remote:ftp`、`:remote:cloud` 共享同一套多格式流式与缓存管线（杜绝架构分叉）。
   * 设立 **1~2 周定量对比 Spike（输出 `docs/adr/` 裁决记录）**：在同一台真机与同一台 NAS 上对比 **① 现状 `SMBJ` 基线**、**② `SMBJ` `readAsync` 多 Credit 流水线 + Conscrypt 硬件 `AES-GCM` 混合 `SecurityProvider`**、**③ 基于纯 Rust `smb-rs`（MIT，`tokio` + ARMv8 `+aes,+pmull`，零 GPL/LGPL/AGPL）原型**。
   * **准入与回退规则**：仅当方案 ③ 较方案 ② 净吞吐或首屏延迟领先 **≥ 30%** 时合入 Rust `absx-smb`（Milestone 2c），且至少保留一个发布周期的 Feature Flag 回退至 `SMBJ`；无论采用哪一后端，必须 100% 继承现有 [SmbjTransport.kt](../remote/smb/src/main/kotlin/com/absolutex/remote/smb/SmbjTransport.kt) 的**认证失败锁存（防 NAS 自动封禁 IP / 锁号）**、**读中文件被替换 `baselineSize` fail-closed 校验**与**密码内存清零**三大安全不变量。
2. **默认安全基线（硬件 `AES-128-GCM` 默认开启 + 旧设备兼容开关）**：
   * 默认保持 **SMB 3.1.1 硬件加速 `AES-128-GCM` 加密开启**（AEAD 单次完成加密与完整性校验，免除独立 `AES-CMAC` 签名，在 `minSdk = 33` Android 13 设备上既不倒退 [SmbConfigFactory.kt](../remote/smb/src/main/kotlin/com/absolutex/remote/smb/SmbConfigFactory.kt) 的防篡改基线，又比纯软 BouncyCastle `AES-CMAC` 更快）。
   * 单服务器提供显式**“旧 NAS / 弱算力路由器兼容减负模式”**（允许降级为仅签名或 SMB 2.1 无加密，并在表单标明局域网明文风险），同时完整支持 **Guest / 匿名共享**。
3. **PDF 锁外并发与真矢量缩放（`FPDFAvail` 主路径 + `:pdfworker` 备选预案）**：
   * **主路径**：通过 PDFium 原生 **`FPDFAvail_*`（`FX_DOWNLOADHINTS`）** 将远程字节拉取彻底移出 `g_pdfium` 互斥锁外；结合 **`FPDF_RenderPageBitmap_Start`（`IFSDK_PAUSE`）** 实现可见页对缩略图任务的可抢占渐进渲染；并将 [PdfPageImage.kt](../feature/reader/src/main/kotlin/com/absolutex/feature/reader/PdfPageImage.kt) 的动态视口倍率瓦片与 [MemoryBudget.kt](../core/decode/src/main/kotlin/com/absolutex/core/decode/MemoryBudget.kt) 虚拟像素计费解耦（`PrefetchEngine` 仅按 Base Layer 计费，高倍瓦片归入 `TileCache`）。
   * **备选预案**：独立 `:pdfworker` 子进程仅在主路径实测缩略图仍引发掉帧时按需启用；若启用，**严禁子进程私建第二套 SMB 连接池**，必须经主进程 VFS 文件描述符/共享内存读取已落盘块。
4. **混合书架存储归属（DataStore → Room v10 整体事务迁移）**：
   * 将原分散于 DataStore 的本地目录（`StorageLocations`）与远端服务器配置元数据（`RemoteServers`，**密码与 Token 仍严格留存 Android Keystore `SyncSecrets`**）一次性平滑迁移至 `:core:data` 的 `AbsolutexDatabase` v10，统一通过外键级联、事务快照与 **Scan Safety（断网/NAS 休眠绝不误删书架收藏与入库时间）** 管理；离线下载前后保持单一逻辑 `bookId` / `library_book.path`，底层透明路由至本地离线副本。
5. **修订视觉设计宣言（Ink Editorial OLED v2）**：
   * 正式修订 [Ink.kt](../core/ui/Ink.kt) 的纯单色宣言：保留 `#000000` True-Black 纯黑底、平阶灰面与 `1dp Hairline` 无投影骨架作为绝对主视觉；**准入克制语义状态微色**（在线/缓存中/离线就绪/警告/告警）与静态头图 **Ambient Cover Glow**；**禁用实时毛玻璃 `Modifier.blur()`**（改用高不透明纯黑实底 `#E6000000` + `1dp Hairline`），兼顾 120Hz 单通道渲染性能与 Roborazzi 跨平台像素级确定性。

---

## 1. 目标与问题映射总览

| 问题域 | 现有代码瓶颈 | 目标架构解法（v2） | 确定性验收红线 |
|---|---|---|---|
| **跨书/封面连接风暴** | [TransportCoverFetcher.kt](../remote/core/src/main/kotlin/com/absolutex/remote/core/TransportCoverFetcher.kt) 每抓一本书新建并销毁 `SmbjTransport`；200 本封面 = 200 次握手 | 全局 `ServerId + Share` 级 `SmbSessionPool` 连接/Tree/句柄复用 + 前台活跃保活 + 认证失败锁存 | 浏览 200 本书目录，TCP/SMB 认证次数 ≤ **`MAX_SESSIONS_PER_HOST`（单通道 1 / 双通道 2）** |
| **封面无磁盘缓存与重组抖动** | 封面 `ByteArray` 堆在 `BrowseViewModel` 内存 `Map`，切目录清空；`:core:thumbnails` 已建成却未接线 | 复用并扩展 `ThumbnailPipeline`（`64 MiB` L1 + WebP L2）+ 视口 **LIFO 栈调度** + 伴生封面优先/归档首图即停 | 二次进目录封面磁盘命中率 > **99%**，网络读取 = **0**；L1 峰值 ≤ **64 MiB** |
| **SMB 软加密与串行读** | `SMBJ` 默认走纯软 `BCSecurityProvider`；单请求同步读，缺少多 Credit 异步流水线 | SMB 3.1.1 硬件 `AES-128-GCM`（Conscrypt 混合 Provider / Spike 裁决 `smb-rs`）+ 多 Credit 异步并发读 | 真机千兆/Wi-Fi 6 单文件吞吐 ≥ **60 MB/s**；单页(5MB)拉取 < **120 ms** |
| **远程格式残缺与 RAR/TAR 读放大** | 仅支持非 ZIP64 CBZ 与 PDF；RAR/TAR 无中央目录，若按 512 KiB 块全扫 Header 会产生 200 次串行 RTT 与 100 MiB 读放大 | 掉电安全 `SparseBlockCache` + `32~64 KiB` 小块头探测 + `(ordinal -> offset)` 索引持久化 + 漫画 EPUB 按需读 / 文本 EPUB 整包缓存打开 | CBZ / ZIP64 / CBR(4&5) / CB7 / CBT / PDF / EPUB / 散图目录 **100% 远程直开**；Solid 包度量 **TTFP（首页可见时间）** |
| **预取屏障耦合与内存红线失真** | 远程无字节预取；`PrefetchEngine.prefetchWindow` 存在整窗等待屏障；硬编码预算与 `MemoryBudget` 冲突 | 无屏障后台网络预拉（写 L2）+ 复用 `MemoryBudget`（15% RAM，256 MiB~4 GiB）解码预取隔离 | 真机连续翻页 P99 帧耗时 < **8.3 ms**；非图形堆 ≤ **128 MB**（翻 200 页零单调泄漏） |
| **PDF 全局锁阻塞与深倍缩放变糊** | `g_pdfium` 持锁跨 JNI 同步网络读；`PdfPageImage` 固定 `300 DPI` 虚拟网格，>4× 放大模糊 | `FPDFAvail_*` 锁外分段拉取 + `IFSDK_PAUSE` 可抢占渐进渲染 + 动态倍率桶与 Base Layer 计费解耦 | 远程 PDF 4×~16× 缩放瓦片按实时视口 `scale × density` 矢量直出（误差 ≤ 1 px）；缩略图不卡主画布 |
| **UI 割裂与数据层双写风险** | `:feature:remote` 简陋默认 M3；目录/服务器散落 DataStore；无修改时间、Guest 登录与离线透明路由 | **Ink Editorial OLED v2** 共享原子组件；Room v10 统一挂载/服务器/快照/离线表 + Scan Safety 防误删 | Roborazzi 视觉快照 Diff < **0.1%**；程序化 `assertUiHealth()` 无障碍/热区 100% 合规 |

---

## 2. 核心技术架构与工程规格

### 2.1 分层模块与渐进式 VFS 布局

清理重复的 `SmbStreamingSource` / `CoreComicSource` 冗余实现，打通 `:remote:offline` 与 `:core:thumbnails`。Native 层采用**后端无关 VFS C-ABI**，既可对接 JVM `RangeTransport`（立即赋能 SMBJ / FTP / Cloud），也可无缝挂载 Spike 胜出后的纯 Rust `absx-smb`（Host Linux 可脱离 Android SDK 独立 `cargo test`）：

```text
native/absx-vfs/                # 独立 Native/Rust Workspace (Host Linux 可直跑单测与 Samba E2E)
├── Cargo.toml                  # Workspace root (resolver = "2"; release 开启 fat LTO / strip / abort)
└── crates/
    ├── absx-cache/             # 掉电安全 SparseBlockCache (L1 RAM + L2 Sparse File + 校验持久化 Bitset)
    ├── absx-container/         # ZIP/ZIP64/ZipCrypto 中央目录解析 + 归档 Header 偏移索引持久化
    ├── absx-smb/               # [经 Spike 门禁准入] 基于 smb-rs (MIT) 的异步 Multi-Credit SessionPool
    ├── absx-vfs-capi/          # 后端无关 C-ABI (同时支持 Native Transport 与 JVM RangeTransport 适配器)
    └── absx-vfs-jni/           # 粗粒度 JNI 桥接与 Cargo-NDK 导出
core/vfs/                       # Android Library: 统一 VFS 封装、SessionPool 管理与 Feature Flag 路由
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

    subgraph DomainAndData["业务、缓存与渲染调度层"]
        CoreUI[":core:ui (Ink Editorial OLED v2 设计系统与共享原子组件)"]
        Data[":core:data (Room v10: 统一服务器/挂载点/书籍/目录快照/离线表)"]
        Thumb[":core:thumbnails (扩展既有 ThumbnailPipeline: 64MB L1 + WebP L2 + LIFO 队列)"]
        Decode[":core:decode (MemoryBudget 动态预算 + 无屏障双层预取 + TileCache)"]
        GPU[":core:gpu (AGSL RuntimeShader / 智能裁边 / 自动背景)"]
    end

    subgraph VfsAndSources["统一流式引擎 (:core:vfs + :remote:* + :source:*)"]
        VFS["Unified VFS (AbsxStream C-ABI + SparseBlockCache)"]
        Transports["传输后端: SMB Pool (SMBJ Async ⇄ Rust smb-rs) / FTP / Cloud / Offline Local"]
        Archive["libarchive (小块头探测 + 偏移检查点索引) + ZIP64 + 漫画/文本 EPUB + 散图目录"]
        Pdf["PDFium (FPDFAvail 锁外拉块 + IFSDK_PAUSE 可抢占渐进渲染 + 动态倍率瓦片)"]
    end

    App --> Lib & Rem & Rdr & Set
    Lib & Rem & Rdr & Set --> CoreUI
    Lib & Rem & Set --> Data
    Lib & Rem --> Thumb
    Rdr --> Decode & GPU & Thumb & Data
    Decode & Thumb --> VFS
    VFS --> Transports & Archive & Pdf
```

### 2.2 SMB2/3 连接池、硬件加密与局域网发现规格

* **许可证与体积红线**：全部新增依赖严格限定 `Apache-2.0` / `MIT` / `BSD-3-Clause`。若引入 Rust 产物，Cargo `[profile.release]` 必须固定 `lto = "fat"`、`codegen-units = 1`、`panic = "abort"`、`strip = "symbols"`，单 `arm64-v8a` `.so` 增量控制在 **≤ 1.6 MiB**，同步更新 `tools/check-apk-size.py` 基线。
* **持久化连接池（`SmbSessionPool`）与安全不变量**：
  * 按 `(serverId, share)` 维度全局复用：`MAX_SESSIONS_PER_HOST = 2`（1 条前台阅读高优通道 + 1 条目录/封面元数据通道；支持单会话多路复用配置），`MAX_OPEN_HANDLES_PER_SHARE = 16`（LRU 释放）；
  * `MAX_IN_FLIGHT_CREDITS = 32`，大块顺序/预取读请求 `1 MiB`（动态对齐服务端协商 `MaxReadSize`），头部探测短读按需 `32~64 KiB`；
  * **前台感知保活（NAS 休眠友好）**：仅在 App 处于前台且存在活跃浏览/阅读会话时启用 `ECHO_KEEPALIVE_SECS = 45`；退至后台或息屏超 60s 主动优雅释放空闲句柄与连接，绝不阻止用户 HDD NAS 休眠，亦不造成手机后台 Wi-Fi 唤醒耗电；
  * **继承既有加固不变量**：① 认证失败立即锁存（`AUTH_LATCH`），在用户修改密码前拒绝后台封面/预取协程重复重试，严防触发 Synology / AD 账户锁定；② 断线重连重开句柄时复核 `baselineSize`，文件被服务端中途替换立即 `TransportPermanentException` fail-closed；③ `ConnectivityManager` 网络切换触发 `invalidatePool(serverId)`；④ 密钥 `CharArray` / buffer 用毕即时清零。
* **安全默认策略与认证扩展**：
  * **默认开启 SMB 3.1.1 硬件 `AES-128-GCM` 加密**（JVM 侧通过自定义混合 `SecurityProvider` 将 `AES/GCM/NoPadding` 与 API 34+ `AESCMAC` 路由至 Android Conscrypt/BoringSSL，仅 `MD4` / `AES-CCM` / API 33 `CMAC` 回退 BouncyCastle；Rust 侧启用 `+aes,+pmull,+neon`）；
  * **单服务器“兼容减负模式”**：供老旧 SMB 2.1 设备或弱算力路由器 USB 共享显式降级为“仅签名”或“不加密”，UI 明确提示公共 Wi-Fi 风险；
  * 完整支持 **Guest / 空密码匿名登录**；提取 `FileIdBothDirectoryInformation.lastWriteTime` 补齐 `SmbEntry.lastModifiedMs`。
* **局域网零配置发现（`LanSmbDiscovery`）**：
  * 仅在用户进入“添加/发现服务器”页面时按需启动 `NsdManager`（mDNS `_smb._tcp.`）+ 受控周期的 UDP 3702 WS-Discovery（及时释放 `MulticastLock`）+ 当前 `/24` 私有子网 445 端口限流探活（兼容 Android 16+ 本地网络权限演进）。

### 2.3 后端无关 VFS C-ABI 与掉电安全 Sparse Block Cache（`absx-cache`）

```c
// include/absx_vfs.h — 供 libarchive 与 PDFium FPDFAvail 零拷贝直连，底层可挂 Native SMB 或 JVM RangeTransport
typedef struct AbsxStream AbsxStream;

typedef enum {
    ABSX_PRIO_VISIBLE  = 0,  // 当前可见页 / FPDFAvail 急需段：最高优先级，抢占带宽
    ABSX_PRIO_HEADER   = 1,  // 容器目录 / 内联 Header 短读：32~64 KiB 细粒度直通，防 512 KiB 读放大
    ABSX_PRIO_PREFETCH = 2,  // 后台预取窗口：512 KiB~1 MiB 流水线批量拉取
    ABSX_PRIO_COVER    = 3,  // 书架封面提取：最低优先级，翻页或滑出视口随时取消
} AbsxPriority;

int64_t absx_stream_pread_exact(
    AbsxStream *stream,
    uint64_t offset,
    uint8_t *dst,
    size_t len,
    AbsxPriority prio
);
bool absx_stream_is_range_cached(const AbsxStream *stream, uint64_t offset, size_t len);
void absx_stream_prefetch_hint(AbsxStream *stream, uint64_t offset, size_t len);
void absx_stream_cancel_prefetch(AbsxStream *stream);
```

* **二级块缓存与崩溃一致性契约（严防稀疏空洞静默 `0x00` 损坏）**：
  * **双粒度协同**：数据块 `BLOCK_SIZE = 512 KiB`（适配顺序页数据与离线拼装）；`ABSX_PRIO_HEADER` 短读若未命中已缓存块，支持 `32~64 KiB` 直通读入 L1 小块缓存，避免在 RAR/TAR 上造成 5000 倍读放大。
  * **L1 RAM Ring**：`32 MiB` Native 内存（16 分片锁 + Single-Flight 条件变量，零 JVM GC 压力；一旦接入，替代远程路径上旧的每书独立 `32 MiB` JVM `BlockCache` 与 `CoreComicSource.pageCache`，杜绝双倍缓存叠加）。
  * **L2 Disk Sparse File**：位于 `<cacheDir>/vfs-blocks/<sha256(serverId+path+size+mtime)>.sparse` 与 `.bits`。
    * **掉电/LMK 安全铁律**：**严禁使用裸 `mmap` 直接读写持久化 `.bits`**（防止内核先刷 `.bits` 脏页而 `.sparse` 仍为空洞，导致重启后 `pread` 静默读出全 `0x00` 毒化数据）。必须在内存中维护 `ready_bits`（供当次进程内立即可读），后台按窗口对 `.sparse` 执行 `fdatasync` 成功后，再以带 Magic + Version + 文件长度/mtime 校验 + CRC32C 的原子替换/双槽提交更新磁盘 `.bits`。
    * **真实物理配额统计**：默认预算 `1 GiB`（设置可调 `512 MiB ~ 4 GiB`）。**严禁按 `File.length()`（逻辑 `st_size`）统计配额**，必须按 `popcount(ready_bits) * BLOCK_SIZE`（或 `stat.st_blocks * 512`）计量真实占用并执行书籍级 LRU 淘汰。
  * **与 `:remote:offline` 一体化转正**：离线下载器读取 L2 已持久化位图，仅拉取缺失块；全部块写满后依次执行 **`fdatasync(.sparse)` → 校验全部位满与文件总长 → 原子 `rename` 移入 `filesDir/offline/`**。若该书正处于打开阅读态，VFS 层通过引用计数或重绑 fd 无缝平滑切换，且逻辑 `bookId` 保持不变。

### 2.4 全格式流式管线（按容器物理结构差异化设计）

1. **CBZ / ZIP / ZIP64 / ZipCrypto**：
   * 原生解析尾端 EOCD / ZIP64 EOCD Locator 与 Central Directory，将目录表持久化至本地元数据缓存；通过偏移预测 + `64 KiB` 头部裕量合并读取 Local Header 与压缩页载荷，实现每页 **1 RTT**。ZipCrypto 支持密码流式解密（UI 仅作兼容打开，不标榜强加密安全）。
2. **CB7（7-Zip Non-Solid & Solid）**：
   * 7z 具备尾端 `NextHeader` 集中目录，开书仅需首尾两次读取即可秒列全书页表；
   * Non-Solid 7z 按文件夹/块偏移直接 Range Read；Solid 7z 沿用并对接现有 [SolidSession.kt](../source/libarchive/src/main/kotlin/com/absolutex/source/libarchive/SolidSession.kt) 单遍后台顺序流式解压落盘机制，边下边看，以 **TTFP（首页可见时间）** 作为核心体验指标。
3. **CBR（RAR4/5）与 CBT（TAR）——消除无中央目录格式的串行扫描风暴**：
   * RAR 与 TAR 的条目头内联散布于全书各数据块之间，不可直接套用现有 `archive_jni.c` 全书扫完才开书、且每次 `openPage` 从偏移 `0` 重扫的本地逻辑；
   * **三项专门优化**：
     1. **封面首图即停**：无伴生封面时，`libarchive` 回调流读到**第 1 个合法图片条目（ordinal 0）**提取完立即中止，单本书封面网络读取控制在 `< 512 KiB`；
     2. **渐进式开书 + 偏移检查点索引持久化**：开书时走 `ABSX_PRIO_HEADER` 小块读，解析出前 `8` 页即刻放行渲染首屏，后台协程继续扫完全书并将 `(ordinal -> header_file_offset, pack_size, is_solid)` 持久化至本地索引文件；二次打开 **0 扫描秒开**；
     3. **定点提取**：非 Solid RAR/TAR 翻页提取凭持久化偏移直接定位附近检查点，禁止每次从文件头 `0` 重走 `archive_read_next_header`。
4. **EPUB（固定版式漫画 vs 重排文本小说分治）**：
   * **漫画型 EPUB（[EpubComicSource.kt](../source/epub/src/main/kotlin/com/absolutex/source/epub/EpubComicSource.kt)）**：体积大（100~500 MB），直接复用上述 ZIP/ZIP64 Central Directory 按需拉取 `container.xml` → `.opf` → Spine HTML（几 KB）解析图片路径，再按页流式读取大图；
   * **重排文本型 EPUB（[TextEpubBook.kt](../feature/reader/src/main/kotlin/com/absolutex/feature/reader/TextEpubBook.kt)）**：体积小（通常 `0.5 ~ 15 MB`）且需支持 `BookWebView` 随机资源加载与 `TextEpubSearch` 全书全文检索，开书时直接快速拉满落入 L2/临时文件后复用现有 `TextEpubBook` 全套逻辑，不做跨 C-ABI WebView 过度工程。
5. **远程散图文件夹（`RemoteFolderComicSource`）**：
   * 目录列表检测到图片序列即呈现“作为漫画阅读”入口，复用同一 `SmbSessionPool` 多 Credit 并发预拉后续单图文件。

### 2.5 无屏障双层解耦预取与动态内存预算

* **Layer 1（Network Byte Prefetch，L2 磁盘预算默认 `1 GiB`）**：
  * 独立运行在后台网络预取协程，按阅读方向提前将未来 **8~15 页**的压缩字节通过异步流水线写入 L2 `SparseBlockCache`；
  * **严禁接入 [PrefetchEngine.kt](../core/decode/src/main/kotlin/com/absolutex/core/decode/PrefetchEngine.kt) 现有的 `prefetchWindow`（`WindowStage.ready.await()` 全窗口屏障）**，确保第 `N+1` 页字节一旦就绪即可立即解码，绝不被第 `N+15` 页的网络下载队头阻塞；翻页方向反转或拖动进度条立即调用 `absx_stream_cancel_prefetch`。
* **Layer 2（Decode & GPU Prefetch，完全复用 `MemoryBudget`）**：
  * 统一复用既有 [MemoryBudget.kt](../core/decode/src/main/kotlin/com/absolutex/core/decode/MemoryBudget.kt)（设备总 RAM 的 `15%`，范围 `256 MiB ~ 4 GiB`），与 `TileCache` 共享 `tileBytes + residentBytes <= budgetBytes` 不变量，仅对当前页邻近窗口解码为 `HardwareBitmap` 并 `prepareToDraw()` 上传纹理。
* **线程严格隔离**：网络异步 IO 池 / 磁盘落盘池 / 大核 `decodeDispatcher` / `ThumbnailDispatchers` 四池物理隔离。

### 2.6 PDF `FPDFAvail` 锁外拉块、可抢占渐进渲染与真矢量缩放

1. **`FPDFAvail_*` 彻底解除 `g_pdfium` 锁内网络 I/O**：
   * 改造 [pdfium_jni.c](../source/pdf/src/main/cpp/pdfium_jni.c) 远程打开与渲染路径：先在 **`g_pdfium` 锁外** 根据 `FPDFAvail_IsDocAvail` / `FPDFAvail_IsPageAvail` 收集的 `FX_DOWNLOADHINTS::AddSegment(offset, size)`，通过 `AbsxStream` 并发将所需 xref、对象流、字体与页面数据拉入 L1/L2 缓存；确认 `PDF_DATA_AVAIL` 后再获取 `g_pdfium` 锁纯内存极速解析渲染，持锁时间从“数百毫秒网络 RTT”降至“几毫秒纯 CPU”。
2. **`IFSDK_PAUSE` 可抢占分段渲染**：
   * 缩略图与后台瓦片改用 `FPDF_RenderPageBitmap_Start` + `FPDF_RenderPage_Continue`，每渲染若干扫描线检查高优可见页队列；一旦用户翻页或缩放，主画布请求可在数毫秒内抢占锁资源，无需额外常驻子进程即可消除卡顿。
3. **动态视口真矢量倍率渲染（解耦 `MemoryBudget` 计费）**：
   * 解除 `PdfPageImage` 写死 `300 DPI` 的限制，允许 `TileGrid` / `PdfPageImage` 按实时视口缩放倍率桶（覆盖至 `16×` 深度放大，单瓦片固定 `512×512` 像素上限）调用 `PdfDocument.renderTile`；
   * 修正 `ReaderViewModel` 对矢量 PDF 页的 `pageBytesEstimate`：**仅按屏幕尺寸 Base Layer 估算预取驻留内存**，防止高 DPI 虚拟画布尺寸撑爆 `PrefetchEngine` 预算。
4. **`:pdfworker` 备选隔离预案**：
   * 若在低端核设备上实测重度矢量 PDF 缩略图仍影响帧率，再启用 `android:process=":pdfworker"` 承载后台封面/缩略图光栅化，且必须由主进程通过 Binder 传递已缓存块的只读 fd / `SharedMemory`，子进程零网络权限、零重复 SMB 会话。

### 2.7 统一混合书架数据模型（Room Schema v10 整体迁移）

> 变更在 `:core:data` 的 `AbsolutexDatabase` 升级至 **`10.json`**，通过 `tools/check-schemas.py` 与 Robolectric Room Migration 单测验证。密码与 API Token **永不入库 Room**，继续严格留存 Android Keystore（`SyncSecrets`）。

* **一次性平滑迁移（DataStore → Room v10）**：
  * 新增 `remote_server` 表（承接原 `remote_servers` DataStore 中的 `SMB` / `FTP` / `KOMGA` / `KAVITA` 非机密元数据：`id`, `kind`, `label`, `host`, `port`, `share`, `rootPath`, `username`, `isGuest`, `securityMode`, `createdAt`）；
  * 新增 `storage_location` 表（统一承接原 `appPrefs.locations` 的 `SAF` / `FILE` 目录及新增的 `SMB_MOUNT` 挂载点：`id`, `sourceType`, `uriOrPath`, `serverId` [FK `ON DELETE CASCADE`], `remoteShare`, `remotePath`, `label`, `enabled`）；首次升级启动时在单事务内幂等迁入既有 DataStore 数据并清理旧键。
* **扩展既有 `library_book` 表（保持单数表名与主键兼容）**：
  * 新增列：`sourceType` (`LOCAL` / `SMB`, 默认 `'LOCAL'`)、`locationId`、`serverId`（FK `ON DELETE SET NULL/CASCADE`）、`remotePath`、`offlineStatus` (`NONE` / `DOWNLOADING` / `READY`, 默认 `'NONE'`)；
  * **单一逻辑标识不变量**：挂载的 SMB 书籍 `library_book.path` 与 `reading_progress.bookId` / `bookmark` / `book_prefs` 始终固定为标准 `absolutex-remote://<serverId>/<encodedPath>`；即便下载为离线副本，`path` 与 `bookId` 绝不改写为 `file://`，由 `RemoteBookOpener` 查询 `offline_copy` 表在底层透明路由到本地文件，保证进度、书签、收藏与备份 100% 连续。
* **新增 `remote_dir_snapshot` 与 `offline_copy` 表**：
  * `remote_dir_snapshot(serverId, path, lastModifiedMs, entryCount, entriesBlob, syncedAtMs)`：支撑文件浏览器 Stale-While-Revalidate 秒开；注意 SMB 父目录 `lastWriteTime` 仅反映直接子项增删，深度增量扫描需按挂载树逐层比对 `lastWriteTime`；
  * `offline_copy(bookPath PRIMARY KEY, serverId, localPath, expectedSizeBytes, downloadedBytes, remoteMtimeMs, state, updatedAtMs)`。
* **SMB Scan Safety（铁律）**：
  * 延续并强化本地 SAF 的 Scan Safety——当 SMB 扫描遇到**任何网络不可达、超时、NAS 休眠、凭据失效或共享未挂载**时，**严禁执行 `LibraryDao.deleteStaleUnder`**，保留全部已入库书籍、`isFavorite` 与 `addedAt`，仅在 UI 顶部状态条温和标记该 NAS 当前离线；唯独当服务端明确返回父目录可正常列举且目标子项确已不存在，或用户主动移除挂载点时，才清理对应记录。
* **统一封面管线（扩展 `:core:thumbnails`）**：
  * 在既有 [ThumbnailPipeline.kt](../core/thumbnails/src/main/kotlin/com/absolutex/core/thumbnails/ThumbnailPipeline.kt) 上新增惰性 `load(request, fetcher: suspend () -> Bitmap)` 重载与**视口感知 LIFO 优先队列**（滑出屏幕未开始执行的任务直接出栈丢弃）；提取顺序为：同目录伴生封面（`cover.*` / `folder.*`）→ 归档首图即停提取 / PDF 首页低分渲染 → `300px` `WEBP_LOSSY` 落入 `ThumbDiskCache`。

---

## 3. UI 架构与“Ink Editorial OLED v2”设计宣言

### 3.1 设计宣言修订（扩展 `core/ui/Ink.kt`）

在坚守 **True-Black `#000000` OLED 纯黑省电基底 + 平阶灰面无阴影层级 + Pixel-Block 排版识别度** 的前提下，正式将 `Ink.kt` 从“绝对零彩色”演进为 **“克制编辑部信号美学（Ink Editorial OLED v2）”**：

* **色彩与平面层级**：
  * 纯黑画布 `Black = #000000` + 三阶深灰面（`#0D0D0D` / `#161616` / `#202020`）+ **`1dp Hairline`（`white @ 9%`）** 勾勒边界，零卡片投影；
  * **准入语义微信号色（仅限 `≤ 8dp` 状态点、胶囊描边或微字，严禁大面积铺底）**：`SignalOnline = #34D399`、`SignalCaching = #60A5FA`、`SignalOfflineReady = #A78BFA`、`SignalWarning = #FBBF24`、`Alarm = #FF6B5B`（同时搭配不同形状/线型图标，确保色觉障碍用户不依赖颜色即可分辨）；
  * **静态 Ambient Cover Glow**：仅在首页“继续阅读”Hero 卡片与书籍详情头部，从已缓存封面提取主色做 `alpha = 0.16` 径向渐变羽化至 `#000000`（列表滚动区保持纯黑零光晕；无头测试环境固定确定性采样算法）；
  * **零实时毛玻璃（No Real-Time Blur）**：所有吸顶面包屑、悬浮导航胶囊与阅读器 Chrome 统一采用 **`#E6000000`（90% 纯黑实底）+ `1dp Hairline`**，杜绝 `RenderEffect` 离屏模糊带来的 120Hz 掉帧与 Roborazzi 软渲染失真。
* **排版、动效与细粒度重组**：
  * 页码、文件大小、传输速率、修改日期强制启用等宽数字 `fontFeatureSettings = "tnum"`；
  * 在 `:core:ui` 提炼统一共享组件：`AbsxBookCard`、`AbsxBookRow`、`AbsxFolderCard`、`AbsxHeroContinueCarousel`、`AbsxShimmerPlaceholder`、`AbsxNetworkRatePill`，彻底消除 `:feature:remote` 与 `:feature:library` 的视觉割裂；
  * 每张卡片按各自 `bookKey` 独立 `produceState` / `Flow` 订阅 `ThumbnailPipeline`，**废除整屏共用 `StateFlow<Map<String, CoverState>>`**，确保单张封面解码完成仅触发该卡片局部绘制。

### 3.2 核心页面交互规范

1. **统一混合首页（Library）**：自适应导航（手机底部悬浮栏 / 平板左侧 `NavigationRail`）含 `SHELF` · `NAS` · `RECENT` · `SAVED`；顶部 Pixel-Block 标题 + 搜索/打开文件/设置；“继续阅读”Hero 卡片（本地与 SMB 混排）；横向 Source Filter Chips（`全部` / `本地` / 各已挂载 NAS / `离线可用`）；`2:3` 封面网格（贴底 `2dp` 进度条 + 格式标签 + 离线状态微标）。
2. **NAS 中心与零配置发现**：顶部已配置服务器状态卡（在线状态 + 延迟 + 挂载目录管理），下方按需扫描的局域网发现列表；添加/编辑表单支持“账号密码 / Guest 匿名”切换、默认 SMB3 硬件加密说明与“旧设备兼容减负模式”折叠开关，连接成功后可多选共享子目录一键挂载至书架。
3. **SMB 文件浏览器（Browse）**：`PageHeader` + 吸顶纯黑分隔面包屑 + 按**修改时间 / 名称 / 大小**排序 + 散图目录自动识别横幅（`检测到 N 张图片 · 作为漫画阅读`）+ 长按多选底栏（一键离线 / 挂载到书架 / 标记已读）+ 目录快照秒开与后台静默校验刷新。
4. **120Hz 沉浸阅读器 Chrome**：缓冲期顶部微胶囊显示实时速率与预取余量（`68.4 MB/s · +10页`，满缓冲自动淡出）；拖动进度条浮现缩略图预览卡；亮度/极暗/HUD 偏好持久化；分级可操作网络错误页（明确区分 Wi-Fi 断开 / NAS 休眠不可达 / 密码失效需重登 / 权限拒绝 / 归档损坏）。

---

## 4. 四层确定性自动化验收体系

### 4.1 确定性四层门禁（云端 CI 与真机基准解耦）

* **L1 单元、契约与数据迁移测试（云端必跑）**：
  * Kotlin JVM / Robolectric 单测、`Room` `v9 → v10` Migration 与 DataStore 幂等迁移测试、Scan Safety 断网防误删单测；
  * Native/Rust `cargo test`（并发缓存、掉电 `.bits` CRC 恢复、ZIP64、偏移索引）+ 针对协议与容器解析器的 **`cargo-fuzz` 语料回归**。
* **L2 真实 Samba 端到端集成（解决跨 ABI 执行死结，云端必跑）**：
  * 鉴于 Android 产物限定 `arm64-v8a`（Bionic ABI）无法在 `x86_64` glibc Linux Runner 的 JVM 中直接 `dlopen`，`smb-e2e` 采用**双轨宿主机原生架构**：
    1. 在 Linux Runner 启动真实 `smbd`（配置 SMB 3.1.1 强加密共享、SMB 2.1/3.0 非加密兼容共享、Guest 匿名共享）；
    2. 编译 **Host Target（`x86_64-unknown-linux-gnu`）** 的 `absx-vfs` 测试套件，直连宿主机 `libarchive` 与 `pdfium-linux-x64` 预编译库，对 **7 类真实格式语料**执行端到端流式读取、200 文件连接复用断言（认证数 ≤ `MAX_SESSIONS_PER_HOST`）、RAR/TAR 首图即停流量上限断言（`< 1 MiB`）与 `smbd` 重启断连恢复测试；同时在 JVM 侧跑 `SmbSessionPool` 对真实 `smbd` 的集成测试。
* **L3 静态质量、内存安全与真机性能基准**：
  * **云端硬门禁**：`detekt`、`lintRelease`、C/JNI `ASan/UBSan`（Host E2E 开启）零内存错误、Rust `clippy -D warnings`、`tools/check-apk-size.py` 体积门禁、`tools/check-strings.py` & `check-translations.py` 多语言完整性门禁；
  * **真机发布门禁（`benchmark/` Macrobenchmark，真机/自托管设备执行）**：千兆/Wi-Fi 6 吞吐 ≥ `60 MB/s`、连续翻页 P99 帧耗时 `< 8.3 ms`、翻阅 200 页后 **JVM + Native 非图形堆 ≤ `128 MB` 且零单调增长**（图形纹理缓存严格受 `MemoryBudget` 约束）。
* **L4 UI 视觉快照与程序化健康断言（云端必跑）**：
  1. **Roborazzi 无头像素回归**：覆盖 `Library` / `ServerList` / `ServerForm` / `Browse` / `ReaderChrome` 核心状态 × `{Phone TrueBlack, Phone Light, SmallPhone 1.5xFont RTL, Tablet Landscape}`，像素 Diff 红线 `< 0.1%`；
  2. **程序化布局与无障碍断言（`assertUiHealth()`）**：触控热区 `≥ 48dp`、零缺失无障碍语义、同级文本边界盒零重叠；
  3. *辅助清单（非 CI 硬阻断）*：PR 模板附带 Visual QA 自查表（核对 OLED 纯黑层级、`tnum` 数字对齐与长标题省略），不将主观 AI 评分作为确定性流水线门禁。

### 4.2 防作弊一键本地验收脚本（`tools/verify-pr.py`）

执行 `python3 tools/verify-pr.py --milestone <m0|m1|m2a|m2b|m2c|m3a|m3b>` 输出结构化 `verification-report.json`；未显式声明 `[update-screenshots]` 覆写黄金图、私自调宽阈值或跳过翻译/Schema 检查均直接判定失败。

---

## 5. GitHub Actions CI/CD 升级蓝图

在现有 [.github/workflows/ci.yml](../.github/workflows/ci.yml) 三大 Job（`hygiene` / `corpus` / `android`）基础上扩展为 6 个并行门禁 Job，并新增手工/标签触发的 `update-goldens.yml`（统一由 Linux Runner 生成黄金图消除跨 OS 字体渲染差异）：

1. **`hygiene`**：保留冲突标记、硬编码文案、多语言翻译、Room Schema、防删模块检查，新增 **`tools/check-licenses.py`**（严格拦截 GPL / LGPL / AGPL 传递依赖）。
2. **`corpus`**：保留并扩充 7 类格式与畸形包可复现测试语料校验。
3. **`native-host`**：Host `cargo fmt --check`、`cargo clippy -D warnings`、`cargo test --workspace`、Fuzz 回归语料测试及 `aarch64-linux-android` 交叉编译检查（配 `Swatinem/rust-cache`）。
4. **`smb-e2e`**：`tools/setup-ci-samba.py` 拉起真实多配置 `smbd`，执行 JVM `SmbSessionPool` E2E 与 Host `x86_64` `absx-vfs` + `libarchive` + `pdfium-linux-x64` 全 7 类格式流式读取、流量放大红线及断连恢复门禁。
5. **`visual-regression`**：运行 `./gradlew --continue verifyRoborazziDebug`，失败时上传 `*_compare.png` 差异工件。
6. **`android`**：保留 `detekt` SARIF、`lintRelease`、JVM 单测、`:app:assembleRelease` 与 `check-apk-size.py` 报告，补充 CMake `FetchContent` 预编译产物缓存加速。

---

## 6. 分阶段实施路线图（v2）

| 阶段 | 核心交付物 | 退出验收门禁 |
|---|---|---|
| **Milestone 0：CI 与验收底座** | 接入 Roborazzi 与 `assertUiHealth()` 基线、`tools/check-licenses.py`、`tools/setup-ci-samba.py`、`tools/verify-pr.py`，跑通 `ci.yml` 与 `update-goldens.yml` | CI 全绿；真实 `smbd` 容器与 Roborazzi 快照在 Linux Runner 稳定复现 |
| **Milestone 1：P0 止血与快赢** | 全局 `SmbSessionPool`（保防锁号/防替换不变量 + 前台保活）、硬件 `AES-GCM` Conscrypt 混合 Provider + 兼容开关 + Guest 登录、接线 `ThumbnailPipeline`（LIFO 栈 + 伴生封面/首图即停）、PDF 动态倍率与 `MemoryBudget` 解耦、`lastModified` 排序、远程散图目录、多语言词条同步 | 200 文件目录认证数 ≤ `MAX_SESSIONS_PER_HOST`；二次进目录封面网络读 = 0；4×~16× PDF 缩放清晰且预取正常 |
| **Spike Gate（1~2 周）：SMB 引擎定量裁决** | 同真机同 NAS 实测 `SMBJ (readAsync + Conscrypt GCM)` vs `smb-rs` 原型吞吐、CPU 占用与首屏延迟，提交 `docs/adr/0001-smb-transport-engine.md` | 数据可复现；净胜 ≥ 30% 解锁 M2c，否则固化 SMBJ 异步硬件加速版并省去冗余协议栈维护 |
| **Milestone 2a：掉电安全块缓存与全格式流式** | 落地后端无关 VFS 与掉电安全 `SparseBlockCache`（同时适配 SMB/FTP/Cloud）、ZIP64/漫画 EPUB 按需读、文本 EPUB 缓存秒开、`libarchive` 小块头探测 + 偏移索引持久化 + 渐进开书（攻克 CBR/CB7/CBT）、无屏障后台网络预取 | 7 类格式真实 `smbd` 端到端 100% 通过；RAR/TAR 封面拉取 `< 1 MiB`；掉电模拟注入零 `0x00` 损坏页 |
| **Milestone 2b：PDF `FPDFAvail` 锁外 I/O 与抢占渲染** | `pdfium_jni.c` 接入 `FPDFAvail_*` 锁外拉块与 `IFSDK_PAUSE` 可抢占渐进渲染（真机复测后按需决定是否开启备选 `:pdfworker`） | 远程大体积 PDF 拖动缩略图条不阻塞主画布翻页与缩放；C/JNI ASan 零告警 |
| **Milestone 2c（条件触发）：Rust `absx-smb` 替换** | 合入 `smb-rs` 驱动的 `absx-smb`、`cargo-fuzz` 语料、LTO 体积裁剪，提供 Feature Flag 保留 `SMBJ` 回退一版 | 吞吐 ≥ 60 MB/s；APK 增量 ≤ 1.6 MiB；异常断网/错密锁存测试 100% 对齐 |
| **Milestone 3a：Room v10 统一迁移与离线贯通** | `AbsolutexDatabase` v10（`remote_server`、`storage_location`、`library_book` 扩展、`remote_dir_snapshot`、`offline_copy`）、DataStore 一次性幂等迁移、SMB Scan Safety 防断网误删、单一 `bookId` 透明离线路由与 L2 零重复流量转正 | `v9 → v10` 迁移与幂等单测全绿；模拟 NAS 休眠/断网刷新零收藏丢失；离线前后阅读进度/书签 100% 连续 |
| **Milestone 3b：Ink Editorial OLED v2 与混合书架 UI** | 修订 `Ink.kt` v2、`:core:ui` 共享原子组件与细粒度单卡封面订阅、统一混合书架与 Hero 轮播、零配置发现页、美化文件浏览器与 120Hz 阅读器速率胶囊/分级错误页、全语种翻译补齐 | 全矩阵 Roborazzi Diff `< 0.1%`；`assertUiHealth()` 100% 通过；`hygiene` 翻译与文案门禁全绿 |
