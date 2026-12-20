//! Pure-Rust ZIP / ZIP64 central directory parser, index persistence, and 1-RTT read planning.

use std::fmt;

use absx_cache::HEADER_SUB_BLOCK_SIZE;

use crate::zipcrypto::crc32;

/// Stored (uncompressed) ZIP compression method.
pub const METHOD_STORED: u16 = 0;
/// Deflated ZIP compression method.
pub const METHOD_DEFLATED: u16 = 8;

/// Maximum central directory size accepted before refusing allocation (32 MiB).
pub const CD_MAX_BYTES: u64 = 32 * 1024 * 1024;

const EOCD_SIG: u32 = 0x0605_4b50;
const ZIP64_EOCD_LOCATOR_SIG: u32 = 0x0706_4b50;
const ZIP64_EOCD_SIG: u32 = 0x0606_4b50;
const CD_SIG: u32 = 0x0201_4b50;
const LF_SIG: u32 = 0x0403_4b50;
const ZIP64_EXTRA_ID: u16 = 0x0001;

const EOCD_LEN: usize = 22;
const EOCD_DISK_OFF: usize = 4;
const EOCD_CD_DISK_OFF: usize = 6;
const EOCD_DISK_COUNT_OFF: usize = 8;
const EOCD_COUNT_OFF: usize = 10;
const EOCD_SIZE_OFF: usize = 12;
const EOCD_OFFSET_OFF: usize = 16;
const EOCD_COMMENT_OFF: usize = 20;
const EOCD_SCAN_MAX: u64 = 65_535 + EOCD_LEN as u64;

const ZIP64_LOCATOR_LEN: usize = 20;
const ZIP64_LOCATOR_DISK_OFF: usize = 4;
const ZIP64_LOCATOR_EOCD_OFF: usize = 8;
const ZIP64_LOCATOR_TOTAL_DISKS_OFF: usize = 16;

const ZIP64_EOCD_FIXED_LEN: usize = 56;
const ZIP64_EOCD_REC_SIZE_OFF: usize = 4;
const ZIP64_EOCD_DISK_OFF: usize = 16;
const ZIP64_EOCD_CD_DISK_OFF: usize = 20;
const ZIP64_EOCD_CD_SIZE_OFF: usize = 40;
const ZIP64_EOCD_CD_OFFSET_OFF: usize = 48;

const CD_FIXED: usize = 46;
const CD_FLAGS_OFF: usize = 8;
const CD_METHOD_OFF: usize = 10;
const CD_CRC_OFF: usize = 16;
const CD_COMP_OFF: usize = 20;
const CD_UNCOMP_OFF: usize = 24;
const CD_NAME_OFF: usize = 28;
const CD_EXTRA_OFF: usize = 30;
const CD_COMMENT_OFF: usize = 32;
const CD_LHO_OFF: usize = 42;

const LF_FIXED: usize = 30;
const LF_NAME_OFF: usize = 26;
const LF_EXTRA_OFF: usize = 28;

const ZIP64_U16: u16 = 0xFFFF;
const ZIP64_U32: u32 = 0xFFFF_FFFF;

const INDEX_MAGIC: &[u8; 4] = b"AXZ1";
const INDEX_VERSION: u16 = 1;

/// Errors produced by container parsing, index loading, or decryption.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ContainerError {
    EocdNotFound(String),
    InvalidFormat(String),
    OutOfBounds(String),
    TooLarge(String),
    Unsupported(String),
    InvalidPassword,
    Io(String),
}

impl fmt::Display for ContainerError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::EocdNotFound(msg) => write!(f, "eocd not found: {msg}"),
            Self::InvalidFormat(msg) => write!(f, "invalid container format: {msg}"),
            Self::OutOfBounds(msg) => write!(f, "out of bounds: {msg}"),
            Self::TooLarge(msg) => write!(f, "container structure too large: {msg}"),
            Self::Unsupported(msg) => write!(f, "unsupported container feature: {msg}"),
            Self::InvalidPassword => write!(f, "invalid archive password"),
            Self::Io(msg) => write!(f, "container io error: {msg}"),
        }
    }
}

impl std::error::Error for ContainerError {}

/// Single non-directory entry from a ZIP / ZIP64 central directory.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ZipEntry {
    pub name: String,
    pub method: u16,
    pub flags: u16,
    pub crc32: u32,
    pub compressed_size: u64,
    pub uncompressed_size: u64,
    pub local_header_offset: u64,
}

