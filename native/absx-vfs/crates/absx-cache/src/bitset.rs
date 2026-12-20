//! Crash-safe on-disk `.bits` bitmap format and book-level physical quota LRU.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::SystemTime;

use crate::crc32c::crc32c_update;

pub const BITS_MAGIC: [u8; 8] = *b"ABSXBITS";
pub const BITS_VERSION: u32 = 1;
pub const BITS_HEADER_LEN: usize = 32;

static TMP_SEQ: AtomicU64 = AtomicU64::new(0);

/// Returns number of blocks needed to cover `file_size` bytes.
#[inline]
pub fn block_count(file_size: u64, block_size: usize) -> usize {
    if file_size == 0 || block_size == 0 {
        return 0;
    }
    let bs = block_size as u64;
    file_size.div_ceil(bs) as usize
}

/// Returns byte length of the packed bitmap for `num_blocks`.
#[inline]
pub fn bitmap_byte_len(num_blocks: usize) -> usize {
    num_blocks.div_ceil(8)
}

/// Counts set bits (committed blocks) in a packed bitmap.
pub fn popcount(bits: &[u8]) -> u64 {
    bits.iter().map(|b| b.count_ones() as u64).sum()
}

/// Checks if `block_idx` is set in `bits`.
#[inline]
pub fn is_bit_set(bits: &[u8], block_idx: usize) -> bool {
    let byte = block_idx / 8;
    let mask = 1u8 << (block_idx % 8);
    bits.get(byte).map(|v| (v & mask) != 0).unwrap_or(false)
}

/// Sets `block_idx` in `bits`.
#[inline]
pub fn set_bit(bits: &mut [u8], block_idx: usize) {
    let byte = block_idx / 8;
    let mask = 1u8 << (block_idx % 8);
    if let Some(v) = bits.get_mut(byte) {
        *v |= mask;
    }
}

/// Encodes header + bitmap with CRC32C covering `[0..28]` and `bitmap`.
pub fn encode_bits(block_size: usize, file_size: u64, bitmap: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(BITS_HEADER_LEN + bitmap.len());
    out.extend_from_slice(&BITS_MAGIC);
    out.extend_from_slice(&BITS_VERSION.to_le_bytes());
    out.extend_from_slice(&(block_size as u32).to_le_bytes());
    out.extend_from_slice(&file_size.to_le_bytes());
    out.extend_from_slice(&(bitmap.len() as u32).to_le_bytes());
    let crc = crc32c_update(crc32c_update(0, &out[..28]), bitmap);
    out.extend_from_slice(&crc.to_le_bytes());
    out.extend_from_slice(bitmap);
    out
}

/// Decodes and validates a `.bits` buffer. Returns `(block_size, file_size, bitmap)` on success.
/// Fails closed (`None`) on any truncation, magic/version mismatch, or CRC32C failure.
pub fn decode_bits(raw: &[u8]) -> Option<(usize, u64, Vec<u8>)> {
    if raw.len() < BITS_HEADER_LEN {
        return None;
    }
    if raw[0..8] != BITS_MAGIC {
        return None;
    }
    let version = u32::from_le_bytes(raw[8..12].try_into().ok()?);
    if version != BITS_VERSION {
        return None;
    }
    let block_size = u32::from_le_bytes(raw[12..16].try_into().ok()?) as usize;
    if block_size == 0 {
        return None;
    }
    let file_size = u64::from_le_bytes(raw[16..24].try_into().ok()?);
    let bitmap_len = u32::from_le_bytes(raw[24..28].try_into().ok()?) as usize;
    let stored_crc = u32::from_le_bytes(raw[28..32].try_into().ok()?);

    if raw.len() != BITS_HEADER_LEN.checked_add(bitmap_len)? {
        return None;
    }
    let bitmap = &raw[BITS_HEADER_LEN..];
    let computed_crc = crc32c_update(crc32c_update(0, &raw[..28]), bitmap);
    if stored_crc != computed_crc {
        return None;
    }
    let expected_len = bitmap_byte_len(block_count(file_size, block_size));
    if bitmap_len != expected_len {
        return None;
    }
    Some((block_size, file_size, bitmap.to_vec()))
}

/// Loads and validates `.bits` for `(block_size, file_size)`. Fail-closed: returns `None` if
/// missing, unreadable, corrupt, or mismatched.
pub fn load_bits_checked(bits_path: &Path, block_size: usize, file_size: u64) -> Option<Vec<u8>> {
    let mut file = File::open(bits_path).ok()?;
    let mut raw = Vec::new();
    file.read_to_end(&mut raw).ok()?;
    let (bs, fs_size, bitmap) = decode_bits(&raw)?;
    if bs != block_size || fs_size != file_size {
        return None;
    }
    Some(bitmap)
}

