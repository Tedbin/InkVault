//! Crash-safe L1 RAM + L2 Sparse File Block Cache for Absolutex VFS.

pub mod bitset;
pub mod crc32c;

use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Instant;

use bitset::{
    bitmap_byte_len, block_count, enforce_l2_quota, is_bit_set, load_bits_checked, popcount,
    sanitize_key, save_bits_atomic, set_bit,
};

pub const BLOCK_SIZE: usize = 512 * 1024;
pub const HEADER_SUB_BLOCK_SIZE: usize = 64 * 1024;
pub const DEFAULT_L1_BYTES: usize = 32 * 1024 * 1024;
pub const DEFAULT_L2_QUOTA_BYTES: u64 = 1024 * 1024 * 1024;
pub const L1_SHARDS: usize = 16;

/// Priority hint matching `AbsxPriority` in `native/absx-vfs/include/absx_vfs.h`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u32)]
pub enum Priority {
    Visible = 0,
    Header = 1,
    Prefetch = 2,
    Cover = 3,
}

impl Priority {
    pub fn from_raw(v: u32) -> Self {
        match v {
            0 => Priority::Visible,
            1 => Priority::Header,
            2 => Priority::Prefetch,
            _ => Priority::Cover,
        }
    }
}

/// Snapshot of cache & transfer telemetry matching `AbsxStreamMetrics`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct StreamMetrics {
    pub bytes_per_sec: u64,
    pub l1_hit_bytes: u64,
    pub l2_hit_bytes: u64,
    pub net_fetched_bytes: u64,
    pub in_flight_credits: u32,
}

/// Backend exact-range reader implemented by native SMB or JVM callback adapter.
pub trait RangeBackend: Send + Sync {
    fn read_exact(&self, offset: u64, dst: &mut [u8]) -> io::Result<()>;
}

/// Configuration for `SparseBlockCache`.
#[derive(Clone, Debug)]
pub struct CacheConfig {
    pub block_size: usize,
    pub header_sub_block_size: usize,
    pub l1_max_bytes: usize,
    pub l2_max_bytes: u64,
    pub cache_dir: Option<PathBuf>,
    pub cache_key: Option<String>,
    /// Number of newly written L2 blocks before auto-committing `.bits` (1 = commit every block).
    pub sync_interval_blocks: usize,
}

impl Default for CacheConfig {
    fn default() -> Self {
        Self {
            block_size: BLOCK_SIZE,
            header_sub_block_size: HEADER_SUB_BLOCK_SIZE,
            l1_max_bytes: DEFAULT_L1_BYTES,
            l2_max_bytes: DEFAULT_L2_QUOTA_BYTES,
            cache_dir: None,
            cache_key: None,
            sync_interval_blocks: 1,
        }
    }
}

#[derive(Clone, Copy, Debug, Hash, PartialEq, Eq)]
enum EntryKey {
    Block(u64),
    SubBlock(u64),
}

impl EntryKey {
    #[inline]
    fn shard(self) -> usize {
        let raw = match self {
            EntryKey::Block(i) => i.wrapping_mul(0x9E37_79B9_7F4A_7C15),
            EntryKey::SubBlock(i) => i.wrapping_mul(0xBF58_476D_1CE4_E5B9) ^ 0x5555_AAAA,
        };
        (raw as usize) & (L1_SHARDS - 1)
    }
}

struct L1Shard {
    entries: HashMap<EntryKey, (Arc<[u8]>, u64)>,
    used_bytes: usize,
    seq: u64,
}

impl L1Shard {
    fn new() -> Self {
        Self {
            entries: HashMap::new(),
            used_bytes: 0,
            seq: 0,
        }
    }

    fn get(&mut self, key: EntryKey) -> Option<Arc<[u8]>> {
        self.seq = self.seq.wrapping_add(1);
        let seq = self.seq;
        let entry = self.entries.get_mut(&key)?;
        entry.1 = seq;
        Some(Arc::clone(&entry.0))
    }

    fn contains(&self, key: EntryKey) -> bool {
        self.entries.contains_key(&key)
    }

    fn put(&mut self, key: EntryKey, data: Arc<[u8]>, budget: usize) {
        self.seq = self.seq.wrapping_add(1);
        let seq = self.seq;
        let new_len = data.len();
        if let Some((old, _)) = self.entries.insert(key, (data, seq)) {
            self.used_bytes = self.used_bytes.saturating_sub(old.len());
        }
        self.used_bytes = self.used_bytes.saturating_add(new_len);

        while self.used_bytes > budget && self.entries.len() > 1 {
            let oldest = self
                .entries
                .iter()
                .min_by_key(|(_, (_, s))| *s)
                .map(|(k, _)| *k);
            let Some(evict_key) = oldest else {
                break;
            };
            if evict_key == key {
                break;
            }
            if let Some((removed, _)) = self.entries.remove(&evict_key) {
                self.used_bytes = self.used_bytes.saturating_sub(removed.len());
            }
        }
    }
}