impl ZipEntry {
    /// Returns true if the entry uses traditional encryption (ZipCrypto) or AE flag bit 0.
    pub fn is_encrypted(&self) -> bool {
        (self.flags & 0x0001) != 0
    }

    /// Returns true if any 64-bit size/offset exceeds 32-bit standard ZIP bounds.
    pub fn is_zip64(&self) -> bool {
        self.compressed_size >= u64::from(ZIP64_U32)
            || self.uncompressed_size >= u64::from(ZIP64_U32)
            || self.local_header_offset >= u64::from(ZIP64_U32)
    }
}

/// Byte range predicted to fetch a local file header plus its compressed payload in 1 RTT.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ReadRange {
    pub offset: u64,
    pub length: u64,
}

/// Parsed ZIP / ZIP64 central directory with persistence and 1-RTT read prediction helpers.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ZipDirectory {
    pub entries: Vec<ZipEntry>,
    pub file_size: u64,
}

#[derive(Debug, Clone, Copy)]
struct Eocd {
    cd_offset: u64,
    cd_size: u64,
}

impl ZipDirectory {
    /// Opens a ZIP or ZIP64 central directory using a random-read closure.
    ///
    /// Reads only the tail EOCD (plus ZIP64 locator/EOCD when sentinels are present) and then
    /// the central directory in a single ranged read.
    pub fn open<F>(read: &mut F, file_size: u64) -> Result<Self, ContainerError>
    where
        F: FnMut(u64, usize) -> Result<Vec<u8>, ContainerError>,
    {
        let eocd = locate_eocd(read, file_size)?;
        let entries = read_central_directory(read, eocd, file_size)?;
        Ok(Self { entries, file_size })
    }

    /// Predicts a single ranged read that fetches both the local file header and compressed
    /// payload in 1 RTT, bounded by `file_size`.
    ///
    /// Uses `margin_bytes` (defaulting to [`HEADER_SUB_BLOCK_SIZE`] = 64 KiB when `None`) to
    /// cover the variable-length filename and extra field in the local header.
    pub fn predict_read_range(&self, entry: &ZipEntry, margin_bytes: Option<u64>) -> ReadRange {
        let margin = margin_bytes.unwrap_or(HEADER_SUB_BLOCK_SIZE as u64);
        let start = entry.local_header_offset;
        let predicted = (LF_FIXED as u64)
            .saturating_add(entry.compressed_size)
            .saturating_add(margin);
        let max_len = self.file_size.saturating_sub(start);
        ReadRange {
            offset: start,
            length: predicted.min(max_len),
        }
    }

    /// Parses the local header at the start of a fetched buffer and returns the byte offset of
    /// the entry's compressed payload inside that buffer.
    pub fn local_payload_offset(
        local_header: &[u8],
        entry: &ZipEntry,
    ) -> Result<usize, ContainerError> {
        if local_header.len() < LF_FIXED {
            return Err(ContainerError::InvalidFormat(format!(
                "truncated local header for {}",
                entry.name
            )));
        }
        if read_u32(local_header, 0) != LF_SIG {
            return Err(ContainerError::InvalidFormat(format!(
                "bad local header signature for {}",
                entry.name
            )));
        }
        let name_len = usize::from(read_u16(local_header, LF_NAME_OFF));
        let extra_len = usize::from(read_u16(local_header, LF_EXTRA_OFF));
        LF_FIXED
            .checked_add(name_len)
            .and_then(|v| v.checked_add(extra_len))
            .ok_or_else(|| {
                ContainerError::OutOfBounds(format!("local header overflow for {}", entry.name))
            })
    }

