//! C-ABI end-to-end streaming, preemption, L2 reuse, and 200-page flip stress tests
//! for `absx-vfs-capi` (`FPDFAvail`-style segmented remote PDF reads).

use std::ffi::{c_void, CString};
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use absx_vfs_capi::{
    absx_stream_cancel_prefetch, absx_stream_create_callback, absx_stream_destroy,
    absx_stream_is_range_cached, absx_stream_metrics, absx_stream_pread_exact,
    absx_stream_prefetch_hint, absx_stream_size, AbsxPriority, AbsxStream, AbsxStreamMetrics,
};

const BLOCK_SIZE: usize = 512 * 1024;
const HEADER_SUB_BLOCK_SIZE: usize = 64 * 1024;

#[derive(Clone, Copy)]
struct StreamPtr(*mut AbsxStream);

impl StreamPtr {
    fn as_ptr(self) -> *mut AbsxStream {
        self.0
    }
}

// Safety: `AbsxStream` wraps a thread-safe `SparseBlockCache`. Every test joins all worker
// threads before calling `absx_stream_destroy`.
unsafe impl Send for StreamPtr {}
unsafe impl Sync for StreamPtr {}

struct TempDirGuard {
    path: PathBuf,
}

impl TempDirGuard {
    fn new(prefix: &str) -> Self {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let path = std::env::temp_dir().join(format!("{prefix}-{}-{nanos}", std::process::id()));
        let _ = fs::remove_dir_all(&path);
        fs::create_dir_all(&path).expect("create temp dir");
        Self { path }
    }

    fn c_path(&self) -> CString {
        CString::new(self.path.to_str().expect("utf-8 temp path")).expect("valid CString")
    }
}

impl Drop for TempDirGuard {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}

fn make_synthetic_pdf(size: usize) -> Vec<u8> {
    let mut data: Vec<u8> = (0..size)
        .map(|i| ((i.wrapping_mul(31).wrapping_add(i >> 7).wrapping_add(17)) & 0xFF) as u8)
        .collect();
    let header = b"%PDF-1.7\n%\xE2\xE3\xCF\xD3\n";
    if data.len() >= header.len() {
        data[..header.len()].copy_from_slice(header);
    }
    let trailer = b"\ntrailer\n<< /Size 2048 /Root 1 0 R >>\nstartxref\n123456\n%%EOF\n";
    if data.len() >= trailer.len() {
        let start = data.len() - trailer.len();
        data[start..].copy_from_slice(trailer);
    }
    data
}

struct BackendCtx {
    data: Arc<Vec<u8>>,
    read_calls: AtomicU64,
    read_bytes: AtomicU64,
    close_calls: AtomicU64,
    jitter_us: u64,
}

impl BackendCtx {
    fn new(data: Arc<Vec<u8>>, jitter_us: u64) -> Self {
        Self {
            data,
            read_calls: AtomicU64::new(0),
            read_bytes: AtomicU64::new(0),
            close_calls: AtomicU64::new(0),
            jitter_us,
        }
    }
}

unsafe extern "C" fn backend_read(
    ctx: *mut c_void,
    offset: u64,
    dst: *mut u8,
    len: usize,
) -> i64 {
    let ctx = &*(ctx as *const BackendCtx);
    let call_idx = ctx.read_calls.fetch_add(1, Ordering::SeqCst);
    ctx.read_bytes.fetch_add(len as u64, Ordering::SeqCst);
    if ctx.jitter_us > 0 && call_idx.is_multiple_of(3) {
        thread::sleep(Duration::from_micros(ctx.jitter_us));
    }
    let Ok(start) = usize::try_from(offset) else {
        return -1;
    };
    let Some(end) = start.checked_add(len) else {
        return -1;
    };
    if end > ctx.data.len() {
        return -1;
    }
    std::ptr::copy_nonoverlapping(ctx.data.as_ptr().add(start), dst, len);
    i64::try_from(len).unwrap_or(-1)
}

unsafe extern "C" fn backend_close(ctx: *mut c_void) {
    let ctx = &*(ctx as *const BackendCtx);
    ctx.close_calls.fetch_add(1, Ordering::SeqCst);
}

struct GatedBackendCtx {
    data: Arc<Vec<u8>>,
    read_calls: AtomicU64,
    close_calls: AtomicU64,
    first_read_started: (Mutex<bool>, Condvar),
    gate_open: (Mutex<bool>, Condvar),
    gate_armed: AtomicBool,
}