struct FlightState {
    done: bool,
    result: Result<Arc<[u8]>, String>,
}

struct Flight {
    state: Mutex<FlightState>,
    cvar: Condvar,
}

impl Flight {
    fn new() -> Self {
        Self {
            state: Mutex::new(FlightState {
                done: false,
                result: Err("in flight".to_owned()),
            }),
            cvar: Condvar::new(),
        }
    }

    fn finish(&self, result: Result<Arc<[u8]>, String>) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        st.done = true;
        st.result = result;
        self.cvar.notify_all();
    }

    fn wait(&self) -> io::Result<Arc<[u8]>> {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        while !st.done {
            st = self.cvar.wait(st).unwrap_or_else(|e| e.into_inner());
        }
        st.result.clone().map_err(io::Error::other)
    }
}

struct L2Store {
    sparse_path: PathBuf,
    bits_path: PathBuf,
    file_size: u64,
    block_size: usize,
    sync_interval_blocks: usize,
    #[cfg(unix)]
    file: File,
    #[cfg(not(unix))]
    file: Mutex<File>,
    state: Mutex<L2State>,
}

struct L2State {
    ready_bits: Vec<u8>,
    dirty_since_sync: usize,
}

impl L2Store {
    fn open(
        cache_dir: &Path,
        key: &str,
        file_size: u64,
        block_size: usize,
        sync_interval_blocks: usize,
    ) -> io::Result<Self> {
        fs::create_dir_all(cache_dir)?;
        let stem = sanitize_key(key);
        let sparse_path = cache_dir.join(format!("{stem}.sparse"));
        let bits_path = cache_dir.join(format!("{stem}.bits"));
        let num_blocks = block_count(file_size, block_size);
        let expected_bitmap_len = bitmap_byte_len(num_blocks);

        // Fail-closed: only reuse `.bits` when header, file_size, block_size, CRC32C all pass
        // AND the companion `.sparse` file exists.
        let loaded_bits = if sparse_path.exists() {
            load_bits_checked(&bits_path, block_size, file_size)
        } else {
            None
        };

        let (file, ready_bits) = if let Some(bits) = loaded_bits {
            let f = OpenOptions::new()
                .read(true)
                .write(true)
                .open(&sparse_path)?;
            (f, bits)
        } else {
            // Remove any stale/corrupt `.bits` immediately so a crash before next commit stays
            // fail-closed.
            let _ = fs::remove_file(&bits_path);
            let f = OpenOptions::new()
                .read(true)
                .write(true)
                .create(true)
                .truncate(true)
                .open(&sparse_path)?;
            f.set_len(file_size)?;
            (f, vec![0u8; expected_bitmap_len])
        };

        Ok(Self {
            sparse_path,
            bits_path,
            file_size,
            block_size,
            sync_interval_blocks: sync_interval_blocks.max(1),
            #[cfg(unix)]
            file,
            #[cfg(not(unix))]
            file: Mutex::new(file),
            state: Mutex::new(L2State {
                ready_bits,
                dirty_since_sync: 0,
            }),
        })
    }

    fn is_block_ready(&self, block_idx: usize) -> bool {
        let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        is_bit_set(&st.ready_bits, block_idx)
    }

    fn read_block(&self, block_idx: usize) -> io::Result<Option<Arc<[u8]>>> {
        if !self.is_block_ready(block_idx) {
            return Ok(None);
        }
        let offset = (block_idx as u64) * (self.block_size as u64);
        if offset >= self.file_size {
            return Ok(None);
        }
        let len = ((self.file_size - offset).min(self.block_size as u64)) as usize;
        let mut buf = vec![0u8; len];
        self.read_exact_at(offset, &mut buf)?;
        Ok(Some(Arc::from(buf)))
    }

    /// Writes a full block to `.sparse`, runs `sync_data()` (`fdatasync`) BEFORE updating the
    /// persisted `.bits` atomically (never uses bare `mmap` for `.bits`).
    fn write_block(&self, block_idx: usize, data: &[u8]) -> io::Result<()> {
        let offset = (block_idx as u64) * (self.block_size as u64);
        self.write_all_at(offset, data)?;

        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let needs_commit = {
            set_bit(&mut st.ready_bits, block_idx);
            st.dirty_since_sync += 1;
            st.dirty_since_sync >= self.sync_interval_blocks
        };
        if needs_commit {
            // Crash-safety invariant: fdatasync(.sparse) MUST succeed before `.bits` commit.
            self.sync_sparse_data()?;
            save_bits_atomic(
                &self.bits_path,
                self.block_size,
                self.file_size,
                &st.ready_bits,
            )?;
            st.dirty_since_sync = 0;
        }
        Ok(())
    }

    fn flush_bits(&self) -> io::Result<()> {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if st.dirty_since_sync == 0 {
            return Ok(());
        }
        self.sync_sparse_data()?;
        save_bits_atomic(
            &self.bits_path,
            self.block_size,
            self.file_size,
            &st.ready_bits,
        )?;
        st.dirty_since_sync = 0;
        Ok(())
    }