    /// Serializes this directory index to a compact CRC32-protected binary blob for local caching.
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(24 + self.entries.len() * 48);
        out.extend_from_slice(INDEX_MAGIC);
        out.extend_from_slice(&INDEX_VERSION.to_le_bytes());
        out.extend_from_slice(&self.file_size.to_le_bytes());
        out.extend_from_slice(&(self.entries.len() as u32).to_le_bytes());
        for entry in &self.entries {
            let name_bytes = entry.name.as_bytes();
            out.extend_from_slice(&entry.method.to_le_bytes());
            out.extend_from_slice(&entry.flags.to_le_bytes());
            out.extend_from_slice(&entry.crc32.to_le_bytes());
            out.extend_from_slice(&entry.compressed_size.to_le_bytes());
            out.extend_from_slice(&entry.uncompressed_size.to_le_bytes());
            out.extend_from_slice(&entry.local_header_offset.to_le_bytes());
            out.extend_from_slice(&(name_bytes.len() as u32).to_le_bytes());
            out.extend_from_slice(name_bytes);
        }
        let checksum = crc32(&out);
        out.extend_from_slice(&checksum.to_le_bytes());
        out
    }

    /// Deserializes a directory index produced by [`Self::to_bytes`], verifying magic and CRC32.
    pub fn from_bytes(bytes: &[u8]) -> Result<Self, ContainerError> {
        const HEADER_LEN: usize = 4 + 2 + 8 + 4;
        const CRC_LEN: usize = 4;
        if bytes.len() < HEADER_LEN + CRC_LEN {
            return Err(ContainerError::InvalidFormat("index blob too short".into()));
        }
        let (payload, trailer) = bytes.split_at(bytes.len() - CRC_LEN);
        let expected_crc = read_u32(trailer, 0);
        let actual_crc = crc32(payload);
        if expected_crc != actual_crc {
            return Err(ContainerError::InvalidFormat("index crc32 mismatch".into()));
        }
        if &payload[0..4] != INDEX_MAGIC {
            return Err(ContainerError::InvalidFormat("bad index magic".into()));
        }
        let version = read_u16(payload, 4);
        if version != INDEX_VERSION {
            return Err(ContainerError::Unsupported(format!(
                "unsupported index version {version}"
            )));
        }
        let file_size = read_u64(payload, 6);
        let count = read_u32(payload, 14) as usize;
        let mut cursor = HEADER_LEN;
        let mut entries = Vec::with_capacity(count.min(1024));
        for _ in 0..count {
            if cursor + 36 > payload.len() {
                return Err(ContainerError::OutOfBounds("truncated index entry".into()));
            }
            let method = read_u16(payload, cursor);
            let flags = read_u16(payload, cursor + 2);
            let crc = read_u32(payload, cursor + 4);
            let compressed_size = read_u64(payload, cursor + 8);
            let uncompressed_size = read_u64(payload, cursor + 16);
            let local_header_offset = read_u64(payload, cursor + 24);
            let name_len = read_u32(payload, cursor + 32) as usize;
            cursor += 36;
            let name_end = cursor
                .checked_add(name_len)
                .ok_or_else(|| ContainerError::OutOfBounds("index name overflow".into()))?;
            if name_end > payload.len() {
                return Err(ContainerError::OutOfBounds("index name past end".into()));
            }
            let name = String::from_utf8(payload[cursor..name_end].to_vec())
                .map_err(|_| ContainerError::InvalidFormat("index entry not utf-8".into()))?;
            cursor = name_end;
            entries.push(ZipEntry {
                name,
                method,
                flags,
                crc32: crc,
                compressed_size,
                uncompressed_size,
                local_header_offset,
            });
        }
        if cursor != payload.len() {
            return Err(ContainerError::InvalidFormat(
                "trailing bytes in index".into(),
            ));
        }
        Ok(Self { entries, file_size })
    }
}

fn locate_eocd<F>(read: &mut F, file_size: u64) -> Result<Eocd, ContainerError>
where
    F: FnMut(u64, usize) -> Result<Vec<u8>, ContainerError>,
{
    if file_size < EOCD_LEN as u64 {
        return Err(ContainerError::EocdNotFound(
            "file shorter than eocd".into(),
        ));
    }
    let tail_len = file_size.min(EOCD_SCAN_MAX) as usize;
    let tail_start = file_size - tail_len as u64;
    let tail = read(tail_start, tail_len)?;
    if tail.len() < EOCD_LEN {
        return Err(ContainerError::EocdNotFound("short tail read".into()));
    }

    let mut base = tail.len() - EOCD_LEN;
    loop {
        if read_u32(&tail, base) == EOCD_SIG {
            if let Some(eocd) = parse_eocd_at(read, &tail, tail_start, base, file_size)? {
                return Ok(eocd);
            }
        }
        if base == 0 {
            break;
        }
        base -= 1;
    }
    Err(ContainerError::EocdNotFound(
        "no valid zip/zip64 end-of-central-directory found".into(),
    ))
}