/// Atomically persists `.bits`: write to sibling temp file, `sync_all`, rename over target,
/// and best-effort sync parent directory. Caller MUST `sync_data()` `.sparse` before calling this.
pub fn save_bits_atomic(
    bits_path: &Path,
    block_size: usize,
    file_size: u64,
    bitmap: &[u8],
) -> io::Result<()> {
    let parent = bits_path.parent().unwrap_or_else(|| Path::new("."));
    fs::create_dir_all(parent)?;

    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let pid = std::process::id();
    let file_name = bits_path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("cache.bits");
    let tmp_path = parent.join(format!("{file_name}.tmp.{pid}.{seq}"));

    let encoded = encode_bits(block_size, file_size, bitmap);
    let write_res = (|| -> io::Result<()> {
        let mut tmp = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp_path)?;
        tmp.write_all(&encoded)?;
        tmp.sync_all()?;
        Ok(())
    })();

    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }

    if let Err(err) = fs::rename(&tmp_path, bits_path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }

    #[cfg(unix)]
    if let Ok(dir) = File::open(parent) {
        let _ = dir.sync_all();
    }
    Ok(())
}

/// Returns real physical cache usage in bytes for a single `.bits` file using
/// `popcount(ready_bits) * block_size` (never `File.length()` / `st_size`).
pub fn physical_bytes_for_bits_file(bits_path: &Path) -> u64 {
    let Ok(mut file) = File::open(bits_path) else {
        return 0;
    };
    let mut raw = Vec::new();
    if file.read_to_end(&mut raw).is_err() {
        return 0;
    }
    let Some((block_size, _file_size, bitmap)) = decode_bits(&raw) else {
        return 0;
    };
    popcount(&bitmap) * (block_size as u64)
}

/// Computes total physical bytes used across all valid `*.bits` files in `cache_dir`.
pub fn total_physical_bytes(cache_dir: &Path) -> u64 {
    let Ok(entries) = fs::read_dir(cache_dir) else {
        return 0;
    };
    let mut total = 0u64;
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) == Some("bits") {
            total = total.saturating_add(physical_bytes_for_bits_file(&path));
        }
    }
    total
}

/// Enforces `max_bytes` on `cache_dir` by evicting the oldest-modified books (`.bits` + `.sparse`)
/// whose file stem is not in `pinned_keys`. Usage is measured strictly via
/// `popcount(ready_bits) * block_size`. Returns the number of evicted books.
pub fn enforce_l2_quota(
    cache_dir: &Path,
    max_bytes: u64,
    pinned_keys: &[&str],
) -> io::Result<usize> {
    let entries = match fs::read_dir(cache_dir) {
        Ok(e) => e,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(0),
        Err(err) => return Err(err),
    };

    struct BookEntry {
        stem: String,
        bits_path: PathBuf,
        sparse_path: PathBuf,
        physical_bytes: u64,
        mtime: SystemTime,
        pinned: bool,
    }

    let mut books = Vec::new();
    let mut total = 0u64;

    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("bits") {
            continue;
        }
        let Some(stem) = path.file_stem().and_then(|s| s.to_str()).map(str::to_owned) else {
            continue;
        };
        let bytes = physical_bytes_for_bits_file(&path);
        let mtime = entry
            .metadata()
            .and_then(|m| m.modified())
            .unwrap_or(SystemTime::UNIX_EPOCH);
        let sparse_path = cache_dir.join(format!("{stem}.sparse"));
        let pinned = pinned_keys.contains(&stem.as_str());
        total = total.saturating_add(bytes);
        books.push(BookEntry {
            stem,
            bits_path: path,
            sparse_path,
            physical_bytes: bytes,
            mtime,
            pinned,
        });
    }

    if total <= max_bytes {
        return Ok(0);
    }

    // Oldest first for LRU eviction.
    books.sort_by_key(|b| (b.mtime, b.stem.clone()));

    let mut evicted = 0usize;
    for book in books {
        if total <= max_bytes {
            break;
        }
        if book.pinned {
            continue;
        }
        let _ = fs::remove_file(&book.bits_path);
        let _ = fs::remove_file(&book.sparse_path);
        total = total.saturating_sub(book.physical_bytes);
        evicted += 1;
    }

    Ok(evicted)
}

/// Sanitizes an arbitrary cache key into a safe single filename stem.
pub fn sanitize_key(key: &str) -> String {
    let mut out = String::with_capacity(key.len());
    for ch in key.chars() {
        if ch.is_ascii_alphanumeric() || ch == '-' || ch == '_' || ch == '.' {
            out.push(ch);
        } else {
            out.push('_');
        }
    }
    if out.is_empty() || out == "." || out == ".." {
        "default".to_owned()
    } else {
        out
    }
}