    fn physical_bytes(&self) -> u64 {
        let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        popcount(&st.ready_bits) * (self.block_size as u64)
    }

    #[cfg(unix)]
    fn read_exact_at(&self, offset: u64, dst: &mut [u8]) -> io::Result<()> {
        use std::os::unix::fs::FileExt;
        self.file.read_exact_at(dst, offset)
    }

    #[cfg(not(unix))]
    fn read_exact_at(&self, offset: u64, dst: &mut [u8]) -> io::Result<()> {
        use std::io::{Read, Seek, SeekFrom};
        let mut f = self.file.lock().unwrap_or_else(|e| e.into_inner());
        f.seek(SeekFrom::Start(offset))?;
        f.read_exact(dst)
    }

    #[cfg(unix)]
    fn write_all_at(&self, offset: u64, src: &[u8]) -> io::Result<()> {
        use std::os::unix::fs::FileExt;
        self.file.write_all_at(src, offset)
    }

    #[cfg(not(unix))]
    fn write_all_at(&self, offset: u64, src: &[u8]) -> io::Result<()> {
        use std::io::{Seek, SeekFrom, Write};
        let mut f = self.file.lock().unwrap_or_else(|e| e.into_inner());
        f.seek(SeekFrom::Start(offset))?;
        f.write_all(src)
    }

    #[cfg(unix)]
    fn sync_sparse_data(&self) -> io::Result<()> {
        self.file.sync_data()
    }

    #[cfg(not(unix))]
    fn sync_sparse_data(&self) -> io::Result<()> {
        let f = self.file.lock().unwrap_or_else(|e| e.into_inner());
        f.sync_data()
    }

    #[allow(dead_code)]
    fn paths(&self) -> (&Path, &Path) {
        (&self.sparse_path, &self.bits_path)
    }
}

struct MetricsAtomic {
    start: Instant,
    l1_hit_bytes: AtomicU64,
    l2_hit_bytes: AtomicU64,
    net_fetched_bytes: AtomicU64,
    in_flight_credits: AtomicU32,
}

impl MetricsAtomic {
    fn new() -> Self {
        Self {
            start: Instant::now(),
            l1_hit_bytes: AtomicU64::new(0),
            l2_hit_bytes: AtomicU64::new(0),
            net_fetched_bytes: AtomicU64::new(0),
            in_flight_credits: AtomicU32::new(0),
        }
    }

    fn snapshot(&self) -> StreamMetrics {
        let net = self.net_fetched_bytes.load(Ordering::Relaxed);
        let elapsed_ms = self.start.elapsed().as_millis().max(1) as u64;
        let bps = net.saturating_mul(1000) / elapsed_ms;
        StreamMetrics {
            bytes_per_sec: bps,
            l1_hit_bytes: self.l1_hit_bytes.load(Ordering::Relaxed),
            l2_hit_bytes: self.l2_hit_bytes.load(Ordering::Relaxed),
            net_fetched_bytes: net,
            in_flight_credits: self.in_flight_credits.load(Ordering::Relaxed),
        }
    }
}

struct PrefetchQueueState {
    shutdown: bool,
    generation: u64,
    pending: Option<(u64, u64, usize)>, // (gen, offset, len)
}

struct CacheCore {
    file_size: u64,
    block_size: usize,
    header_sub_block_size: usize,
    l1_shard_budget: usize,
    l2_max_bytes: u64,
    cache_dir: Option<PathBuf>,
    cache_key: Option<String>,
    backend: Arc<dyn RangeBackend>,
    l1: [Mutex<L1Shard>; L1_SHARDS],
    flights: [Mutex<HashMap<EntryKey, Arc<Flight>>>; L1_SHARDS],
    l2: Option<L2Store>,
    metrics: MetricsAtomic,
    prefetch_gen: AtomicU64,
    prefetch_shutdown: AtomicBool,
}