fn parse_eocd_at<F>(
    read: &mut F,
    tail: &[u8],
    tail_start: u64,
    base: usize,
    file_size: u64,
) -> Result<Option<Eocd>, ContainerError>
where
    F: FnMut(u64, usize) -> Result<Vec<u8>, ContainerError>,
{
    if base + EOCD_LEN > tail.len() {
        return Ok(None);
    }
    let comment_len = usize::from(read_u16(tail, base + EOCD_COMMENT_OFF));
    if base + EOCD_LEN + comment_len != tail.len() {
        return Ok(None);
    }
    let disk = read_u16(tail, base + EOCD_DISK_OFF);
    let cd_disk = read_u16(tail, base + EOCD_CD_DISK_OFF);
    if disk != 0 || cd_disk != 0 {
        return Ok(None);
    }

    let disk_count = read_u16(tail, base + EOCD_DISK_COUNT_OFF);
    let total_count = read_u16(tail, base + EOCD_COUNT_OFF);
    let cd_size = read_u32(tail, base + EOCD_SIZE_OFF);
    let cd_offset = read_u32(tail, base + EOCD_OFFSET_OFF);

    let needs_zip64 = disk_count == ZIP64_U16
        || total_count == ZIP64_U16
        || cd_size == ZIP64_U32
        || cd_offset == ZIP64_U32;

    if !needs_zip64 {
        return Ok(Some(Eocd {
            cd_offset: u64::from(cd_offset),
            cd_size: u64::from(cd_size),
        }));
    }

    let eocd_abs = tail_start + base as u64;
    if eocd_abs < ZIP64_LOCATOR_LEN as u64 {
        return Ok(None);
    }
    let locator_abs = eocd_abs - ZIP64_LOCATOR_LEN as u64;
    let locator_buf = if locator_abs >= tail_start {
        let rel = (locator_abs - tail_start) as usize;
        tail[rel..rel + ZIP64_LOCATOR_LEN].to_vec()
    } else {
        read(locator_abs, ZIP64_LOCATOR_LEN)?
    };
    if locator_buf.len() < ZIP64_LOCATOR_LEN || read_u32(&locator_buf, 0) != ZIP64_EOCD_LOCATOR_SIG
    {
        return Ok(None);
    }
    if read_u32(&locator_buf, ZIP64_LOCATOR_DISK_OFF) != 0
        || read_u32(&locator_buf, ZIP64_LOCATOR_TOTAL_DISKS_OFF) > 1
    {
        return Ok(None);
    }

    let zip64_eocd_offset = read_u64(&locator_buf, ZIP64_LOCATOR_EOCD_OFF);
    let zip64_eocd_end = match zip64_eocd_offset.checked_add(ZIP64_EOCD_FIXED_LEN as u64) {
        Some(end) if end <= file_size => end,
        _ => return Ok(None),
    };
    let z64_buf = if zip64_eocd_offset >= tail_start && zip64_eocd_end <= file_size {
        let rel = (zip64_eocd_offset - tail_start) as usize;
        tail[rel..rel + ZIP64_EOCD_FIXED_LEN].to_vec()
    } else {
        read(zip64_eocd_offset, ZIP64_EOCD_FIXED_LEN)?
    };
    if z64_buf.len() < ZIP64_EOCD_FIXED_LEN || read_u32(&z64_buf, 0) != ZIP64_EOCD_SIG {
        return Ok(None);
    }
    let rec_size = read_u64(&z64_buf, ZIP64_EOCD_REC_SIZE_OFF);
    if rec_size < 44 {
        return Ok(None);
    }
    if read_u32(&z64_buf, ZIP64_EOCD_DISK_OFF) != 0
        || read_u32(&z64_buf, ZIP64_EOCD_CD_DISK_OFF) != 0
    {
        return Ok(None);
    }
    Ok(Some(Eocd {
        cd_size: read_u64(&z64_buf, ZIP64_EOCD_CD_SIZE_OFF),
        cd_offset: read_u64(&z64_buf, ZIP64_EOCD_CD_OFFSET_OFF),
    }))
}

fn read_central_directory<F>(
    read: &mut F,
    eocd: Eocd,
    file_size: u64,
) -> Result<Vec<ZipEntry>, ContainerError>
where
    F: FnMut(u64, usize) -> Result<Vec<u8>, ContainerError>,
{
    if eocd.cd_size > CD_MAX_BYTES {
        return Err(ContainerError::TooLarge(format!(
            "central directory too large: {} bytes",
            eocd.cd_size
        )));
    }
    let end = eocd
        .cd_offset
        .checked_add(eocd.cd_size)
        .ok_or_else(|| ContainerError::OutOfBounds("central directory offset overflow".into()))?;
    if end > file_size {
        return Err(ContainerError::OutOfBounds(
            "central directory outside file".into(),
        ));
    }
    if eocd.cd_size == 0 {
        return Ok(Vec::new());
    }
    let raw = read(eocd.cd_offset, eocd.cd_size as usize)?;
    if raw.len() as u64 != eocd.cd_size {
        return Err(ContainerError::OutOfBounds(
            "short central directory read".into(),
        ));
    }
    parse_central_directory(&raw)
}

