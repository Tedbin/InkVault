//! C-ABI exports matching `native/absx-vfs/include/absx_vfs.h`.

use std::ffi::{c_char, c_void, CStr};
use std::io;
use std::path::PathBuf;
use std::slice;
use std::sync::Arc;

use absx_cache::{CacheConfig, Priority, RangeBackend, SparseBlockCache};

/// Priority hint matching `AbsxPriority` in `absx_vfs.h`.
#[repr(C)]
#[allow(non_camel_case_types)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AbsxPriority {
    ABSX_PRIO_VISIBLE = 0,
    ABSX_PRIO_HEADER = 1,
    ABSX_PRIO_PREFETCH = 2,
    ABSX_PRIO_COVER = 3,
}

impl From<AbsxPriority> for Priority {
    fn from(value: AbsxPriority) -> Self {
        match value {
            AbsxPriority::ABSX_PRIO_VISIBLE => Priority::Visible,
            AbsxPriority::ABSX_PRIO_HEADER => Priority::Header,
            AbsxPriority::ABSX_PRIO_PREFETCH => Priority::Prefetch,
            AbsxPriority::ABSX_PRIO_COVER => Priority::Cover,
        }
    }
}

/// Exact-or-error backend read callback matching `AbsxBackendReadFn`.
pub type AbsxBackendReadFn =
    Option<unsafe extern "C" fn(ctx: *mut c_void, offset: u64, dst: *mut u8, len: usize) -> i64>;

/// Backend close callback matching `AbsxBackendCloseFn`.
pub type AbsxBackendCloseFn = Option<unsafe extern "C" fn(ctx: *mut c_void)>;

/// Stream metrics struct matching `AbsxStreamMetrics`.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct AbsxStreamMetrics {
    pub bytes_per_sec: u64,
    pub l1_hit_bytes: u64,
    pub l2_hit_bytes: u64,
    pub net_fetched_bytes: u64,
    pub in_flight_credits: u32,
}

struct CallbackBackend {
    read_fn: unsafe extern "C" fn(ctx: *mut c_void, offset: u64, dst: *mut u8, len: usize) -> i64,
    close_fn: AbsxBackendCloseFn,
    ctx: *mut c_void,
}

// Safety: C callers providing a callback backend to `absx_stream_create_callback` are responsible
// for ensuring `ctx`/`read_fn`/`close_fn` are thread-safe for concurrent ranged reads.
unsafe impl Send for CallbackBackend {}
unsafe impl Sync for CallbackBackend {}

impl RangeBackend for CallbackBackend {
    fn read_exact(&self, offset: u64, dst: &mut [u8]) -> io::Result<()> {
        let len = dst.len();
        let rc = unsafe { (self.read_fn)(self.ctx, offset, dst.as_mut_ptr(), len) };
        if rc < 0 {
            return Err(io::Error::other(format!("backend read failed: {rc}")));
        }
        if (rc as usize) != len {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                format!("backend short read: got {rc}, expected {len}"),
            ));
        }
        Ok(())
    }
}

impl Drop for CallbackBackend {
    fn drop(&mut self) {
        if let Some(close_fn) = self.close_fn {
            unsafe { close_fn(self.ctx) };
        }
    }
}

/// Opaque stream handle matching `typedef struct AbsxStream AbsxStream;`.
pub struct AbsxStream {
    cache: SparseBlockCache,
}

/// Converts an optional nullable C string pointer into `Option<String>`.
unsafe fn opt_cstr_to_string(ptr: *const c_char) -> Option<String> {
    if ptr.is_null() {
        return None;
    }
    let s = CStr::from_ptr(ptr).to_str().ok()?;
    if s.is_empty() {
        None
    } else {
        Some(s.to_owned())
    }
}