impl GatedBackendCtx {
    fn new(data: Arc<Vec<u8>>) -> Self {
        Self {
            data,
            read_calls: AtomicU64::new(0),
            close_calls: AtomicU64::new(0),
            first_read_started: (Mutex::new(false), Condvar::new()),
            gate_open: (Mutex::new(false), Condvar::new()),
            gate_armed: AtomicBool::new(true),
        }
    }

    fn wait_first_read_started(&self, timeout: Duration) -> bool {
        let (lock, cvar) = &self.first_read_started;
        let guard = lock.lock().unwrap_or_else(|e| e.into_inner());
        let (guard, _) = cvar
            .wait_timeout_while(guard, timeout, |started| !*started)
            .unwrap_or_else(|e| e.into_inner());
        *guard
    }

    fn open_gate(&self) {
        let (lock, cvar) = &self.gate_open;
        let mut open = lock.lock().unwrap_or_else(|e| e.into_inner());
        *open = true;
        cvar.notify_all();
    }
}

unsafe extern "C" fn gated_backend_read(
    ctx: *mut c_void,
    offset: u64,
    dst: *mut u8,
    len: usize,
) -> i64 {
    let ctx = &*(ctx as *const GatedBackendCtx);
    ctx.read_calls.fetch_add(1, Ordering::SeqCst);

    if ctx.gate_armed.swap(false, Ordering::SeqCst) {
        {
            let (lock, cvar) = &ctx.first_read_started;
            let mut started = lock.lock().unwrap_or_else(|e| e.into_inner());
            *started = true;
            cvar.notify_all();
        }
        let (lock, cvar) = &ctx.gate_open;
        let open = lock.lock().unwrap_or_else(|e| e.into_inner());
        let _ = cvar
            .wait_timeout_while(open, Duration::from_secs(5), |is_open| !*is_open)
            .unwrap_or_else(|e| e.into_inner());
    }

    let Ok(start) = usize::try_from(offset) else {
        return -1;
    };
    let Some(end) = start.checked_add(len) else {
        return -1;
    };
    if end > ctx.data.len() {
        return -1;
    }
    std::ptr::copy_nonoverlapping(ctx.data.as_ptr().add(start), dst, len);
    i64::try_from(len).unwrap_or(-1)
}

unsafe extern "C" fn gated_backend_close(ctx: *mut c_void) {
    let ctx = &*(ctx as *const GatedBackendCtx);
    ctx.close_calls.fetch_add(1, Ordering::SeqCst);
}