/// Parses a raw central directory buffer directly (useful for fuzzing and unit tests).
pub fn parse_central_directory(raw: &[u8]) -> Result<Vec<ZipEntry>, ContainerError> {
    let mut entries = Vec::new();
    let mut cursor = 0usize;
    while cursor + CD_FIXED <= raw.len() {
        if read_u32(raw, cursor) != CD_SIG {
            return Err(ContainerError::InvalidFormat(
                "truncated central directory".into(),
            ));
        }
        let name_len = usize::from(read_u16(raw, cursor + CD_NAME_OFF));
        let extra_len = usize::from(read_u16(raw, cursor + CD_EXTRA_OFF));
        let comment_len = usize::from(read_u16(raw, cursor + CD_COMMENT_OFF));
        let remaining = raw.len() - (cursor + CD_FIXED);
        let var_len = name_len
            .checked_add(extra_len)
            .and_then(|v| v.checked_add(comment_len))
            .ok_or_else(|| ContainerError::OutOfBounds("entry length overflow".into()))?;
        if var_len > remaining {
            return Err(ContainerError::OutOfBounds(
                "central directory entry past end".into(),
            ));
        }

        if name_len > 0 {
            let name_start = cursor + CD_FIXED;
            let name_end = name_start + name_len;
            let name = String::from_utf8_lossy(&raw[name_start..name_end]).into_owned();
            if !name.ends_with('/') {
                let mut uncompressed_size = u64::from(read_u32(raw, cursor + CD_UNCOMP_OFF));
                let mut compressed_size = u64::from(read_u32(raw, cursor + CD_COMP_OFF));
                let mut local_header_offset = u64::from(read_u32(raw, cursor + CD_LHO_OFF));

                let need_uncomp = uncompressed_size == u64::from(ZIP64_U32);
                let need_comp = compressed_size == u64::from(ZIP64_U32);
                let need_lho = local_header_offset == u64::from(ZIP64_U32);
                if need_uncomp || need_comp || need_lho {
                    let extra = &raw[name_end..name_end + extra_len];
                    apply_zip64_extra(
                        extra,
                        need_uncomp.then_some(&mut uncompressed_size),
                        need_comp.then_some(&mut compressed_size),
                        need_lho.then_some(&mut local_header_offset),
                    )?;
                }

                entries.push(ZipEntry {
                    name,
                    method: read_u16(raw, cursor + CD_METHOD_OFF),
                    flags: read_u16(raw, cursor + CD_FLAGS_OFF),
                    crc32: read_u32(raw, cursor + CD_CRC_OFF),
                    compressed_size,
                    uncompressed_size,
                    local_header_offset,
                });
            }
        }

        cursor += CD_FIXED + var_len;
    }
    Ok(entries)
}

fn apply_zip64_extra(
    extra: &[u8],
    uncompressed: Option<&mut u64>,
    compressed: Option<&mut u64>,
    local_offset: Option<&mut u64>,
) -> Result<(), ContainerError> {
    let mut pos = 0usize;
    while pos + 4 <= extra.len() {
        let id = read_u16(extra, pos);
        let size = usize::from(read_u16(extra, pos + 2));
        let data_start = pos + 4;
        let data_end = data_start
            .checked_add(size)
            .ok_or_else(|| ContainerError::OutOfBounds("extra field overflow".into()))?;
        if data_end > extra.len() {
            return Err(ContainerError::OutOfBounds(
                "zip64 extra field past end".into(),
            ));
        }
        if id == ZIP64_EXTRA_ID {
            let field = &extra[data_start..data_end];
            let mut fpos = 0usize;
            if let Some(out) = uncompressed {
                if fpos + 8 > field.len() {
                    return Err(ContainerError::InvalidFormat(
                        "zip64 extra missing uncompressed size".into(),
                    ));
                }
                *out = read_u64(field, fpos);
                fpos += 8;
            }
            if let Some(out) = compressed {
                if fpos + 8 > field.len() {
                    return Err(ContainerError::InvalidFormat(
                        "zip64 extra missing compressed size".into(),
                    ));
                }
                *out = read_u64(field, fpos);
                fpos += 8;
            }
            if let Some(out) = local_offset {
                if fpos + 8 > field.len() {
                    return Err(ContainerError::InvalidFormat(
                        "zip64 extra missing local header offset".into(),
                    ));
                }
                *out = read_u64(field, fpos);
            }
            return Ok(());
        }
        pos = data_end;
    }
    Err(ContainerError::InvalidFormat(
        "zip64 sentinel present without zip64 extra field".into(),
    ))
}