impl CacheCore {
    fn read_exact_range(&self, offset: u64, dst: &mut [u8], prio: Priority) -> io::Result<()> {
        if dst.is_empty() {
            return if offset <= self.file_size {
                Ok(())
            } else {
                Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "offset past EOF",
                ))
            };
        }
        let end = offset
            .checked_add(dst.len() as u64)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "offset overflow"))?;
        if end > self.file_size {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "read range exceeds file size",
            ));
        }

        if prio == Priority::Header {
            return self.read_header_sub_blocks(offset, dst);
        }

        let bs = self.block_size as u64;
        let mut cur = offset;
        let mut written = 0usize;

        while written < dst.len() {
            let block_idx = cur / bs;
            let block_start = block_idx * bs;
            let in_block = (cur - block_start) as usize;
            let remaining = dst.len() - written;
            let block_len = ((self.file_size - block_start).min(bs)) as usize;
            let take = remaining.min(block_len - in_block);

            let data = self.get_full_block(block_idx)?;
            dst[written..written + take].copy_from_slice(&data[in_block..in_block + take]);

            cur += take as u64;
            written += take;
        }
        Ok(())
    }

    /// Serves `ABSX_PRIO_HEADER` reads at `HEADER_SUB_BLOCK_SIZE` (64 KiB) granularity unless the
    /// enclosing 512 KiB block is already cached, preventing 512 KiB read amplification on RAR/TAR.
    fn read_header_sub_blocks(&self, offset: u64, dst: &mut [u8]) -> io::Result<()> {
        let bs = self.block_size as u64;
        let sub = self.header_sub_block_size as u64;
        let mut cur = offset;
        let mut written = 0usize;

        while written < dst.len() {
            let block_idx = cur / bs;
            let block_start = block_idx * bs;

            // Fast path: full block already in L1 or L2.
            if let Some(full) = self.try_get_cached_block(block_idx)? {
                let in_block = (cur - block_start) as usize;
                let take = (dst.len() - written).min(full.len() - in_block);
                dst[written..written + take].copy_from_slice(&full[in_block..in_block + take]);
                cur += take as u64;
                written += take;
                continue;
            }

            let sub_idx = cur / sub;
            let sub_start = sub_idx * sub;
            let in_sub = (cur - sub_start) as usize;
            let sub_len = ((self.file_size - sub_start).min(sub)) as usize;
            let take = (dst.len() - written).min(sub_len - in_sub);

            let data = self.get_header_sub_block(sub_idx, sub_start, sub_len)?;
            dst[written..written + take].copy_from_slice(&data[in_sub..in_sub + take]);
            cur += take as u64;
            written += take;
        }
        Ok(())
    }

    fn try_get_cached_block(&self, block_idx: u64) -> io::Result<Option<Arc<[u8]>>> {
        let key = EntryKey::Block(block_idx);
        let shard = key.shard();
        if let Some(data) = self.l1[shard]
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(key)
        {
            self.metrics
                .l1_hit_bytes
                .fetch_add(data.len() as u64, Ordering::Relaxed);
            return Ok(Some(data));
        }
        if let Some(l2) = &self.l2 {
            if let Some(data) = l2.read_block(block_idx as usize)? {
                self.metrics
                    .l2_hit_bytes
                    .fetch_add(data.len() as u64, Ordering::Relaxed);
                self.l1[shard]
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .put(key, Arc::clone(&data), self.l1_shard_budget);
                return Ok(Some(data));
            }
        }
        Ok(None)
    }

    fn get_full_block(&self, block_idx: u64) -> io::Result<Arc<[u8]>> {
        let key = EntryKey::Block(block_idx);
        let shard = key.shard();

        // 1. Check L1.
        if let Some(data) = self.l1[shard]
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(key)
        {
            self.metrics
                .l1_hit_bytes
                .fetch_add(data.len() as u64, Ordering::Relaxed);
            return Ok(data);
        }

        // 2. Single-flight claim for this block.
        let (flight, is_leader) = {
            let mut table = self.flights[shard]
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            if let Some(existing) = table.get(&key) {
                (Arc::clone(existing), false)
            } else {
                let f = Arc::new(Flight::new());
                table.insert(key, Arc::clone(&f));
                (f, true)
            }
        };

        if !is_leader {
            let data = flight.wait()?;
            self.metrics
                .l1_hit_bytes
                .fetch_add(data.len() as u64, Ordering::Relaxed);
            return Ok(data);
        }

        let res = (|| -> io::Result<Arc<[u8]>> {
            // Re-check L1 and L2 inside leader flight.
            if let Some(data) = self.l1[shard]
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .get(key)
            {
                self.metrics
                    .l1_hit_bytes
                    .fetch_add(data.len() as u64, Ordering::Relaxed);
                return Ok(data);
            }
            if let Some(l2) = &self.l2 {
                if let Some(data) = l2.read_block(block_idx as usize)? {
                    self.metrics
                        .l2_hit_bytes
                        .fetch_add(data.len() as u64, Ordering::Relaxed);
                    self.l1[shard]
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .put(key, Arc::clone(&data), self.l1_shard_budget);
                    return Ok(data);
                }
            }

            let offset = block_idx * (self.block_size as u64);
            let len = ((self.file_size - offset).min(self.block_size as u64)) as usize;
            let mut buf = vec![0u8; len];

            self.metrics
                .in_flight_credits
                .fetch_add(1, Ordering::Relaxed);
            let read_res = self.backend.read_exact(offset, &mut buf);
            self.metrics
                .in_flight_credits
                .fetch_sub(1, Ordering::Relaxed);
            read_res?;

            self.metrics
                .net_fetched_bytes
                .fetch_add(len as u64, Ordering::Relaxed);

            let arc: Arc<[u8]> = Arc::from(buf);

            // Persist to L2 before marking flight done (crash-safe: fdatasync then atomic .bits).
            if let Some(l2) = &self.l2 {
                l2.write_block(block_idx as usize, &arc)?;
                if let (Some(dir), Some(ck)) = (&self.cache_dir, &self.cache_key) {
                    let stem = sanitize_key(ck);
                    let _ = enforce_l2_quota(dir, self.l2_max_bytes, &[stem.as_str()]);
                }
            }

            self.l1[shard]
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .put(key, Arc::clone(&arc), self.l1_shard_budget);
            Ok(arc)
        })();

        {
            let mut table = self.flights[shard]
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            table.remove(&key);
        }
        flight.finish(res.as_ref().map(Arc::clone).map_err(|e| e.to_string()));
        res
    }

    fn get_header_sub_block(
        &self,
        sub_idx: u64,
        sub_start: u64,
        sub_len: usize,
    ) -> io::Result<Arc<[u8]>> {
        let key = EntryKey::SubBlock(sub_idx);
        let shard = key.shard();

        if let Some(data) = self.l1[shard]
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(key)
        {
            self.metrics
                .l1_hit_bytes
                .fetch_add(data.len() as u64, Ordering::Relaxed);
            return Ok(data);
        }

        let (flight, is_leader) = {
            let mut table = self.flights[shard]
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            if let Some(existing) = table.get(&key) {
                (Arc::clone(existing), false)
            } else {
                let f = Arc::new(Flight::new());
                table.insert(key, Arc::clone(&f));
                (f, true)
            }
        };

        if !is_leader {
            let data = flight.wait()?;
            self.metrics
                .l1_hit_bytes
                .fetch_add(data.len() as u64, Ordering::Relaxed);
            return Ok(data);
        }

        let res = (|| -> io::Result<Arc<[u8]>> {
            if let Some(data) = self.l1[shard]
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .get(key)
            {
                self.metrics
                    .l1_hit_bytes
                    .fetch_add(data.len() as u64, Ordering::Relaxed);
                return Ok(data);
            }

            let mut buf = vec![0u8; sub_len];
            self.metrics
                .in_flight_credits
                .fetch_add(1, Ordering::Relaxed);
            let read_res = self.backend.read_exact(sub_start, &mut buf);
            self.metrics
                .in_flight_credits
                .fetch_sub(1, Ordering::Relaxed);
            read_res?;

            self.metrics
                .net_fetched_bytes
                .fetch_add(sub_len as u64, Ordering::Relaxed);

            let arc: Arc<[u8]> = Arc::from(buf);
            self.l1[shard]
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .put(key, Arc::clone(&arc), self.l1_shard_budget);
            Ok(arc)
        })();

        {
            let mut table = self.flights[shard]
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            table.remove(&key);
        }
        flight.finish(res.as_ref().map(Arc::clone).map_err(|e| e.to_string()));
        res
    }

    fn is_range_cached(&self, offset: u64, len: usize) -> bool {
        if len == 0 {
            return offset <= self.file_size;
        }
        let Some(end) = offset.checked_add(len as u64) else {
            return false;
        };
        if end > self.file_size {
            return false;
        }
        let bs = self.block_size as u64;
        let first_block = offset / bs;
        let last_block = (end - 1) / bs;

        for block_idx in first_block..=last_block {
            let key = EntryKey::Block(block_idx);
            let in_l1 = self.l1[key.shard()]
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .contains(key);
            if in_l1 {
                continue;
            }
            let in_l2 = self
                .l2
                .as_ref()
                .map(|l2| l2.is_block_ready(block_idx as usize))
                .unwrap_or(false);
            if !in_l2 {
                return false;
            }
        }
        true
    }
}