#[test]
fn pdf_avail_non_linearized_segmented_fetch_and_cache_reuse() {
    let file_size = BLOCK_SIZE * 12; // 6 MiB synthetic non-linearized PDF
    let data = Arc::new(make_synthetic_pdf(file_size));
    let ctx = Box::new(BackendCtx::new(Arc::clone(&data), 0));
    let ctx_ptr: *const BackendCtx = &*ctx;

    let temp = TempDirGuard::new("absx-m2bb-pdf-avail");
    let c_dir = temp.c_path();
    let c_key = CString::new("non-linearized-pdf").expect("valid key");

    // Segments mimicking FPDFAvail lock-free segmented pulls:
    // 1. Middle object stream spanning block boundary (blocks 3 & 4)
    let objstm_off = (BLOCK_SIZE * 4 - 4096) as u64;
    let objstm_len = 16 * 1024;
    // 2. Embedded font segment (block 7)
    let font_off = (BLOCK_SIZE * 7 + 8192) as u64;
    let font_len = 32 * 1024;
    // 3. Tail xref + trailer (block 11)
    let xref_off = (file_size - 8192) as u64;
    let xref_len = 8192;

    unsafe {
        let stream = absx_stream_create_callback(
            file_size as u64,
            Some(backend_read),
            Some(backend_close),
            ctx_ptr as *mut c_void,
            c_dir.as_ptr(),
            c_key.as_ptr(),
        );
        assert!(!stream.is_null());
        assert_eq!(absx_stream_size(stream), file_size as u64);

        // Short header probe uses 64 KiB sub-block rather than full 512 KiB block.
        let mut hdr = vec![0u8; 64];
        let rc = absx_stream_pread_exact(
            stream,
            0,
            hdr.as_mut_ptr(),
            hdr.len(),
            AbsxPriority::ABSX_PRIO_HEADER,
        );
        assert_eq!(rc, hdr.len() as i64);
        assert_eq!(hdr, data[..hdr.len()]);
        assert_eq!(
            ctx.read_bytes.load(Ordering::SeqCst),
            HEADER_SUB_BLOCK_SIZE as u64
        );

        // Before fetching, none of the target PDF segments are cached.
        assert!(!absx_stream_is_range_cached(stream, objstm_off, objstm_len));
        assert!(!absx_stream_is_range_cached(stream, font_off, font_len));
        assert!(!absx_stream_is_range_cached(stream, xref_off, xref_len));

        // Queue tail xref prefetch and concurrently pull object stream + font segment.
        absx_stream_prefetch_hint(stream, xref_off, xref_len);

        let stream_ptr = StreamPtr(stream);
        let data_obj = Arc::clone(&data);
        let t_obj = thread::spawn(move || {
            let s = stream_ptr;
            let mut buf = vec![0u8; objstm_len];
            let rc = absx_stream_pread_exact(
                s.as_ptr(),
                objstm_off,
                buf.as_mut_ptr(),
                buf.len(),
                AbsxPriority::ABSX_PRIO_VISIBLE,
            );
            assert_eq!(rc, objstm_len as i64);
            let start = objstm_off as usize;
            assert_eq!(buf, data_obj[start..start + objstm_len]);
        });

        let data_font = Arc::clone(&data);
        let t_font = thread::spawn(move || {
            let s = stream_ptr;
            let mut buf = vec![0u8; font_len];
            let rc = absx_stream_pread_exact(
                s.as_ptr(),
                font_off,
                buf.as_mut_ptr(),
                buf.len(),
                AbsxPriority::ABSX_PRIO_VISIBLE,
            );
            assert_eq!(rc, font_len as i64);
            let start = font_off as usize;
            assert_eq!(buf, data_font[start..start + font_len]);
        });

        t_obj.join().expect("objstm thread");
        t_font.join().expect("font thread");

        let deadline = Instant::now() + Duration::from_secs(5);
        while !absx_stream_is_range_cached(stream, xref_off, xref_len) && Instant::now() < deadline
        {
            thread::sleep(Duration::from_millis(5));
        }

        assert!(absx_stream_is_range_cached(stream, objstm_off, objstm_len));
        assert!(absx_stream_is_range_cached(stream, font_off, font_len));
        assert!(absx_stream_is_range_cached(stream, xref_off, xref_len));

        let mut before = AbsxStreamMetrics::default();
        absx_stream_metrics(stream, &mut before);

        // Second reads must hit L1/L2 100% with zero growth in net_fetched_bytes.
        for &(off, len) in &[
            (objstm_off, objstm_len),
            (font_off, font_len),
            (xref_off, xref_len),
        ] {
            let mut buf = vec![0u8; len];
            let rc = absx_stream_pread_exact(
                stream,
                off,
                buf.as_mut_ptr(),
                buf.len(),
                AbsxPriority::ABSX_PRIO_VISIBLE,
            );
            assert_eq!(rc, len as i64);
            let start = off as usize;
            assert_eq!(buf, data[start..start + len]);
        }

        let mut after = AbsxStreamMetrics::default();
        absx_stream_metrics(stream, &mut after);
        assert_eq!(after.net_fetched_bytes, before.net_fetched_bytes);
        assert!(
            after.l1_hit_bytes + after.l2_hit_bytes > before.l1_hit_bytes + before.l2_hit_bytes
        );
        assert_eq!(after.in_flight_credits, 0);

        absx_stream_destroy(stream);
        assert_eq!(ctx.close_calls.load(Ordering::SeqCst), 1);
    }
}