#[inline]
fn read_u16(bytes: &[u8], off: usize) -> u16 {
    u16::from_le_bytes([bytes[off], bytes[off + 1]])
}

#[inline]
fn read_u32(bytes: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]])
}

#[inline]
fn read_u64(bytes: &[u8], off: usize) -> u64 {
    u64::from_le_bytes([
        bytes[off],
        bytes[off + 1],
        bytes[off + 2],
        bytes[off + 3],
        bytes[off + 4],
        bytes[off + 5],
        bytes[off + 6],
        bytes[off + 7],
    ])
}

#[cfg(test)]
mod tests {
    use super::*;

    fn push_entry(buf: &mut Vec<u8>, cd: &mut Vec<u8>, name: &str, data: &[u8], flags: u16) -> u64 {
        let lho = buf.len() as u64;
        let name_b = name.as_bytes();
        let crc = crc32(data);

        buf.extend_from_slice(&LF_SIG.to_le_bytes());
        buf.extend_from_slice(&20u16.to_le_bytes()); // version
        buf.extend_from_slice(&flags.to_le_bytes());
        buf.extend_from_slice(&METHOD_STORED.to_le_bytes());
        buf.extend_from_slice(&0u16.to_le_bytes()); // mod time
        buf.extend_from_slice(&0u16.to_le_bytes()); // mod date
        buf.extend_from_slice(&crc.to_le_bytes());
        buf.extend_from_slice(&(data.len() as u32).to_le_bytes());
        buf.extend_from_slice(&(data.len() as u32).to_le_bytes());
        buf.extend_from_slice(&(name_b.len() as u16).to_le_bytes());
        buf.extend_from_slice(&0u16.to_le_bytes()); // extra len
        buf.extend_from_slice(name_b);
        buf.extend_from_slice(data);

        cd.extend_from_slice(&CD_SIG.to_le_bytes());
        cd.extend_from_slice(&20u16.to_le_bytes()); // version made by
        cd.extend_from_slice(&20u16.to_le_bytes()); // version needed
        cd.extend_from_slice(&flags.to_le_bytes());
        cd.extend_from_slice(&METHOD_STORED.to_le_bytes());
        cd.extend_from_slice(&0u16.to_le_bytes());
        cd.extend_from_slice(&0u16.to_le_bytes());
        cd.extend_from_slice(&crc.to_le_bytes());
        cd.extend_from_slice(&(data.len() as u32).to_le_bytes());
        cd.extend_from_slice(&(data.len() as u32).to_le_bytes());
        cd.extend_from_slice(&(name_b.len() as u16).to_le_bytes());
        cd.extend_from_slice(&0u16.to_le_bytes()); // extra
        cd.extend_from_slice(&0u16.to_le_bytes()); // comment
        cd.extend_from_slice(&0u16.to_le_bytes()); // disk
        cd.extend_from_slice(&0u16.to_le_bytes()); // int attr
        cd.extend_from_slice(&0u32.to_le_bytes()); // ext attr
        cd.extend_from_slice(&(lho as u32).to_le_bytes());
        cd.extend_from_slice(name_b);
        lho
    }

    fn build_standard_zip(items: &[(&str, &[u8])]) -> Vec<u8> {
        let mut buf = Vec::new();
        let mut cd = Vec::new();
        for (name, data) in items {
            push_entry(&mut buf, &mut cd, name, data, 0);
        }
        let cd_offset = buf.len() as u32;
        let cd_size = cd.len() as u32;
        buf.extend_from_slice(&cd);
        buf.extend_from_slice(&EOCD_SIG.to_le_bytes());
        buf.extend_from_slice(&0u16.to_le_bytes()); // disk
        buf.extend_from_slice(&0u16.to_le_bytes()); // cd disk
        buf.extend_from_slice(&(items.len() as u16).to_le_bytes());
        buf.extend_from_slice(&(items.len() as u16).to_le_bytes());
        buf.extend_from_slice(&cd_size.to_le_bytes());
        buf.extend_from_slice(&cd_offset.to_le_bytes());
        buf.extend_from_slice(&0u16.to_le_bytes()); // comment len
        buf
    }