/// Thread-safe, crash-safe two-tier block cache (L1 sharded RAM + L2 sparse file).
pub struct SparseBlockCache {
    core: Arc<CacheCore>,
    prefetch_queue: Arc<(Mutex<PrefetchQueueState>, Condvar)>,
    prefetch_worker: Mutex<Option<JoinHandle<()>>>,
}

impl SparseBlockCache {
    pub fn new(
        file_size: u64,
        backend: Arc<dyn RangeBackend>,
        config: CacheConfig,
    ) -> io::Result<Self> {
        let block_size = config.block_size.max(1024);
        let header_sub_block_size = config.header_sub_block_size.max(1024).min(block_size);
        let l1_shard_budget = (config.l1_max_bytes / L1_SHARDS).max(block_size);

        let l2 = match (&config.cache_dir, &config.cache_key) {
            (Some(dir), Some(key)) => Some(L2Store::open(
                dir,
                key,
                file_size,
                block_size,
                config.sync_interval_blocks,
            )?),
            _ => None,
        };

        let core = Arc::new(CacheCore {
            file_size,
            block_size,
            header_sub_block_size,
            l1_shard_budget,
            l2_max_bytes: config.l2_max_bytes,
            cache_dir: config.cache_dir,
            cache_key: config.cache_key,
            backend,
            l1: std::array::from_fn(|_| Mutex::new(L1Shard::new())),
            flights: std::array::from_fn(|_| Mutex::new(HashMap::new())),
            l2,
            metrics: MetricsAtomic::new(),
            prefetch_gen: AtomicU64::new(0),
            prefetch_shutdown: AtomicBool::new(false),
        });

        let prefetch_queue = Arc::new((
            Mutex::new(PrefetchQueueState {
                shutdown: false,
                generation: 0,
                pending: None,
            }),
            Condvar::new(),
        ));

        Ok(Self {
            core,
            prefetch_queue,
            prefetch_worker: Mutex::new(None),
        })
    }