#[test]
fn visible_vs_cover_concurrent_preemption_and_cancel_prefetch() {
    // Part A: Deterministic immediate cancellation of queued prefetch blocks.
    {
        let file_size = BLOCK_SIZE * 10;
        let data = Arc::new(make_synthetic_pdf(file_size));
        let ctx = Box::new(GatedBackendCtx::new(Arc::clone(&data)));
        let ctx_ptr: *const GatedBackendCtx = &*ctx;

        unsafe {
            let stream = absx_stream_create_callback(
                file_size as u64,
                Some(gated_backend_read),
                Some(gated_backend_close),
                ctx_ptr as *mut c_void,
                std::ptr::null(),
                std::ptr::null(),
            );
            assert!(!stream.is_null());

            // Queue prefetch for blocks 0..8; block 0 pauses inside the backend callback.
            absx_stream_prefetch_hint(stream, 0, BLOCK_SIZE * 8);
            assert!(
                ctx.wait_first_read_started(Duration::from_secs(5)),
                "prefetch worker did not start first block read"
            );

            // Cancel while block 0 is still in flight, then release the gate.
            absx_stream_cancel_prefetch(stream);
            ctx.open_gate();

            // Wait until block 0 finishes caching.
            let deadline = Instant::now() + Duration::from_secs(5);
            while !absx_stream_is_range_cached(stream, 0, BLOCK_SIZE) && Instant::now() < deadline {
                thread::sleep(Duration::from_millis(5));
            }
            thread::sleep(Duration::from_millis(50));

            assert_eq!(
                ctx.read_calls.load(Ordering::SeqCst),
                1,
                "cancelled prefetch must not fetch subsequent blocks"
            );
            for block_idx in 1..8usize {
                assert!(!absx_stream_is_range_cached(
                    stream,
                    (block_idx * BLOCK_SIZE) as u64,
                    BLOCK_SIZE
                ));
            }

            absx_stream_destroy(stream);
            assert_eq!(ctx.close_calls.load(Ordering::SeqCst), 1);
        }
    }

    // Part B: 50 concurrent ABSX_PRIO_COVER reads vs high-frequency ABSX_PRIO_VISIBLE reads.
    {
        let num_blocks = 16usize;
        let file_size = BLOCK_SIZE * num_blocks;
        let data = Arc::new(make_synthetic_pdf(file_size));
        let ctx = Box::new(BackendCtx::new(Arc::clone(&data), 150));
        let ctx_ptr: *const BackendCtx = &*ctx;

        unsafe {
            let stream = absx_stream_create_callback(
                file_size as u64,
                Some(backend_read),
                Some(backend_close),
                ctx_ptr as *mut c_void,
                std::ptr::null(),
                std::ptr::null(),
            );
            assert!(!stream.is_null());

            let stream_ptr = StreamPtr(stream);
            let done_covers = Arc::new(AtomicU64::new(0));
            let done_visible = Arc::new(AtomicU64::new(0));
            let stop_prefetch = Arc::new(AtomicBool::new(false));
            let mut handles = Vec::new();

            // 50 concurrent cover/thumbnail reads distributed across 5 worker threads.
            for worker_id in 0..5usize {
                let s = stream_ptr;
                let data_c = Arc::clone(&data);
                let done_c = Arc::clone(&done_covers);
                handles.push(thread::spawn(move || {
                    for i in 0..10usize {
                        let req_idx = worker_id * 10 + i;
                        let block = req_idx % num_blocks;
                        let inner_off = (req_idx * 4099) % (BLOCK_SIZE / 2);
                        let off = block * BLOCK_SIZE + inner_off;
                        let len = 16 * 1024 + (req_idx % 4) * 8192;
                        let mut buf = vec![0u8; len];
                        let rc = absx_stream_pread_exact(
                            s.as_ptr(),
                            off as u64,
                            buf.as_mut_ptr(),
                            buf.len(),
                            AbsxPriority::ABSX_PRIO_COVER,
                        );
                        assert_eq!(rc, len as i64);
                        assert_eq!(buf, data_c[off..off + len]);
                        done_c.fetch_add(1, Ordering::Relaxed);
                    }
                }));
            }

            // 4 high-frequency visible page reader threads (120 reads total).
            for worker_id in 0..4usize {
                let s = stream_ptr;
                let data_v = Arc::clone(&data);
                let done_v = Arc::clone(&done_visible);
                handles.push(thread::spawn(move || {
                    for i in 0..30usize {
                        let block = (worker_id * 3 + i) % num_blocks;
                        let inner_off = (i * 2048) % (BLOCK_SIZE / 2);
                        let off = block * BLOCK_SIZE + inner_off;
                        let len = 32 * 1024;
                        let mut buf = vec![0u8; len];
                        let rc = absx_stream_pread_exact(
                            s.as_ptr(),
                            off as u64,
                            buf.as_mut_ptr(),
                            buf.len(),
                            AbsxPriority::ABSX_PRIO_VISIBLE,
                        );
                        assert_eq!(rc, len as i64);
                        assert_eq!(buf, data_v[off..off + len]);
                        done_v.fetch_add(1, Ordering::Relaxed);
                    }
                }));
            }

            // Prefetch churn + cancel coordinator thread.
            let stop_p = Arc::clone(&stop_prefetch);
            let prefetch_handle = thread::spawn(move || {
                let s = stream_ptr;
                let mut step = 0usize;
                while !stop_p.load(Ordering::Acquire) {
                    let block = step % num_blocks;
                    absx_stream_prefetch_hint(s.as_ptr(), (block * BLOCK_SIZE) as u64, BLOCK_SIZE * 2);
                    if step % 2 == 1 {
                        absx_stream_cancel_prefetch(s.as_ptr());
                    }
                    step += 1;
                    thread::yield_now();
                }
            });

            for h in handles {
                h.join().expect("reader thread panicked");
            }
            stop_prefetch.store(true, Ordering::Release);
            prefetch_handle.join().expect("prefetch thread panicked");

            assert_eq!(done_covers.load(Ordering::SeqCst), 50);
            assert_eq!(done_visible.load(Ordering::SeqCst), 120);

            let mut metrics = AbsxStreamMetrics::default();
            absx_stream_metrics(stream, &mut metrics);
            assert_eq!(metrics.in_flight_credits, 0);
            assert!(metrics.net_fetched_bytes > 0);

            absx_stream_destroy(stream);
            assert_eq!(ctx.close_calls.load(Ordering::SeqCst), 1);
        }
    }
}

