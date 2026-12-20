# ADR-0001: SMB2/3 传输引擎裁决（SMBJ Async+GCM vs Rust `smb-rs`）

- **状态**：已裁决（Accepted）
- **日期**：2026-12-20
- **关联蓝图**：[docs/architecture-smb-next.md](../architecture-smb-next.md)（§0 决策 1）、[docs/implementation-plan-smb-next.md](../implementation-plan-smb-next.md)（Spike Gate）
- **决策结果**：**采纳方案 `S-A`（固化 `SMBJ` + `HybridAndroidSecurityProvider` 硬件 `AES-128-GCM` + 零反射 `Session.send(SMB2ReadRequest)` 32-Credit 异步流水线），正式跳过 `Milestone 2c`（Rust `absx-smb`）**；保留纯 Rust 标准库零依赖的 `native/absx-vfs`（`absx-cache` / `absx-container` / `absx-vfs-capi`）统一服务 SMB / FTP / Cloud。

---

## 1. 定量对比实测汇总

实验环境：`JDK 21.0.13.1`、`rustc 1.98.1`、`cargo-ndk` + Android NDK `28.2.13676358`（API 33 `aarch64-linux-android`）、Intel i5-13600K（AES-NI/VAES）。

| 对比维度 | `S-A`：`smbj-0.15.0` + `HybridAndroidSecurityProvider` + `Session.send(SMB2ReadRequest)` | `S-B`：`smb 0.13.0` (`smb-rs`, MIT, `minimal` features) | 门禁要求与判定 |
|---|---|---|---|
| **100 MiB `AES-128-GCM` 解密吞吐（1 MiB 块）** | **`3,910.2 MB/s`**（较纯软 BC `157.0 MB/s` 提速 **24.9×**） | **`4,947.5 MB/s`**（`opt-level=3`）；但全局 `opt-level="z"` 下骤降至 **`129.5 MB/s`（下降 37×）** | 两者均超过千兆/Wi-Fi 6 带宽 30× 以上，加密已非瓶颈 |
| **32-Credit 异步流水线（5 ms RTT, 5 MiB 单页）** | **`5.2 ~ 6.3 ms`**（公开 API `Session.send(SMB2ReadRequest)`，最大 `512 / 16 = 32` 个 1 MiB 并发槽，零反射） | 支持（`File::read_block` + `credits_backlog = 32`） | 能力持平，均能打满局域网带宽 |
| **Android `arm64-v8a` Stripped `.so` 体积增量** | **`0 B`**（复用已有 `smbj-0.15.0`） | **`3.26 MiB`**（`3,419,872 B`，即便开启 `opt-level="z" + fat LTO + strip`） | 红线 `≤ 1.6 MiB` → **`S-B` 超标 2.04× FAIL** |
| **传递依赖许可证与成熟度** | Apache-2.0 / MIT / BSD，稳定版无 RC 依赖 | 247 个 arm64 crate **0 GPL/LGPL/AGPL**，但无条件拉入 `sspi` → 预发布 RC 依赖 `picky 7.0.0-rc.27`、`rsa 0.10.0-rc.18` | 许可均过关，成熟度 `S-A` 胜出 |
| **Guest / 匿名共享支持** | 已在 M1 完整支持并通过单测（`AuthenticationContext.guest()`） | 存在上游已知 TODO（`src/session/setup.rs:135`: 首包直接 `STATUS_SUCCESS` 的匿名服务端未支持） | `S-A` 胜出 |
| **既有加固不变量覆盖** | `SmbSessionPool` + `AUTH_LATCH` + `baselineSize` 已完成并有 97 项单测 | 需完整重写外层连接池、锁存、句柄 LRU 16 与原始 `u32` NTStatus 映射 | `S-A` 胜出 |

---

## 2. 裁决理由

1. **未达 `≥ 30%` 端到端净胜门槛**：接入 `HybridAndroidSecurityProvider` 与 `Session.send(SMB2ReadRequest)` 后，SMBJ 的加密吞吐（~3.9 GB/s，移动端 Conscrypt 保守折算仍达 500~1500 MB/s）与 32-Credit 并发流水线已彻底移除软件加密与串行 RTT 瓶颈，端到端吞吐上限由 Wi-Fi 6 空口与 NAS 磁盘决定，`smb-rs` 无法在局域网实测中提供 ≥ 30% 净胜。
2. **体积红线与供应链风险**：`smb 0.13.0` 即便关闭 `kerberos`/`quic`/`rdma`/`compress`，仍因无条件依赖 `sspi` 拉入 ASN.1/X.509/RSA 大整数栈，导致单 `arm64-v8a` `.so` 增重 **`3.26 MiB`**（远超 `1.6 MiB` 预算，且尚未计入 VFS/JNI 自身），同时引入预发布 RC 加密 crate。
3. **极简可维护性（Ponytail 原则）**：固化 `S-A` 避免长期双协议栈维护与 Feature Flag 复杂度，同时保持 `native/absx-vfs`（纯 Rust 标准库零外部 crate）体积极小、崩溃安全并统一赋能 SMB / FTP / Cloud。

---

## 3. 后续行动与重评触发条件

- **立即生效**：将 [docs/implementation-plan-smb-next.md](../implementation-plan-smb-next.md) 中的 `Milestone 2c` 标记为 `SKIPPED`；在后续优化中可将 `S-A` 验证的 `Session.send(SMB2ReadRequest)` 零反射异步流水线按需合入 `SmbjTransport`（并直接接管 `response.getData()` 将加密路径拷贝从 4 次降至 3 次）。
- **重评触发条件**：仅当未来真机 Macrobenchmark 实测证明 `SMB2ReadResponse` 每 1 MiB 新分配数组引发的 ART GC 暂停导致翻页 P99 > `8.3 ms`，**且** `smb-rs` 上游提供可裁剪 NTLM-only（剥离 `picky`/`rsa` RC 依赖，单 ABI `.so ≤ 1.6 MiB`）的稳定版时，再重启本 ADR 评估。