    #[inline]
    pub fn size(&self) -> u64 {
        self.core.file_size
    }

    pub fn pread_exact(&self, offset: u64, dst: &mut [u8], prio: Priority) -> io::Result<()> {
        self.core.read_exact_range(offset, dst, prio)
    }

    pub fn is_range_cached(&self, offset: u64, len: usize) -> bool {
        self.core.is_range_cached(offset, len)
    }

    pub fn prefetch_hint(&self, offset: u64, len: usize) {
        if len == 0 || offset >= self.core.file_size {
            return;
        }
        let clamped_len = (len as u64).min(self.core.file_size - offset) as usize;
        self.ensure_prefetch_worker();
        let gen = self.core.prefetch_gen.fetch_add(1, Ordering::AcqRel) + 1;
        let (lock, cvar) = &*self.prefetch_queue;
        let mut st = lock.lock().unwrap_or_else(|e| e.into_inner());
        if st.shutdown {
            return;
        }
        st.generation = gen;
        st.pending = Some((gen, offset, clamped_len));
        cvar.notify_one();
    }

    pub fn cancel_prefetch(&self) {
        let gen = self.core.prefetch_gen.fetch_add(1, Ordering::AcqRel) + 1;
        let (lock, cvar) = &*self.prefetch_queue;
        let mut st = lock.lock().unwrap_or_else(|e| e.into_inner());
        st.generation = gen;
        st.pending = None;
        cvar.notify_all();
    }

    pub fn metrics(&self) -> StreamMetrics {
        self.core.metrics.snapshot()
    }

    pub fn flush_bits(&self) -> io::Result<()> {
        if let Some(l2) = &self.core.l2 {
            l2.flush_bits()?;
        }
        Ok(())
    }

    pub fn physical_l2_bytes(&self) -> u64 {
        self.core
            .l2
            .as_ref()
            .map(|l2| l2.physical_bytes())
            .unwrap_or(0)
    }

    fn ensure_prefetch_worker(&self) {
        let mut guard = self
            .prefetch_worker
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if guard.is_some() {
            return;
        }
        let core = Arc::clone(&self.core);
        let queue = Arc::clone(&self.prefetch_queue);
        let handle = thread::Builder::new()
            .name("absx-prefetch".to_owned())
            .spawn(move || {
                let (lock, cvar) = &*queue;
                loop {
                    let task = {
                        let mut st = lock.lock().unwrap_or_else(|e| e.into_inner());
                        while !st.shutdown && st.pending.is_none() {
                            st = cvar.wait(st).unwrap_or_else(|e| e.into_inner());
                        }
                        if st.shutdown {
                            return;
                        }
                        st.pending.take()
                    };
                    let Some((gen, offset, len)) = task else {
                        continue;
                    };
                    let bs = core.block_size as u64;
                    let end = offset.saturating_add(len as u64).min(core.file_size);
                    let first_block = offset / bs;
                    let last_block = (end - 1) / bs;
                    for block_idx in first_block..=last_block {
                        if core.prefetch_shutdown.load(Ordering::Acquire)
                            || core.prefetch_gen.load(Ordering::Acquire) != gen
                        {
                            break;
                        }
                        let _ = core.get_full_block(block_idx);
                    }
                }
            })
            .ok();
        *guard = handle;
    }
}

impl Drop for SparseBlockCache {
    fn drop(&mut self) {
        self.core.prefetch_shutdown.store(true, Ordering::Release);
        self.core.prefetch_gen.fetch_add(1, Ordering::AcqRel);
        {
            let (lock, cvar) = &*self.prefetch_queue;
            let mut st = lock.lock().unwrap_or_else(|e| e.into_inner());
            st.shutdown = true;
            st.pending = None;
            cvar.notify_all();
        }
        if let Some(handle) = self
            .prefetch_worker
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
        {
            let _ = handle.join();
        }
        if let Some(l2) = &self.core.l2 {
            let _ = l2.flush_bits();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Barrier;
    use std::time::Duration;

    struct CountingBackend {
        data: Vec<u8>,
        calls: AtomicU64,
        bytes: AtomicU64,
        delay: Duration,
    }

    impl CountingBackend {
        fn new(size: usize) -> Self {
            let data: Vec<u8> = (0..size).map(|i| ((i * 31 + 17) & 0xFF) as u8).collect();
            Self {
                data,
                calls: AtomicU64::new(0),
                bytes: AtomicU64::new(0),
                delay: Duration::ZERO,
            }
        }

        fn with_delay(mut self, delay: Duration) -> Self {
            self.delay = delay;
            self
        }
    }

    impl RangeBackend for CountingBackend {
        fn read_exact(&self, offset: u64, dst: &mut [u8]) -> io::Result<()> {
            if !self.delay.is_zero() {
                thread::sleep(self.delay);
            }
            self.calls.fetch_add(1, Ordering::SeqCst);
            self.bytes.fetch_add(dst.len() as u64, Ordering::SeqCst);
            let start = offset as usize;
            let end = start + dst.len();
            if end > self.data.len() {
                return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "eof"));
            }
            dst.copy_from_slice(&self.data[start..end]);
            Ok(())
        }
    }