#[test]
fn cross_restart_l2_sparse_reuse_and_200_page_flip_zero_leak() {
    // Part A: Cross-restart L2 sparse cache reuse.
    {
        let file_size = BLOCK_SIZE * 12;
        let data = Arc::new(make_synthetic_pdf(file_size));
        let temp = TempDirGuard::new("absx-m2bb-l2-reuse");
        let c_dir = temp.c_path();
        let c_key = CString::new("pdf-l2-reuse-key").expect("valid key");

        let segments = [
            (0usize, 16 * 1024usize),                       // block 0 (header)
            (BLOCK_SIZE * 5 + 4096, 32 * 1024usize),        // block 5 (middle objstm)
            (file_size - 8192, 8192usize),                  // block 11 (tail xref)
        ];

        // Session 1: populate L2 and destroy stream.
        let ctx1 = Box::new(BackendCtx::new(Arc::clone(&data), 0));
        let ctx1_ptr: *const BackendCtx = &*ctx1;
        unsafe {
            let s1 = absx_stream_create_callback(
                file_size as u64,
                Some(backend_read),
                Some(backend_close),
                ctx1_ptr as *mut c_void,
                c_dir.as_ptr(),
                c_key.as_ptr(),
            );
            assert!(!s1.is_null());

            for &(off, len) in &segments {
                let mut buf = vec![0u8; len];
                let rc = absx_stream_pread_exact(
                    s1,
                    off as u64,
                    buf.as_mut_ptr(),
                    buf.len(),
                    AbsxPriority::ABSX_PRIO_VISIBLE,
                );
                assert_eq!(rc, len as i64);
                assert_eq!(buf, data[off..off + len]);
            }

            let mut m1 = AbsxStreamMetrics::default();
            absx_stream_metrics(s1, &mut m1);
            assert_eq!(m1.net_fetched_bytes, (BLOCK_SIZE * 3) as u64);

            absx_stream_destroy(s1);
            assert_eq!(ctx1.close_calls.load(Ordering::SeqCst), 1);
        }

        // Session 2: reopen same cache_dir + cache_key; verify zero network fetches.
        let ctx2 = Box::new(BackendCtx::new(Arc::clone(&data), 0));
        let ctx2_ptr: *const BackendCtx = &*ctx2;
        unsafe {
            let s2 = absx_stream_create_callback(
                file_size as u64,
                Some(backend_read),
                Some(backend_close),
                ctx2_ptr as *mut c_void,
                c_dir.as_ptr(),
                c_key.as_ptr(),
            );
            assert!(!s2.is_null());

            for &(off, len) in &segments {
                assert!(
                    absx_stream_is_range_cached(s2, off as u64, len),
                    "segment at {off} must be warm in L2 after restart"
                );
                let mut buf = vec![0u8; len];
                let rc = absx_stream_pread_exact(
                    s2,
                    off as u64,
                    buf.as_mut_ptr(),
                    buf.len(),
                    AbsxPriority::ABSX_PRIO_VISIBLE,
                );
                assert_eq!(rc, len as i64);
                assert_eq!(buf, data[off..off + len]);
            }

            let mut m2 = AbsxStreamMetrics::default();
            absx_stream_metrics(s2, &mut m2);
            assert_eq!(m2.net_fetched_bytes, 0);
            assert_eq!(ctx2.read_calls.load(Ordering::SeqCst), 0);
            assert!(m2.l2_hit_bytes >= (BLOCK_SIZE * 3) as u64);
            assert_eq!(m2.in_flight_credits, 0);

            absx_stream_destroy(s2);
            assert_eq!(ctx2.close_calls.load(Ordering::SeqCst), 1);
        }
    }

    // Part B: 200-page continuous flip stress & repeated create/destroy handle release.
    {
        const PAGE_COUNT: usize = 200;
        const PAGE_SIZE: usize = 32 * 1024;
        let file_size = PAGE_COUNT * PAGE_SIZE; // 6.4 MiB (13 blocks)
        let data = Arc::new(make_synthetic_pdf(file_size));
        let temp = TempDirGuard::new("absx-m2bb-200-pages");
        let c_dir = temp.c_path();
        let c_key = CString::new("pdf-200-pages").expect("valid key");

        let ctx = Box::new(BackendCtx::new(Arc::clone(&data), 0));
        let ctx_ptr: *const BackendCtx = &*ctx;
        unsafe {
            let stream = absx_stream_create_callback(
                file_size as u64,
                Some(backend_read),
                Some(backend_close),
                ctx_ptr as *mut c_void,
                c_dir.as_ptr(),
                c_key.as_ptr(),
            );
            assert!(!stream.is_null());

            let mut page_buf = vec![0u8; PAGE_SIZE];
            for page in 0..PAGE_COUNT {
                if page + 1 < PAGE_COUNT {
                    absx_stream_prefetch_hint(
                        stream,
                        ((page + 1) * PAGE_SIZE) as u64,
                        PAGE_SIZE,
                    );
                }
                let off = page * PAGE_SIZE;
                let rc = absx_stream_pread_exact(
                    stream,
                    off as u64,
                    page_buf.as_mut_ptr(),
                    PAGE_SIZE,
                    AbsxPriority::ABSX_PRIO_VISIBLE,
                );
                assert_eq!(rc, PAGE_SIZE as i64);
                assert_eq!(page_buf, data[off..off + PAGE_SIZE], "page {page} mismatch");

                if page % 20 == 19 {
                    absx_stream_cancel_prefetch(stream);
                }
            }

            let mut metrics = AbsxStreamMetrics::default();
            absx_stream_metrics(stream, &mut metrics);
            assert_eq!(metrics.in_flight_credits, 0);
            assert!(metrics.net_fetched_bytes > 0);
            assert!(metrics.l1_hit_bytes > 0);

            absx_stream_destroy(stream);
            assert_eq!(ctx.close_calls.load(Ordering::SeqCst), 1);
        }

        // Verify repeated open/read/destroy cycles always release the backend callback handle.
        for cycle in 0..10u64 {
            let cycle_ctx = Box::new(BackendCtx::new(Arc::clone(&data), 0));
            let cycle_ctx_ptr: *const BackendCtx = &*cycle_ctx;
            unsafe {
                let s = absx_stream_create_callback(
                    file_size as u64,
                    Some(backend_read),
                    Some(backend_close),
                    cycle_ctx_ptr as *mut c_void,
                    c_dir.as_ptr(),
                    c_key.as_ptr(),
                );
                assert!(!s.is_null());
                let mut probe = vec![0u8; 4096];
                let off = ((cycle as usize) * PAGE_SIZE) % file_size;
                let rc = absx_stream_pread_exact(
                    s,
                    off as u64,
                    probe.as_mut_ptr(),
                    probe.len(),
                    AbsxPriority::ABSX_PRIO_VISIBLE,
                );
                assert_eq!(rc, probe.len() as i64);
                assert_eq!(probe, data[off..off + probe.len()]);
                absx_stream_destroy(s);
                assert_eq!(cycle_ctx.close_calls.load(Ordering::SeqCst), 1);
                assert_eq!(
                    cycle_ctx.read_calls.load(Ordering::SeqCst),
                    0,
                    "reopened cycle {cycle} should be served from L2 cache"
                );
            }
        }
    }
}