    fn slice_reader(data: &[u8]) -> impl FnMut(u64, usize) -> Result<Vec<u8>, ContainerError> + '_ {
        move |offset, len| {
            let start = offset as usize;
            let end = start
                .checked_add(len)
                .ok_or_else(|| ContainerError::OutOfBounds("range overflow".into()))?;
            if end > data.len() {
                return Err(ContainerError::OutOfBounds("read past end".into()));
            }
            Ok(data[start..end].to_vec())
        }
    }

    #[test]
    fn parses_standard_zip_and_predicts_1rtt_read() {
        let archive = build_standard_zip(&[
            ("dir/", b""),
            ("page01.jpg", b"hello-page-1"),
            ("page02.jpg", b"hello-page-2"),
        ]);
        let dir = ZipDirectory::open(&mut slice_reader(&archive), archive.len() as u64).unwrap();
        assert_eq!(dir.entries.len(), 2);
        assert_eq!(dir.entries[0].name, "page01.jpg");
        assert_eq!(dir.entries[1].name, "page02.jpg");

        let range = dir.predict_read_range(&dir.entries[0], None);
        let chunk = slice_reader(&archive)(range.offset, range.length as usize).unwrap();
        let payload_off = ZipDirectory::local_payload_offset(&chunk, &dir.entries[0]).unwrap();
        let payload = &chunk[payload_off..payload_off + dir.entries[0].compressed_size as usize];
        assert_eq!(payload, b"hello-page-1");
    }

    #[test]
    fn parses_synthetic_zip64_with_64bit_offsets() {
        // Synthetic >4 GiB archive layout without allocating 4 GiB in RAM.
        const BASE_OFFSET: u64 = 5 * 1024 * 1024 * 1024; // 5 GiB
        let big_entry_lho: u64 = 4_500_000_000;
        let big_entry_comp: u64 = 4_300_000_000;
        let big_entry_uncomp: u64 = 5_000_000_000;

        let mut cd = Vec::new();
        let name = b"huge.bin";
        let mut extra = Vec::new();
        extra.extend_from_slice(&ZIP64_EXTRA_ID.to_le_bytes());
        extra.extend_from_slice(&24u16.to_le_bytes());
        extra.extend_from_slice(&big_entry_uncomp.to_le_bytes());
        extra.extend_from_slice(&big_entry_comp.to_le_bytes());
        extra.extend_from_slice(&big_entry_lho.to_le_bytes());

        cd.extend_from_slice(&CD_SIG.to_le_bytes());
        cd.extend_from_slice(&45u16.to_le_bytes());
        cd.extend_from_slice(&45u16.to_le_bytes());
        cd.extend_from_slice(&0u16.to_le_bytes());
        cd.extend_from_slice(&METHOD_STORED.to_le_bytes());
        cd.extend_from_slice(&0u16.to_le_bytes());
        cd.extend_from_slice(&0u16.to_le_bytes());
        cd.extend_from_slice(&0u32.to_le_bytes());
        cd.extend_from_slice(&ZIP64_U32.to_le_bytes());
        cd.extend_from_slice(&ZIP64_U32.to_le_bytes());
        cd.extend_from_slice(&(name.len() as u16).to_le_bytes());
        cd.extend_from_slice(&(extra.len() as u16).to_le_bytes());
        cd.extend_from_slice(&0u16.to_le_bytes());
        cd.extend_from_slice(&0u16.to_le_bytes());
        cd.extend_from_slice(&0u16.to_le_bytes());
        cd.extend_from_slice(&0u32.to_le_bytes());
        cd.extend_from_slice(&ZIP64_U32.to_le_bytes());
        cd.extend_from_slice(name);
        cd.extend_from_slice(&extra);

        let cd_offset = BASE_OFFSET;
        let cd_size = cd.len() as u64;
        let z64_eocd_offset = cd_offset + cd_size;

        let mut tail = Vec::new();
        tail.extend_from_slice(&cd);

        // ZIP64 EOCD (56 bytes)
        tail.extend_from_slice(&ZIP64_EOCD_SIG.to_le_bytes());
        tail.extend_from_slice(&44u64.to_le_bytes());
        tail.extend_from_slice(&45u16.to_le_bytes());
        tail.extend_from_slice(&45u16.to_le_bytes());
        tail.extend_from_slice(&0u32.to_le_bytes());
        tail.extend_from_slice(&0u32.to_le_bytes());
        tail.extend_from_slice(&70_000u64.to_le_bytes()); // >65535 entries field
        tail.extend_from_slice(&70_000u64.to_le_bytes());
        tail.extend_from_slice(&cd_size.to_le_bytes());
        tail.extend_from_slice(&cd_offset.to_le_bytes());

        // ZIP64 EOCD Locator (20 bytes)
        tail.extend_from_slice(&ZIP64_EOCD_LOCATOR_SIG.to_le_bytes());
        tail.extend_from_slice(&0u32.to_le_bytes());
        tail.extend_from_slice(&z64_eocd_offset.to_le_bytes());
        tail.extend_from_slice(&1u32.to_le_bytes());

        // Standard EOCD with sentinels (22 bytes)
        tail.extend_from_slice(&EOCD_SIG.to_le_bytes());
        tail.extend_from_slice(&0u16.to_le_bytes());
        tail.extend_from_slice(&0u16.to_le_bytes());
        tail.extend_from_slice(&ZIP64_U16.to_le_bytes());
        tail.extend_from_slice(&ZIP64_U16.to_le_bytes());
        tail.extend_from_slice(&ZIP64_U32.to_le_bytes());
        tail.extend_from_slice(&ZIP64_U32.to_le_bytes());
        tail.extend_from_slice(&0u16.to_le_bytes());

        let total_size = BASE_OFFSET + tail.len() as u64;
        let mut reader = |offset: u64, len: usize| -> Result<Vec<u8>, ContainerError> {
            let mut out = vec![0u8; len];
            let req_end = offset + len as u64;
            if req_end > total_size {
                return Err(ContainerError::OutOfBounds("past synthetic tail".into()));
            }
            if req_end > BASE_OFFSET {
                let copy_start_abs = offset.max(BASE_OFFSET);
                let src_start = (copy_start_abs - BASE_OFFSET) as usize;
                let dst_start = (copy_start_abs - offset) as usize;
                let copy_len = (req_end - copy_start_abs) as usize;
                out[dst_start..dst_start + copy_len]
                    .copy_from_slice(&tail[src_start..src_start + copy_len]);
            }
            Ok(out)
        };

        let dir = ZipDirectory::open(&mut reader, total_size).unwrap();
        assert_eq!(dir.entries.len(), 1);
        let e = &dir.entries[0];
        assert_eq!(e.name, "huge.bin");
        assert!(e.is_zip64());
        assert_eq!(e.uncompressed_size, big_entry_uncomp);
        assert_eq!(e.compressed_size, big_entry_comp);
        assert_eq!(e.local_header_offset, big_entry_lho);
    }

    #[test]
    fn index_round_trips_and_detects_corruption() {
        let archive = build_standard_zip(&[("a.jpg", b"123"), ("b.png", b"4567")]);
        let dir = ZipDirectory::open(&mut slice_reader(&archive), archive.len() as u64).unwrap();
        let bytes = dir.to_bytes();
        let restored = ZipDirectory::from_bytes(&bytes).unwrap();
        assert_eq!(dir, restored);

        let mut corrupt = bytes.clone();
        corrupt[10] ^= 0xFF;
        assert!(ZipDirectory::from_bytes(&corrupt).is_err());
    }

    #[test]
    fn hostile_truncated_and_overflowing_inputs_never_panic() {
        assert!(ZipDirectory::open(&mut slice_reader(b""), 0).is_err());
        assert!(ZipDirectory::open(&mut slice_reader(b"PK\x05\x06"), 4).is_err());
        assert!(ZipDirectory::from_bytes(b"AXZ1").is_err());
        assert!(parse_central_directory(b"PK\x01\x02short").is_ok());

        let mut bad_cd = Vec::new();
        bad_cd.extend_from_slice(&CD_SIG.to_le_bytes());
        bad_cd.resize(CD_FIXED, 0);
        // Set huge name_len = 0xFFFF
        bad_cd[CD_NAME_OFF..CD_NAME_OFF + 2].copy_from_slice(&0xFFFFu16.to_le_bytes());
        assert!(parse_central_directory(&bad_cd).is_err());

        // Zip64 sentinel without locator
        let mut archive = build_standard_zip(&[("a.jpg", b"1")]);
        let eocd_at = archive.len() - EOCD_LEN;
        archive[eocd_at + EOCD_OFFSET_OFF..eocd_at + EOCD_OFFSET_OFF + 4]
            .copy_from_slice(&ZIP64_U32.to_le_bytes());
        assert!(ZipDirectory::open(&mut slice_reader(&archive), archive.len() as u64).is_err());
    }
}