/// Creates a cached stream backed by an arbitrary callback (JVM RangeTransport, file, or SMB).
///
/// # Safety
/// - `read_fn` and `close_fn` must be thread-safe for concurrent ranged reads using `ctx`.
/// - `cache_dir` and `cache_key`, if non-null, must point to valid NUL-terminated C strings.
#[no_mangle]
pub unsafe extern "C" fn absx_stream_create_callback(
    file_size: u64,
    read_fn: AbsxBackendReadFn,
    close_fn: AbsxBackendCloseFn,
    ctx: *mut c_void,
    cache_dir: *const c_char,
    cache_key: *const c_char,
) -> *mut AbsxStream {
    let Some(read_fn) = read_fn else {
        return std::ptr::null_mut();
    };
    let backend = Arc::new(CallbackBackend {
        read_fn,
        close_fn,
        ctx,
    });
    let config = CacheConfig {
        cache_dir: opt_cstr_to_string(cache_dir).map(PathBuf::from),
        cache_key: opt_cstr_to_string(cache_key),
        ..CacheConfig::default()
    };
    match SparseBlockCache::new(file_size, backend, config) {
        Ok(cache) => Box::into_raw(Box::new(AbsxStream { cache })),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Destroys a stream created by `absx_stream_create_callback`. Safe on NULL.
///
/// # Safety
/// `stream` must be null or a valid pointer previously returned by `absx_stream_create_callback`
/// and not yet destroyed.
#[no_mangle]
pub unsafe extern "C" fn absx_stream_destroy(stream: *mut AbsxStream) {
    if !stream.is_null() {
        drop(Box::from_raw(stream));
    }
}

/// Returns total logical file size in bytes, or 0 if `stream` is NULL.
///
/// # Safety
/// `stream` must be null or a valid live `AbsxStream` pointer.
#[no_mangle]
pub unsafe extern "C" fn absx_stream_size(stream: *const AbsxStream) -> u64 {
    if stream.is_null() {
        0
    } else {
        (*stream).cache.size()
    }
}

/// Reads exactly `len` bytes starting at `offset` into `dst`.
/// Returns bytes read (>= 0) or negative error code on failure/EOF.
///
/// # Safety
/// - `stream` must be null or a valid live `AbsxStream` pointer.
/// - If `len > 0`, `dst` must be writable for at least `len` bytes.
#[no_mangle]
pub unsafe extern "C" fn absx_stream_pread_exact(
    stream: *mut AbsxStream,
    offset: u64,
    dst: *mut u8,
    len: usize,
    prio: AbsxPriority,
) -> i64 {
    if stream.is_null() || (len > 0 && dst.is_null()) {
        return -1;
    }
    let buf = if len == 0 {
        &mut []
    } else {
        slice::from_raw_parts_mut(dst, len)
    };
    match (*stream).cache.pread_exact(offset, buf, prio.into()) {
        Ok(()) => i64::try_from(len).unwrap_or(-1),
        Err(_) => -1,
    }
}

/// Returns true if all blocks covering `[offset, offset + len)` are resident in L1 or L2.
///
/// # Safety
/// `stream` must be null or a valid live `AbsxStream` pointer.
#[no_mangle]
pub unsafe extern "C" fn absx_stream_is_range_cached(
    stream: *const AbsxStream,
    offset: u64,
    len: usize,
) -> bool {
    if stream.is_null() {
        return false;
    }
    (*stream).cache.is_range_cached(offset, len)
}

/// Queues a non-blocking background prefetch hint for `[offset, offset + len)`.
///
/// # Safety
/// `stream` must be null or a valid live `AbsxStream` pointer.
#[no_mangle]
pub unsafe extern "C" fn absx_stream_prefetch_hint(
    stream: *mut AbsxStream,
    offset: u64,
    len: usize,
) {
    if !stream.is_null() {
        (*stream).cache.prefetch_hint(offset, len);
    }
}

/// Immediately cancels any in-progress or queued background prefetch.
///
/// # Safety
/// `stream` must be null or a valid live `AbsxStream` pointer.
#[no_mangle]
pub unsafe extern "C" fn absx_stream_cancel_prefetch(stream: *mut AbsxStream) {
    if !stream.is_null() {
        (*stream).cache.cancel_prefetch();
    }
}

/// Copies a metrics snapshot into `out`. Safe if either pointer is NULL.
///
/// # Safety
/// `stream` must be null or a valid live `AbsxStream` pointer, and `out` must be null or a valid
/// writable pointer to `AbsxStreamMetrics`.
#[no_mangle]
pub unsafe extern "C" fn absx_stream_metrics(
    stream: *const AbsxStream,
    out: *mut AbsxStreamMetrics,
) {
    if stream.is_null() || out.is_null() {
        return;
    }
    let m = (*stream).cache.metrics();
    *out = AbsxStreamMetrics {
        bytes_per_sec: m.bytes_per_sec,
        l1_hit_bytes: m.l1_hit_bytes,
        l2_hit_bytes: m.l2_hit_bytes,
        net_fetched_bytes: m.net_fetched_bytes,
        in_flight_credits: m.in_flight_credits,
    };
}

#[cfg(test)]
mod tests {
    use super::*;
    use absx_cache::{BLOCK_SIZE, HEADER_SUB_BLOCK_SIZE};
    use std::ffi::CString;
    use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
    use std::time::{Duration, Instant};

    struct TestCtx {
        data: Vec<u8>,
        read_calls: AtomicU64,
        read_bytes: AtomicU64,
        closed: AtomicBool,
    }

    unsafe extern "C" fn test_read(ctx: *mut c_void, offset: u64, dst: *mut u8, len: usize) -> i64 {
        let ctx = &*(ctx as *const TestCtx);
        ctx.read_calls.fetch_add(1, Ordering::SeqCst);
        ctx.read_bytes.fetch_add(len as u64, Ordering::SeqCst);
        let start = offset as usize;
        let end = start + len;
        if end > ctx.data.len() {
            return -1;
        }
        std::ptr::copy_nonoverlapping(ctx.data.as_ptr().add(start), dst, len);
        len as i64
    }

    unsafe extern "C" fn test_close(ctx: *mut c_void) {
        let ctx = &*(ctx as *const TestCtx);
        ctx.closed.store(true, Ordering::SeqCst);
    }

    #[test]
    fn capi_round_trip_read_cache_prefetch_metrics_and_close() {
        let size = BLOCK_SIZE * 2;
        let data: Vec<u8> = (0..size).map(|i| ((i * 13 + 7) & 0xFF) as u8).collect();
        let ctx = Box::new(TestCtx {
            data: data.clone(),
            read_calls: AtomicU64::new(0),
            read_bytes: AtomicU64::new(0),
            closed: AtomicBool::new(false),
        });
        let ctx_ptr: *const TestCtx = &*ctx;

        let dir = std::env::temp_dir().join(format!(
            "absx-capi-test-{}-{}",
            std::process::id(),
            Instant::now().elapsed().as_nanos()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let c_dir = CString::new(dir.to_str().unwrap()).unwrap();
        let c_key = CString::new("capi-book").unwrap();

        unsafe {
            let stream = absx_stream_create_callback(
                size as u64,
                Some(test_read),
                Some(test_close),
                ctx_ptr as *mut c_void,
                c_dir.as_ptr(),
                c_key.as_ptr(),
            );
            assert!(!stream.is_null());
            assert_eq!(absx_stream_size(stream), size as u64);

            // Header short read should fetch 64 KiB, not 512 KiB.
            let mut hdr = vec![0u8; 256];
            let rc = absx_stream_pread_exact(
                stream,
                0,
                hdr.as_mut_ptr(),
                hdr.len(),
                AbsxPriority::ABSX_PRIO_HEADER,
            );
            assert_eq!(rc, 256);
            assert_eq!(hdr, data[0..256]);
            assert_eq!(
                ctx.read_bytes.load(Ordering::SeqCst),
                HEADER_SUB_BLOCK_SIZE as u64
            );

            // Visible read hits full block path and caches block 0.
            let mut page = vec![0u8; 4096];
            let rc2 = absx_stream_pread_exact(
                stream,
                1024,
                page.as_mut_ptr(),
                page.len(),
                AbsxPriority::ABSX_PRIO_VISIBLE,
            );
            assert_eq!(rc2, 4096);
            assert_eq!(page, data[1024..1024 + 4096]);
            assert!(absx_stream_is_range_cached(stream, 0, BLOCK_SIZE));

            // Prefetch block 1.
            absx_stream_prefetch_hint(stream, BLOCK_SIZE as u64, BLOCK_SIZE);
            let deadline = Instant::now() + Duration::from_secs(2);
            while !absx_stream_is_range_cached(stream, BLOCK_SIZE as u64, BLOCK_SIZE)
                && Instant::now() < deadline
            {
                std::thread::sleep(Duration::from_millis(10));
            }
            assert!(absx_stream_is_range_cached(
                stream,
                BLOCK_SIZE as u64,
                BLOCK_SIZE
            ));
            absx_stream_cancel_prefetch(stream);

            // Metrics check.
            let mut metrics = AbsxStreamMetrics::default();
            absx_stream_metrics(stream, &mut metrics);
            assert!(metrics.net_fetched_bytes >= (BLOCK_SIZE * 2) as u64);

            // Out-of-bounds read returns negative error.
            let mut oob = [0u8; 16];
            assert!(
                absx_stream_pread_exact(
                    stream,
                    size as u64,
                    oob.as_mut_ptr(),
                    oob.len(),
                    AbsxPriority::ABSX_PRIO_VISIBLE,
                ) < 0
            );

            assert!(!ctx.closed.load(Ordering::SeqCst));
            absx_stream_destroy(stream);
            assert!(ctx.closed.load(Ordering::SeqCst));
        }

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn capi_null_pointers_are_safe() {
        unsafe {
            assert!(absx_stream_create_callback(
                100,
                None,
                None,
                std::ptr::null_mut(),
                std::ptr::null(),
                std::ptr::null()
            )
            .is_null());
            assert_eq!(absx_stream_size(std::ptr::null()), 0);
            assert!(!absx_stream_is_range_cached(std::ptr::null(), 0, 10));
            assert_eq!(
                absx_stream_pread_exact(
                    std::ptr::null_mut(),
                    0,
                    std::ptr::null_mut(),
                    10,
                    AbsxPriority::ABSX_PRIO_VISIBLE
                ),
                -1
            );
            absx_stream_prefetch_hint(std::ptr::null_mut(), 0, 10);
            absx_stream_cancel_prefetch(std::ptr::null_mut());
            let mut m = AbsxStreamMetrics::default();
            absx_stream_metrics(std::ptr::null(), &mut m);
            absx_stream_destroy(std::ptr::null_mut());
        }
    }
}