    fn temp_dir(label: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "absx-cache-test-{label}-{}-{}",
            std::process::id(),
            Instant::now().elapsed().as_nanos()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn single_flight_coalesces_concurrent_block_reads() {
        let size = BLOCK_SIZE * 2;
        let backend = Arc::new(CountingBackend::new(size).with_delay(Duration::from_millis(40)));
        let cache = Arc::new(
            SparseBlockCache::new(size as u64, backend.clone(), CacheConfig::default()).unwrap(),
        );

        let threads = 8;
        let barrier = Arc::new(Barrier::new(threads));
        let mut handles = Vec::new();
        for t in 0..threads {
            let c = cache.clone();
            let b = barrier.clone();
            let expected = backend.data[0..4096].to_vec();
            handles.push(thread::spawn(move || {
                b.wait();
                let mut buf = vec![0u8; 4096];
                c.pread_exact(0, &mut buf, Priority::Visible).unwrap();
                assert_eq!(buf, expected, "thread {t} mismatch");
            }));
        }
        for h in handles {
            h.join().unwrap();
        }

        assert_eq!(
            backend.calls.load(Ordering::SeqCst),
            1,
            "concurrent reads of the same block must coalesce to 1 backend fetch"
        );
        assert!(cache.is_range_cached(0, 4096));
        let m = cache.metrics();
        assert_eq!(m.net_fetched_bytes, BLOCK_SIZE as u64);
        assert!(m.l1_hit_bytes > 0);
    }

    #[test]
    fn header_priority_uses_64k_sub_block_without_512k_amplification() {
        let size = BLOCK_SIZE * 2;
        let backend = Arc::new(CountingBackend::new(size));
        let cache =
            SparseBlockCache::new(size as u64, backend.clone(), CacheConfig::default()).unwrap();

        let mut buf = vec![0u8; 4096];
        cache.pread_exact(128, &mut buf, Priority::Header).unwrap();
        assert_eq!(buf, backend.data[128..128 + 4096]);
        assert_eq!(backend.calls.load(Ordering::SeqCst), 1);
        assert_eq!(
            backend.bytes.load(Ordering::SeqCst),
            HEADER_SUB_BLOCK_SIZE as u64,
            "header short read must fetch 64 KiB, not 512 KiB"
        );
        assert!(!cache.is_range_cached(0, BLOCK_SIZE));

        // Second header read inside the same 64 KiB sub-block hits L1.
        let mut buf2 = vec![0u8; 1024];
        cache
            .pread_exact(4096, &mut buf2, Priority::Header)
            .unwrap();
        assert_eq!(buf2, backend.data[4096..4096 + 1024]);
        assert_eq!(backend.calls.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn crash_safety_uncommitted_sparse_hole_and_corrupt_bits_fail_closed() {
        let dir = temp_dir("crash");
        let size = BLOCK_SIZE * 2;
        let key = "book-crash-test";

        // 1. Write valid data via cache, commit block 0.
        let backend1 = Arc::new(CountingBackend::new(size));
        {
            let cfg = CacheConfig {
                cache_dir: Some(dir.clone()),
                cache_key: Some(key.to_owned()),
                ..CacheConfig::default()
            };
            let cache = SparseBlockCache::new(size as u64, backend1.clone(), cfg).unwrap();
            let mut buf = vec![0u8; 1024];
            cache.pread_exact(0, &mut buf, Priority::Visible).unwrap();
            assert_eq!(buf, backend1.data[0..1024]);
            assert_eq!(cache.physical_l2_bytes(), BLOCK_SIZE as u64);
        }

        // 2. Simulate crash where block 1 was partially written to `.sparse` without committing `.bits`.
        let sparse_path = dir.join(format!("{key}.sparse"));
        let bits_path = dir.join(format!("{key}.bits"));
        #[cfg(unix)]
        {
            use std::os::unix::fs::FileExt;
            let f = OpenOptions::new().write(true).open(&sparse_path).unwrap();
            f.write_all_at(&[0xAAu8; 16], BLOCK_SIZE as u64).unwrap();
        }

        // Reopen: block 0 hits L2, block 1 MUST refetch (never read uncommitted 0xAA / 0x00 hole).
        let backend2 = Arc::new(CountingBackend::new(size));
        {
            let cfg = CacheConfig {
                cache_dir: Some(dir.clone()),
                cache_key: Some(key.to_owned()),
                ..CacheConfig::default()
            };
            let cache = SparseBlockCache::new(size as u64, backend2.clone(), cfg).unwrap();
            let mut b0 = vec![0u8; 1024];
            cache.pread_exact(0, &mut b0, Priority::Visible).unwrap();
            assert_eq!(b0, backend2.data[0..1024]);
            assert_eq!(
                backend2.calls.load(Ordering::SeqCst),
                0,
                "block 0 should hit L2"
            );

            let mut b1 = vec![0u8; 1024];
            cache
                .pread_exact(BLOCK_SIZE as u64, &mut b1, Priority::Visible)
                .unwrap();
            assert_eq!(b1, backend2.data[BLOCK_SIZE..BLOCK_SIZE + 1024]);
            assert_eq!(
                backend2.calls.load(Ordering::SeqCst),
                1,
                "uncommitted block 1 must refetch"
            );
        }

        // 3. Corrupt `.bits` CRC byte -> reopen MUST fail closed and refetch block 0.
        let mut raw_bits = fs::read(&bits_path).unwrap();
        let last = raw_bits.len() - 1;
        raw_bits[last] ^= 0xFF;
        fs::write(&bits_path, &raw_bits).unwrap();

        let backend3 = Arc::new(CountingBackend::new(size));
        {
            let cfg = CacheConfig {
                cache_dir: Some(dir.clone()),
                cache_key: Some(key.to_owned()),
                ..CacheConfig::default()
            };
            let cache = SparseBlockCache::new(size as u64, backend3.clone(), cfg).unwrap();
            let mut b0 = vec![0u8; 1024];
            cache.pread_exact(0, &mut b0, Priority::Visible).unwrap();
            assert_eq!(b0, backend3.data[0..1024]);
            assert_eq!(
                backend3.calls.load(Ordering::SeqCst),
                1,
                "corrupt .bits CRC must fail closed and refetch"
            );
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn physical_quota_uses_popcount_and_evicts_lru_books() {
        let dir = temp_dir("quota");
        // Logical file size is 100 MiB, but we only fetch 1 block (512 KiB) per book.
        let logical_size = (BLOCK_SIZE * 200) as u64;
        let backend = Arc::new(CountingBackend::new(BLOCK_SIZE * 2));

        let make_cache = |key: &str| {
            SparseBlockCache::new(
                logical_size,
                backend.clone(),
                CacheConfig {
                    cache_dir: Some(dir.clone()),
                    cache_key: Some(key.to_owned()),
                    l2_max_bytes: (BLOCK_SIZE * 2) as u64,
                    ..CacheConfig::default()
                },
            )
            .unwrap()
        };

        let c1 = make_cache("book-a");
        let mut buf = vec![0u8; 64];
        c1.pread_exact(0, &mut buf, Priority::Visible).unwrap();
        assert_eq!(c1.physical_l2_bytes(), BLOCK_SIZE as u64);
        assert_eq!(bitset::total_physical_bytes(&dir), BLOCK_SIZE as u64);
        drop(c1);

        // Ensure distinguishable mtime.
        thread::sleep(Duration::from_millis(20));
        let c2 = make_cache("book-b");
        c2.pread_exact(0, &mut buf, Priority::Visible).unwrap();
        assert_eq!(bitset::total_physical_bytes(&dir), (BLOCK_SIZE * 2) as u64);
        drop(c2);

        thread::sleep(Duration::from_millis(20));
        let c3 = make_cache("book-c");
        c3.pread_exact(0, &mut buf, Priority::Visible).unwrap();
        drop(c3);

        // Quota is 2 blocks: book-a (oldest) should be evicted while book-b & book-c remain.
        assert!(!dir.join("book-a.bits").exists());
        assert!(!dir.join("book-a.sparse").exists());
        assert!(dir.join("book-b.bits").exists());
        assert!(dir.join("book-c.bits").exists());
        assert_eq!(bitset::total_physical_bytes(&dir), (BLOCK_SIZE * 2) as u64);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn prefetch_hint_warms_cache_and_cancel_is_safe() {
        let size = BLOCK_SIZE * 3;
        let backend = Arc::new(CountingBackend::new(size));
        let cache =
            SparseBlockCache::new(size as u64, backend.clone(), CacheConfig::default()).unwrap();

        cache.prefetch_hint(0, BLOCK_SIZE * 2);
        let deadline = Instant::now() + Duration::from_secs(2);
        while !cache.is_range_cached(0, BLOCK_SIZE * 2) && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(10));
        }
        assert!(cache.is_range_cached(0, BLOCK_SIZE * 2));
        cache.cancel_prefetch();
    }
}
