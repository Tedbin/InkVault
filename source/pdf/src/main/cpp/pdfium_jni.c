/*
 * JNI bridge over PDFium.
 *
 * Unlike archive_jni.c this layer is STATEFUL. libarchive can afford to re-open per call
 * because walking entry headers does not decompress; PDFium cannot, because opening a
 * document parses the xref table and builds the object map. Re-opening per tile would put
 * that cost on every pan frame, so a document is opened once and held behind a jlong handle.
 *
 * Threading: PDFium is not thread-safe, and that is a library-wide property, not a
 * per-document one — the font cache and the module-global CFX state are shared by every
 * FPDF_DOCUMENT in the process. So ALL pdfium calls here are serialised on one global
 * mutex. That is deliberately the conservative choice: it means tile rendering does NOT
 * currently fan across the big cores the way page decode does.
 * TODO(perf): to parallelise, run N documents in N processes, or re-verify upstream's
 * current per-document guarantees and narrow this to a per-document lock. Do not just
 * delete the lock — the failure mode is heap corruption under load, not a wrong pixel.
 */

#include <jni.h>
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <malloc.h>
#include <android/log.h>
#include <android/bitmap.h>

#include <fpdfview.h>
#include <fpdf_doc.h>
#include <fpdf_dataavail.h>
#include <fpdf_progressive.h>
#include <fpdf_edit.h>

#define LOG_TAG "absolutex.pdf"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* Malformed or hostile outlines can be cyclic; PDFium does not promise to break the cycle
 * for us. Both caps are far above any real comic's table of contents. */
#define OUTLINE_MAX_DEPTH    32
#define OUTLINE_MAX_ENTRIES  4096
#define OUTLINE_MAX_SIBLINGS 4096

/* Remote FPDFAvail block staging granularity and bounded LRU cap (#49).
 * Aligned to SMB's 256 KiB read buffer (SmbConfigFactory) to cut serial RTTs by 4x,
 * with a strict 64 MiB Native Heap ceiling so long scanned PDFs never balloon to GBs. */
#define REMOTE_BLOCK_SIZE      (256u * 1024u)
#define MAX_FETCH_CHUNK        (4096u * 1024u)
#define REMOTE_CACHE_MAX_BYTES (32u * 1024u * 1024u)
#define REMOTE_CACHE_MIN_BYTES (16u * 1024u * 1024u)
#define REMOTE_CACHE_CAP_BYTES (128u * 1024u * 1024u)
#define REMOTE_PIN_MAX_BYTES   (8u * 1024u * 1024u)
#define DEFAULT_PREFETCH_BLOCKS 4u
#define MAX_PREFETCH_BLOCKS     8u

#define AVAIL_MAX_ROUNDS       256
#define HUGE_PDF_THRESHOLD     (256u * 1024u * 1024u)
#define HUGE_AVG_PAGE_BYTES    (4u * 1024u * 1024u)
#define LARGE_PDF_THRESHOLD    (64u * 1024u * 1024u)
#define RECYCLE_INTERVAL_HUGE          1
#define RECYCLE_INTERVAL_HUGE_MID      2
#define RECYCLE_INTERVAL_HUGE_FLAGSHIP 4
#define RECYCLE_INTERVAL_LARGE         4
#define RECYCLE_INTERVAL_SMALL         16
#define FAST_JPEG_MAX_BYTES              (64u * 1024u * 1024u)
#define FAST_JPEG_RECYCLE_BYTES          (64u * 1024u * 1024u)
#define FAST_JPEG_RECYCLE_MID_BYTES      (128u * 1024u * 1024u)
#define FAST_JPEG_RECYCLE_FLAGSHIP_BYTES (256u * 1024u * 1024u)
#define FLAGSHIP_CACHE_THRESHOLD_BYTES   (96u * 1024u * 1024u)
#define MIDRANGE_CACHE_THRESHOLD_BYTES   (48u * 1024u * 1024u)
#define FAST_JPEG_BOUNDS_TOLERANCE  0.02f
#define FAST_JPEG_MATRIX_EPS        1e-3f
#define SINGLE_IMAGE_CACHE_MAX_BYTES (192u * 1024u * 1024u)

static _Atomic size_t g_remote_cache_max_bytes  = REMOTE_CACHE_MAX_BYTES;
static _Atomic size_t g_prefetch_chunk_blocks   = DEFAULT_PREFETCH_BLOCKS;
static _Atomic int    g_huge_recycle_interval   = RECYCLE_INTERVAL_HUGE;
static _Atomic size_t g_fast_jpeg_recycle_bytes = FAST_JPEG_RECYCLE_BYTES;

static pthread_mutex_t g_pdfium = PTHREAD_MUTEX_INITIALIZER;
static pthread_once_t  g_init_once = PTHREAD_ONCE_INIT;

/* Number of high-priority (visible/zoom tile) callers waiting to acquire g_pdfium.
 * Preemptible renders (thumbnails/background tiles) poll this inside IFSDK_PAUSE. */
static _Atomic int g_high_prio_waiters = 0;

static inline void lock_pdfium_high(void) {
    atomic_fetch_add_explicit(&g_high_prio_waiters, 1, memory_order_release);
    pthread_mutex_lock(&g_pdfium);
    atomic_fetch_sub_explicit(&g_high_prio_waiters, 1, memory_order_acq_rel);
}

static void purge_native_heap(void) {
#if defined(M_PURGE_ALL)
    mallopt(M_PURGE_ALL, 0);
#elif defined(M_PURGE)
    mallopt(M_PURGE, 0);
#endif
}

static FPDF_BOOL need_to_pause_now(IFSDK_PAUSE *pThis) {
    if (pThis != NULL && pThis->user != NULL) {
        const _Atomic int *cancelled = (const _Atomic int *) pThis->user;
        if (atomic_load_explicit(cancelled, memory_order_acquire) != 0) return 1;
    }
    return atomic_load_explicit(&g_high_prio_waiters, memory_order_acquire) > 0 ? 1 : 0;
}

typedef struct {
    size_t offset;
    size_t size;
} HintSegment;

typedef struct {
    FX_DOWNLOADHINTS base;
    HintSegment     *items;
    size_t           count;
    size_t           cap;
} HintList;

static void add_segment_hint(FX_DOWNLOADHINTS *pThis, size_t offset, size_t size) {
    if (size == 0) return;
    HintList *hl = (HintList *) pThis;
    if (hl->count == hl->cap) {
        size_t new_cap = (hl->cap == 0) ? 16 : hl->cap * 2;
        HintSegment *next = realloc(hl->items, new_cap * sizeof(HintSegment));
        if (next == NULL) return;
        hl->items = next;
        hl->cap = new_cap;
    }
    hl->items[hl->count].offset = offset;
    hl->items[hl->count].size = size;
    hl->count++;
}

typedef struct {
    int             fd;          /* private descriptor, owned by this struct (-1 for remote) */
    int             is_remote;   /* 1 when backed by a JVM PdfBlockReader callback */
    JavaVM         *jvm;
    jobject         callback;    /* global ref to PdfBlockReader */
    jmethodID       read_at_mid; /* readAt(JI)[B */
    size_t          file_len;    /* remote file length in bytes */
    /* Serializes FPDFAvail_IsDocAvail / FPDFAvail_IsPageAvail on the stateful CPDF_DataAvail
     * instance so concurrent render and prefetch threads never corrupt its parser state.
     * Lock order: avail_lock -> g_pdfium -> cache_lock. */
    pthread_mutex_t avail_lock;
    int             avail_lock_init;
    _Atomic int     high_prio_stage_waiters;
    /* Leaf lock protecting blocks[] only. Lock order: avail_lock -> g_pdfium -> cache_lock.
     * NEVER perform JNI or network I/O while holding cache_lock. */
    pthread_mutex_t cache_lock;
    int             cache_lock_init;
    /* Bounded LRU per-doc 256 KiB block table for FPDFAvail out-of-lock staging (#49).
     * Capped at REMOTE_CACHE_MAX_BYTES so Native Heap stays bounded on huge scanned PDFs.
     * block_epoch pins blocks touched during the active staging pass so a page can never
     * evict its own blocks into an infinite re-download thrash loop. */
    uint8_t       **blocks;
    uint64_t       *block_lru;
    uint64_t       *block_epoch;
    uint8_t        *block_pinned; /* document header/xref/trailer blocks pinned across recycles */
    size_t          pinned_bytes;
    int             pin_active_stage;
    uint64_t        active_stage_epoch;
    uint64_t        next_stage_epoch;
    uint64_t        lru_clock;
    size_t          cached_bytes;
    size_t          num_blocks;
    uint64_t        eviction_count;
    uint64_t        total_bytes_read;
    FX_FILEAVAIL    file_avail;
    FPDF_AVAIL      avail;
    FPDF_FILEACCESS access;
    FPDF_DOCUMENT   doc;
    int             page_count;
    int             active_preemptible_renders;
    int             in_load_page; /* 1 while FPDF_LoadPage is executing under g_pdfium (#63) */
    FPDF_PAGE       page;        /* single-entry page cache; NULL when empty */
    int             page_index;
    FPDF_BITMAP     cached_img_bmp;   /* single-entry decoded image cache for Flate/JPX pages */
    int             cached_img_page;  /* -1 when empty */
    int             cached_img_tried; /* last page index inspected for single-image cache */
    _Atomic int     cancelled;
    char           *password;    /* NUL-terminated UTF-8 copy for doc recycle; zeroed on close */
    int             last_rendered_page;
    int             pages_since_recycle;
    size_t          fast_path_bytes_since_recycle;
} PdfDoc;

static inline int is_cancelled(const PdfDoc *d) {
    return d == NULL || atomic_load_explicit(&d->cancelled, memory_order_acquire) != 0;
}

static void free_password(PdfDoc *d) {
    if (d->password != NULL) {
        volatile char *vp = (volatile char *) d->password;
        for (size_t i = 0; d->password[i] != '\0'; i++) vp[i] = 0;
        free(d->password);
        d->password = NULL;
    }
}

static void init_pdfium(void) {
    FPDF_LIBRARY_CONFIG cfg;
    memset(&cfg, 0, sizeof(cfg));
    /* Version 2 is the lowest non-deprecated interface version. Everything above it is
     * V8/XFA and renderer-selection config we do not build against; leaving those fields
     * zeroed and the version at 2 stops PDFium reading past what we actually filled in. */
    cfg.version = 2;
    FPDF_InitLibraryWithConfig(&cfg);
}

/*
 * Returns a descriptor for the same file that this document owns for its lifetime.
 *
 * Re-opening /proc/self/fd/N yields an independent open file description; dup() would share
 * the original's file offset. Both outcomes are handled, and it matters which one you get:
 *
 *   - For a plain file the /proc re-open succeeds and the descriptor is fully independent.
 *   - For a SAF descriptor it FAILS, and we fall back to dup(). That is not hypothetical:
 *     SAF exists to grant access the app does not have by path, so re-opening re-checks the
 *     real path and is refused. :source:libarchive hit exactly this on device, where the
 *     silently shared offset corrupted concurrent reads.
 *
 * This layer is safe under the dup() fallback, for two independent reasons:
 *
 *   1. Every read goes through pread(), which takes its offset as an argument and neither
 *      reads nor moves the shared one. A shared offset is simply never consulted.
 *   2. All PDFium calls, and therefore all get_block() callbacks, are serialised on
 *      g_pdfium anyway, so two reads are never in flight at once regardless.
 *
 * Either reason alone is sufficient, which is why this module can hold ONE descriptor for
 * the life of the document.
 *
 * NOTE for whoever reads this after seeing LibArchiveSource's open-per-read factory: do not
 * port that pattern here. It is the right fix there because libarchive reads sequentially
 * through the shared offset. Here it would re-parse the xref table and rebuild the object
 * map on every tile, which is the cost this whole module is arranged to pay exactly once.
 * If a read() is ever added to this file, fix it by making that read a pread(), not by
 * re-opening the document.
 */
static int private_fd(int fd) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
    int p = open(path, O_RDONLY | O_CLOEXEC);
    return p >= 0 ? p : dup(fd);
}

/* PDFium's pull-reader callback. Non-zero means success; a short read is a failure. */
static int get_block(void *param, unsigned long position, unsigned char *buf,
                     unsigned long size) {
    PdfDoc *d = (PdfDoc *) param;
    unsigned long done = 0;
    while (done < size) {
        ssize_t n = pread(d->fd, buf + done, (size_t) (size - done),
                          (off_t) (position + done));
        if (n < 0) {
            if (errno == EINTR) continue;
            return 0;
        }
        if (n == 0) return 0;   /* short file: PDFium promised not to read past m_FileLen */
        done += (unsigned long) n;
    }
    return 1;
}

/* Calls JVM PdfBlockReader.readAt(offset, size) and copies into buf.
 * Returns 1 on full read success, 0 on failure. Must NOT hold cache_lock. */
static int jni_read_at_ex(PdfDoc *d, size_t position, unsigned char *buf, size_t size,
                          int allow_when_cancelled) {
    if (size == 0) return 1;
    if (!allow_when_cancelled && is_cancelled(d)) return 0;
    if (d->jvm == NULL || d->callback == NULL || d->read_at_mid == NULL) return 0;

    JNIEnv *env = NULL;
    int attached = 0;
    jint env_status = (*d->jvm)->GetEnv(d->jvm, (void **) &env, JNI_VERSION_1_6);
    if (env_status == JNI_EDETACHED) {
        if ((*d->jvm)->AttachCurrentThread(d->jvm, &env, NULL) != JNI_OK || env == NULL) {
            return 0;
        }
        attached = 1;
    } else if (env_status != JNI_OK || env == NULL) {
        return 0;
    }

    int ok = 0;
    jbyteArray arr = (jbyteArray) (*env)->CallObjectMethod(
        env, d->callback, d->read_at_mid, (jlong) position, (jint) size);
    if ((*env)->ExceptionCheck(env)) {
        jthrowable exc = (*env)->ExceptionOccurred(env);
        (*env)->ExceptionClear(env);
        if (exc != NULL && !is_cancelled(d)) {
            char msg_buf[256] = "unknown Java exception";
            jclass thr_cls = (*env)->GetObjectClass(env, exc);
            if (thr_cls != NULL) {
                jmethodID to_str = (*env)->GetMethodID(env, thr_cls, "toString", "()Ljava/lang/String;");
                if (to_str != NULL) {
                    jstring jstr = (jstring) (*env)->CallObjectMethod(env, exc, to_str);
                    if ((*env)->ExceptionCheck(env)) {
                        (*env)->ExceptionClear(env);
                        jstr = NULL;
                    }
                    if (jstr != NULL) {
                        const char *utf = (*env)->GetStringUTFChars(env, jstr, NULL);
                        if (utf != NULL) {
                            snprintf(msg_buf, sizeof(msg_buf), "%s", utf);
                            (*env)->ReleaseStringUTFChars(env, jstr, utf);
                        }
                        (*env)->DeleteLocalRef(env, jstr);
                    }
                }
                (*env)->DeleteLocalRef(env, thr_cls);
            }
            (*env)->DeleteLocalRef(env, exc);
            LOGE("jni_read_at exception offset=%zu size=%zu file_len=%zu cached=%zuB evictions=%llu read=%lluB err=%s",
                 position, size, d->file_len, d->cached_bytes,
                 (unsigned long long) d->eviction_count,
                 (unsigned long long) d->total_bytes_read, msg_buf);
        } else if (exc != NULL) {
            (*env)->DeleteLocalRef(env, exc);
        }
        arr = NULL;
    }
    if (arr != NULL) {
        jsize got = (*env)->GetArrayLength(env, arr);
        if (got >= (jsize) size) {
            (*env)->GetByteArrayRegion(env, arr, 0, (jsize) size, (jbyte *) buf);
            if (!(*env)->ExceptionCheck(env)) {
                ok = 1;
                d->total_bytes_read += (uint64_t) size;
            } else {
                (*env)->ExceptionClear(env);
                LOGE("jni_read_at GetByteArrayRegion failed offset=%zu size=%zu", position, size);
            }
        } else if (!is_cancelled(d)) {
            LOGE("jni_read_at short read offset=%zu wanted=%zu got=%d file_len=%zu",
                 position, size, (int) got, d->file_len);
        }
        (*env)->DeleteLocalRef(env, arr);
    }

    if (attached) {
        (*d->jvm)->DetachCurrentThread(d->jvm);
    }
    return ok;
}

static int jni_read_at(PdfDoc *d, size_t position, unsigned char *buf, size_t size) {
    return jni_read_at_ex(d, position, buf, size, 0);
}

static inline int should_preempt_stage(PdfDoc *d) {
    return is_cancelled(d) ||
           atomic_load_explicit(&g_high_prio_waiters, memory_order_acquire) > 0 ||
           atomic_load_explicit(&d->high_prio_stage_waiters, memory_order_acquire) > 0;
}

static size_t block_valid_len(const PdfDoc *d, size_t blk) {
    size_t start = blk * REMOTE_BLOCK_SIZE;
    if (start >= d->file_len) return 0;
    size_t rem = d->file_len - start;
    return rem < REMOTE_BLOCK_SIZE ? rem : REMOTE_BLOCK_SIZE;
}

/* FX_FILEAVAIL::IsDataAvail callback. Returns 1 iff every 64 KiB block covering
 * [offset, offset + size) is already staged in d->blocks[]. */
static FPDF_BOOL is_data_avail_remote(FX_FILEAVAIL *pThis, size_t offset, size_t size) {
    if (size == 0) return 1;
    PdfDoc *d = (PdfDoc *) ((char *) pThis - offsetof(PdfDoc, file_avail));
    if (d->blocks == NULL || offset >= d->file_len) return 0;
    if (size > d->file_len - offset) return 0;

    size_t first = offset / REMOTE_BLOCK_SIZE;
    size_t last  = (offset + size - 1) / REMOTE_BLOCK_SIZE;
    if (last >= d->num_blocks) return 0;

    FPDF_BOOL avail = 1;
    pthread_mutex_lock(&d->cache_lock);
    for (size_t b = first; b <= last; b++) {
        if (d->blocks[b] == NULL) {
            avail = 0;
            break;
        }
        if (d->block_lru != NULL) {
            d->block_lru[b] = ++d->lru_clock;
        }
        if (d->block_epoch != NULL && d->active_stage_epoch != 0) {
            d->block_epoch[b] = d->active_stage_epoch;
        }
        if (d->pin_active_stage && d->block_pinned != NULL && !d->block_pinned[b]) {
            size_t blen = block_valid_len(d, b);
            if (d->pinned_bytes + blen <= REMOTE_PIN_MAX_BYTES) {
                d->block_pinned[b] = 1;
                d->pinned_bytes += blen;
            }
        }
    }
    pthread_mutex_unlock(&d->cache_lock);
    return avail;
}

/* Evicts least-recently-used blocks under cache_lock until cached_bytes + incoming_bytes
 * fits within REMOTE_CACHE_MAX_BYTES. Preserves [protect_first, protect_last] and prefers
 * keeping block 0 and the tail block (PDF header + xref/trailer) resident. */
static void evict_lru_blocks_locked(PdfDoc *d, size_t incoming_bytes,
                                    size_t protect_first, size_t protect_last) {
    if (d->blocks == NULL || d->block_lru == NULL) return;
    size_t cache_cap = atomic_load_explicit(&g_remote_cache_max_bytes, memory_order_relaxed);
    while (d->cached_bytes + incoming_bytes > cache_cap) {
        size_t victim = d->num_blocks;
        uint64_t best_tick = UINT64_MAX;
        size_t fallback = d->num_blocks;
        uint64_t fallback_tick = UINT64_MAX;
        size_t tail_blk = d->num_blocks > 0 ? d->num_blocks - 1 : 0;

        for (size_t b = 0; b < d->num_blocks; b++) {
            if (d->blocks[b] == NULL) continue;
            if (b >= protect_first && b <= protect_last) continue;
            /* Never evict blocks touched during the active staging pass; otherwise
             * stage_page_avail re-hints its own evicted blocks in an endless SMB loop. */
            if (d->block_epoch != NULL && d->active_stage_epoch != 0 &&
                d->block_epoch[b] == d->active_stage_epoch) {
                continue;
            }
            uint64_t tick = d->block_lru[b];
            int pinned = (b == 0 || b == tail_blk ||
                          (d->block_pinned != NULL && d->block_pinned[b] != 0));
            if (pinned) {
                if (tick < fallback_tick) {
                    fallback_tick = tick;
                    fallback = b;
                }
            } else if (tick < best_tick) {
                best_tick = tick;
                victim = b;
            }
        }
        if (victim == d->num_blocks) victim = fallback;
        if (victim == d->num_blocks) break;

        free(d->blocks[victim]);
        d->blocks[victim] = NULL;
        d->block_lru[victim] = 0;
        size_t freed = block_valid_len(d, victim);
        if (d->block_pinned != NULL && d->block_pinned[victim]) {
            d->block_pinned[victim] = 0;
            d->pinned_bytes = (d->pinned_bytes >= freed) ? (d->pinned_bytes - freed) : 0;
        }
        d->cached_bytes = (d->cached_bytes >= freed) ? (d->cached_bytes - freed) : 0;
        d->eviction_count++;
    }
}

static void trim_remote_cache(PdfDoc *d) {
    if (!d->is_remote || !d->cache_lock_init || d->blocks == NULL) return;
    pthread_mutex_lock(&d->cache_lock);
    size_t cache_cap = atomic_load_explicit(&g_remote_cache_max_bytes, memory_order_relaxed);
    if (d->active_stage_epoch == 0 && d->cached_bytes > cache_cap) {
        evict_lru_blocks_locked(d, 0, d->num_blocks, d->num_blocks);
    }
    pthread_mutex_unlock(&d->cache_lock);
}

/* Stores a fetched contiguous range aligned to REMOTE_BLOCK_SIZE into d->blocks[].
 * Enforces REMOTE_CACHE_MAX_BYTES via LRU eviction. Returns number of newly populated blocks. */
static int store_blocks_cached(PdfDoc *d, size_t first_blk, size_t blk_count,
                               const unsigned char *data, size_t data_len) {
    int added = 0;
    size_t last_blk = (blk_count > 0) ? (first_blk + blk_count - 1) : first_blk;
    pthread_mutex_lock(&d->cache_lock);
    for (size_t i = 0; i < blk_count; i++) {
        size_t blk = first_blk + i;
        if (blk >= d->num_blocks) break;
        if (d->blocks[blk] != NULL) {
            if (d->block_lru != NULL) d->block_lru[blk] = ++d->lru_clock;
            if (d->block_epoch != NULL && d->active_stage_epoch != 0) {
                d->block_epoch[blk] = d->active_stage_epoch;
            }
            continue;
        }
        size_t off_in_data = i * REMOTE_BLOCK_SIZE;
        size_t need = block_valid_len(d, blk);
        if (off_in_data >= data_len || need > data_len - off_in_data) break;
        evict_lru_blocks_locked(d, need, first_blk, last_blk);
        uint8_t *slot = malloc(need);
        if (slot == NULL) break;
        memcpy(slot, data + off_in_data, need);
        d->blocks[blk] = slot;
        if (d->block_lru != NULL) d->block_lru[blk] = ++d->lru_clock;
        if (d->block_epoch != NULL && d->active_stage_epoch != 0) {
            d->block_epoch[blk] = d->active_stage_epoch;
        }
        if (d->pin_active_stage && d->block_pinned != NULL && !d->block_pinned[blk] &&
            d->pinned_bytes + need <= REMOTE_PIN_MAX_BYTES) {
            d->block_pinned[blk] = 1;
            d->pinned_bytes += need;
        }
        d->cached_bytes += need;
        added++;
    }
    pthread_mutex_unlock(&d->cache_lock);
    return added;
}

/* Fetches all uncached blocks referenced by hints WITHOUT holding g_pdfium.
 * Batches contiguous uncached blocks up to MAX_FETCH_CHUNK (or 1 block when preemptible so
 * background prefetch yields promptly to visible page renders).
 * Returns >0 if new blocks were staged, 0 if everything was already cached,
 * -2 if preempted by a high-priority render, -1 on I/O or allocation error. */
static int fetch_hints_unlocked(PdfDoc *d, const HintList *hints, int preemptible) {
    int total_added = 0;
    size_t prefetch_blocks = atomic_load_explicit(&g_prefetch_chunk_blocks, memory_order_relaxed);
    if (prefetch_blocks < 1u) prefetch_blocks = 1u;
    if (prefetch_blocks > MAX_PREFETCH_BLOCKS) prefetch_blocks = MAX_PREFETCH_BLOCKS;
    size_t max_blocks_per_chunk = preemptible ? prefetch_blocks : (MAX_FETCH_CHUNK / REMOTE_BLOCK_SIZE);
    unsigned char *chunk = NULL;
    size_t chunk_cap = 0;

    for (size_t i = 0; i < hints->count; i++) {
        if (is_cancelled(d)) {
            free(chunk);
            return -2;
        }
        if (preemptible && should_preempt_stage(d)) {
            free(chunk);
            return -2;
        }
        size_t off = hints->items[i].offset;
        size_t sz  = hints->items[i].size;
        if (off >= d->file_len || sz == 0) continue;
        if (sz > d->file_len - off) sz = d->file_len - off;

        size_t first = off / REMOTE_BLOCK_SIZE;
        size_t last  = (off + sz - 1) / REMOTE_BLOCK_SIZE;
        if (last >= d->num_blocks) last = d->num_blocks - 1;

        size_t b = first;
        while (b <= last) {
            if (is_cancelled(d)) {
                free(chunk);
                return -2;
            }
            if (preemptible && should_preempt_stage(d)) {
                free(chunk);
                return -2;
            }
            /* Skip already-cached blocks. */
            int cached = 1;
            pthread_mutex_lock(&d->cache_lock);
            while (b <= last && d->blocks[b] != NULL) b++;
            size_t run_start = b;
            while (b <= last && (b - run_start) < max_blocks_per_chunk && d->blocks[b] == NULL) {
                cached = 0;
                b++;
            }
            pthread_mutex_unlock(&d->cache_lock);
            if (cached) break;

            if (preemptible && should_preempt_stage(d)) {
                free(chunk);
                return -2;
            }

            size_t run_count = b - run_start;
            size_t req_off = run_start * REMOTE_BLOCK_SIZE;
            size_t req_len = 0;
            for (size_t k = run_start; k < b; k++) {
                req_len += block_valid_len(d, k);
            }
            if (req_len == 0) continue;

            if (req_len > chunk_cap) {
                unsigned char *next = realloc(chunk, req_len);
                if (next == NULL) {
                    free(chunk);
                    return -1;
                }
                chunk = next;
                chunk_cap = req_len;
            }
            if (!jni_read_at(d, req_off, chunk, req_len)) {
                free(chunk);
                return -1;
            }
            total_added += store_blocks_cached(d, run_start, run_count, chunk, req_len);
        }
    }

    free(chunk);
    return total_added;
}

/* Stages document-level bytes required by FPDFAvail_IsDocAvail outside g_pdfium.
 * Caller must already hold d->avail_lock. */
static int stage_doc_avail_locked(PdfDoc *d) {
    if (is_cancelled(d)) return PDF_DATA_NOTAVAIL;
    pthread_mutex_lock(&d->cache_lock);
    d->active_stage_epoch = ++d->next_stage_epoch;
    d->pin_active_stage = 1;
    pthread_mutex_unlock(&d->cache_lock);

    int status = PDF_DATA_NOTAVAIL;
    for (int round = 0; round < AVAIL_MAX_ROUNDS; round++) {
        if (is_cancelled(d)) {
            status = PDF_DATA_NOTAVAIL;
            break;
        }
        HintList hints;
        memset(&hints, 0, sizeof(hints));
        hints.base.version = 1;
        hints.base.AddSegment = add_segment_hint;

        pthread_mutex_lock(&g_pdfium);
        status = FPDFAvail_IsDocAvail(d->avail, &hints.base);
        pthread_mutex_unlock(&g_pdfium);

        if (status != PDF_DATA_NOTAVAIL || hints.count == 0) {
            free(hints.items);
            break;
        }
        int added = fetch_hints_unlocked(d, &hints, 0);
        free(hints.items);
        if (added <= 0) break;
    }

    pthread_mutex_lock(&d->cache_lock);
    d->active_stage_epoch = 0;
    d->pin_active_stage = 0;
    pthread_mutex_unlock(&d->cache_lock);
    return status;
}

static int stage_doc_avail(PdfDoc *d) {
    if (is_cancelled(d)) return PDF_DATA_NOTAVAIL;
    pthread_mutex_lock(&d->avail_lock);
    int status = stage_doc_avail_locked(d);
    pthread_mutex_unlock(&d->avail_lock);
    return status;
}

/* Stages page-level bytes required by FPDFAvail_IsPageAvail outside g_pdfium.
 * Serialized on d->avail_lock so concurrent threads never interleave stateful CPDF_DataAvail
 * queries; preemptible callers yield immediately whenever a visible render is waiting. */
static int stage_page_avail(PdfDoc *d, int page_index, int preemptible) {
    if (is_cancelled(d)) return PDF_DATA_NOTAVAIL;
    if (preemptible) {
        if (should_preempt_stage(d)) return PDF_DATA_NOTAVAIL;
        if (pthread_mutex_trylock(&d->avail_lock) != 0) return PDF_DATA_NOTAVAIL;
    } else {
        atomic_fetch_add_explicit(&d->high_prio_stage_waiters, 1, memory_order_release);
        pthread_mutex_lock(&d->avail_lock);
        atomic_fetch_sub_explicit(&d->high_prio_stage_waiters, 1, memory_order_acq_rel);
    }

    pthread_mutex_lock(&d->cache_lock);
    d->active_stage_epoch = ++d->next_stage_epoch;
    pthread_mutex_unlock(&d->cache_lock);

    int status = PDF_DATA_NOTAVAIL;
    for (int round = 0; round < AVAIL_MAX_ROUNDS; round++) {
        if (is_cancelled(d) || (preemptible && should_preempt_stage(d))) {
            status = PDF_DATA_NOTAVAIL;
            break;
        }
        HintList hints;
        memset(&hints, 0, sizeof(hints));
        hints.base.version = 1;
        hints.base.AddSegment = add_segment_hint;

        if (preemptible) {
            pthread_mutex_lock(&g_pdfium);
        } else {
            lock_pdfium_high();
        }
        status = FPDFAvail_IsPageAvail(d->avail, page_index, &hints.base);
        pthread_mutex_unlock(&g_pdfium);

        if (status != PDF_DATA_NOTAVAIL || hints.count == 0) {
            free(hints.items);
            break;
        }
        int added = fetch_hints_unlocked(d, &hints, preemptible);
        free(hints.items);
        if (added <= 0) break;
    }

    pthread_mutex_lock(&d->cache_lock);
    d->active_stage_epoch = 0;
    pthread_mutex_unlock(&d->cache_lock);
    pthread_mutex_unlock(&d->avail_lock);
    return status;
}

/* Pull-reader callback for remote PDFs. Fast path copies purely from the staged 64 KiB
 * block table (zero JNI, zero network I/O under g_pdfium). Any unhinted miss falls back
 * to jni_read_at and caches the fetched blocks for subsequent reads. */
static int get_block_remote(void *param, unsigned long position, unsigned char *buf,
                            unsigned long size) {
    if (size == 0) return 1;
    PdfDoc *d = (PdfDoc *) param;
    if (d == NULL || d->blocks == NULL || position >= d->file_len) return 0;
    if ((size_t) size > d->file_len - (size_t) position) return 0;

    size_t pos = (size_t) position;
    size_t rem = (size_t) size;
    size_t dst_off = 0;
    int all_cached = 1;

    pthread_mutex_lock(&d->cache_lock);
    while (rem > 0) {
        size_t blk = pos / REMOTE_BLOCK_SIZE;
        size_t blk_off = pos % REMOTE_BLOCK_SIZE;
        size_t avail = block_valid_len(d, blk) - blk_off;
        size_t take = rem < avail ? rem : avail;
        if (blk >= d->num_blocks || d->blocks[blk] == NULL) {
            all_cached = 0;
            break;
        }
        memcpy(buf + dst_off, d->blocks[blk] + blk_off, take);
        if (d->block_lru != NULL) d->block_lru[blk] = ++d->lru_clock;
        pos += take;
        dst_off += take;
        rem -= take;
    }
    pthread_mutex_unlock(&d->cache_lock);
    if (all_cached) return 1;

    /* Streaming miss fallback: copies directly into buf as each uncached run arrives while
     * opportunistically caching blocks, so reads exceeding REMOTE_CACHE_MAX_BYTES or racing
     * LRU eviction can never self-evict and fail (#59). */
    size_t max_blocks_per_chunk = MAX_FETCH_CHUNK / REMOTE_BLOCK_SIZE;
    unsigned char *chunk = NULL;
    size_t chunk_cap = 0;
    int ok = 1;

    while (rem > 0) {
        if (is_cancelled(d) && !d->in_load_page) {
            ok = 0;
            break;
        }
        size_t blk = pos / REMOTE_BLOCK_SIZE;
        size_t blk_off = pos % REMOTE_BLOCK_SIZE;
        if (blk >= d->num_blocks) {
            ok = 0;
            break;
        }
        size_t avail = block_valid_len(d, blk) - blk_off;
        size_t take = rem < avail ? rem : avail;

        int hit = 0;
        size_t run_end = blk;
        size_t last_needed = (pos + rem - 1) / REMOTE_BLOCK_SIZE;
        if (last_needed >= d->num_blocks) last_needed = d->num_blocks - 1;

        pthread_mutex_lock(&d->cache_lock);
        if (d->blocks[blk] != NULL) {
            memcpy(buf + dst_off, d->blocks[blk] + blk_off, take);
            if (d->block_lru != NULL) d->block_lru[blk] = ++d->lru_clock;
            hit = 1;
        } else {
            run_end = blk + 1;
            while (run_end <= last_needed &&
                   (run_end - blk) < max_blocks_per_chunk &&
                   d->blocks[run_end] == NULL) {
                run_end++;
            }
        }
        pthread_mutex_unlock(&d->cache_lock);

        if (hit) {
            pos += take;
            dst_off += take;
            rem -= take;
            continue;
        }

        size_t run_count = run_end - blk;
        size_t req_off = blk * REMOTE_BLOCK_SIZE;
        size_t req_len = 0;
        for (size_t k = blk; k < run_end; k++) {
            req_len += block_valid_len(d, k);
        }
        if (req_len == 0) {
            ok = 0;
            break;
        }
        if (req_len > chunk_cap) {
            unsigned char *next = realloc(chunk, req_len);
            if (next == NULL) {
                ok = 0;
                break;
            }
            chunk = next;
            chunk_cap = req_len;
        }
        if (!jni_read_at_ex(d, req_off, chunk, req_len, d->in_load_page)) {
            ok = 0;
            break;
        }
        size_t span_off = pos - req_off;
        size_t span_avail = req_len - span_off;
        size_t copy_len = rem < span_avail ? rem : span_avail;
        memcpy(buf + dst_off, chunk + span_off, copy_len);
        store_blocks_cached(d, blk, run_count, chunk, req_len);
        pos += copy_len;
        dst_off += copy_len;
        rem -= copy_len;
    }

    free(chunk);
    return ok;
}

/* Caller must hold g_pdfium. Releases the single-entry decoded image bitmap cache. */
static void clear_cached_image_locked(PdfDoc *d) {
    if (d->cached_img_bmp != NULL) {
        FPDFBitmap_Destroy(d->cached_img_bmp);
        d->cached_img_bmp = NULL;
    }
    d->cached_img_page = -1;
    d->cached_img_tried = -1;
}

/* Caller must hold g_pdfium. Keeps the most recent page loaded: tiles arrive in bursts for
 * one page, so a single-entry cache turns an N-tile pan into one FPDF_LoadPage, not N. */
static FPDF_PAGE ensure_page(PdfDoc *d, int index) {
    if (is_cancelled(d)) return NULL;
    if (d->page != NULL && d->page_index == index) return d->page;
    clear_cached_image_locked(d);
    if (d->page != NULL) {
        FPDF_ClosePage(d->page);
        d->page = NULL;
        d->page_index = -1;
    }
    /* Guard FPDF_LoadPage so concurrent nativeCancel cannot fail m_GetBlock mid-parse (#63). */
    d->in_load_page = 1;
    FPDF_PAGE p = FPDF_LoadPage(d->doc, index);
    d->in_load_page = 0;
    if (p == NULL) return NULL;
    d->page = p;
    d->page_index = index;
    return p;
}

static int recycle_interval_for(const PdfDoc *d) {
    int huge_interval = atomic_load_explicit(&g_huge_recycle_interval, memory_order_relaxed);
    if (d->file_len >= HUGE_PDF_THRESHOLD) return huge_interval;
    if (d->page_count > 0 && (d->file_len / (size_t) d->page_count) >= HUGE_AVG_PAGE_BYTES) {
        return huge_interval;
    }
    if (d->file_len >= LARGE_PDF_THRESHOLD) return RECYCLE_INTERVAL_LARGE;
    return RECYCLE_INTERVAL_SMALL;
}

/* Caller must hold g_pdfium. Recovers d->doc if a prior recycle hit a transient failure so
 * subsequent pages never stay permanently poisoned (#59). */
static int ensure_doc_locked(PdfDoc *d) {
    if (is_cancelled(d)) return 0;
    if (d->doc != NULL) return 1;
    d->doc = FPDF_LoadCustomDocument(&d->access, d->password);
    if (d->doc == NULL) {
        LOGE("ensure_doc_locked recovery failed err=%lu cached=%zuB evictions=%llu read=%lluB",
             FPDF_GetLastError(), d->cached_bytes,
             (unsigned long long) d->eviction_count,
             (unsigned long long) d->total_bytes_read);
        return 0;
    }
    return 1;
}

/* Periodically recycles FPDF_DOCUMENT to drop PDFium's unbounded CPDF_IndirectObjectHolder
 * cache of parsed scanned page image streams (#55, #59). Keeps g_pdfium held across close
 * and reopen (using pinned doc-structure blocks) so concurrent nativePageSize/nativeRenderTile
 * calls never observe d->doc == NULL, and skips while preemptible renders hold a page handle.
 * Must be called with NO locks held. */
static void recycle_document_if_needed(PdfDoc *d) {
    if (is_cancelled(d)) return;
    int interval = recycle_interval_for(d);
    size_t fast_cap = atomic_load_explicit(&g_fast_jpeg_recycle_bytes, memory_order_relaxed);
    if (d->pages_since_recycle < interval &&
        d->fast_path_bytes_since_recycle < fast_cap) return;

    int locked_avail = 0;
    if (d->is_remote && d->avail_lock_init) {
        if (pthread_mutex_trylock(&d->avail_lock) != 0) return;
        locked_avail = 1;
    }

    pthread_mutex_lock(&g_pdfium);
    int should_recycle = !is_cancelled(d) && d->doc != NULL &&
                         d->active_preemptible_renders == 0 &&
                         (d->pages_since_recycle >= interval ||
                          d->fast_path_bytes_since_recycle >= fast_cap);
    if (should_recycle) {
        clear_cached_image_locked(d);
        if (d->page != NULL) {
            FPDF_ClosePage(d->page);
            d->page = NULL;
            d->page_index = -1;
        }
        FPDF_CloseDocument(d->doc);
        d->doc = NULL;
        if (d->is_remote && d->avail != NULL) {
            FPDFAvail_Destroy(d->avail);
            d->avail = FPDFAvail_Create(&d->file_avail, &d->access);
            if (d->avail != NULL) {
                HintList hints;
                memset(&hints, 0, sizeof(hints));
                hints.base.version = 1;
                hints.base.AddSegment = add_segment_hint;
                int doc_avail = FPDFAvail_IsDocAvail(d->avail, &hints.base);
                free(hints.items);
                if (doc_avail == PDF_DATA_AVAIL) {
                    d->doc = FPDFAvail_GetDocument(d->avail, d->password);
                }
            }
        }
        if (d->doc == NULL && !is_cancelled(d)) {
            d->doc = FPDF_LoadCustomDocument(&d->access, d->password);
            if (d->doc == NULL) {
                LOGE("recycle_document reopen failed err=%lu cached=%zuB evictions=%llu read=%lluB",
                     FPDF_GetLastError(), d->cached_bytes,
                     (unsigned long long) d->eviction_count,
                     (unsigned long long) d->total_bytes_read);
            }
        }
        d->pages_since_recycle = 0;
        d->fast_path_bytes_since_recycle = 0;
        d->last_rendered_page = -1;
    }
    pthread_mutex_unlock(&g_pdfium);

    if (locked_avail) {
        pthread_mutex_unlock(&d->avail_lock);
    }

    if (should_recycle) {
        if (d->is_remote) {
            trim_remote_cache(d);
        }
        purge_native_heap();
    }
}

/*
 * Opens a document. Returns a positive handle, or the NEGATED FPDF error code on failure
 * (so -4 is FPDF_ERR_PASSWORD). An out-parameter would have been racy: FPDF_GetLastError()
 * is process-global, and another thread can overwrite it between the failure and the read.
 */
/*
 * The handle and the error travel on SEPARATE channels, and that is not cosmetic.
 *
 * Returning the pointer as a jlong and negating it for errors is broken on arm64 Android 11+:
 * bionic tags every heap allocation with 0xB4 in the top byte (malloc_tagged_pointers.h), so a
 * valid handle has its top bit set and reads as a NEGATIVE jlong. A caller testing `handle <= 0`
 * then treats every successful open as a failure and leaks the document, the fd and the parsed
 * xref. Devices with MTE enabled tag a different bit range and would pass, hiding it.
 *
 * So: 0 means failure, anything else is a handle, and the FPDF code goes in the out-param.
 */
static void set_open_error(JNIEnv *env, jintArray out, jint code) {
    if (out == NULL) return;
    (*env)->SetIntArrayRegion(env, out, 0, 1, &code);
}

JNIEXPORT jlong JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativeOpen(JNIEnv *env, jclass clazz,
                                                jint fd, jbyteArray jpassword, jintArray jerr) {
    (void) clazz;
    pthread_once(&g_init_once, init_pdfium);

    set_open_error(env, jerr, FPDF_ERR_SUCCESS);

    PdfDoc *d = calloc(1, sizeof(PdfDoc));
    if (d == NULL) { set_open_error(env, jerr, FPDF_ERR_UNKNOWN); return 0; }
    d->page_index = -1;
    d->cached_img_page = -1;
    d->cached_img_tried = -1;
    d->last_rendered_page = -1;
    atomic_init(&d->cancelled, 0);

    d->fd = private_fd(fd);
    if (d->fd < 0) { free(d); set_open_error(env, jerr, FPDF_ERR_FILE); return 0; }

    off_t len = lseek(d->fd, 0, SEEK_END);
    if (len <= 0) { close(d->fd); free(d); set_open_error(env, jerr, FPDF_ERR_FILE); return 0; }

    d->file_len = (size_t) len;
    d->access.m_FileLen  = (unsigned long) len;
    d->access.m_GetBlock = get_block;
    d->access.m_Param    = d;

    /*
     * The password arrives as real UTF-8 bytes rather than a jstring. GetStringUTFChars
     * returns MODIFIED UTF-8, which encodes a non-BMP character — an emoji in a passphrase —
     * as a CESU-8 surrogate pair rather than its true 4-byte form. PDF AES-256 (revision 5/6)
     * derives its key from the actual UTF-8 bytes, so a correct password containing one would
     * have been rejected. Kotlin does the encoding; this side only NUL-terminates.
     */
    char *password = NULL;
    if (jpassword != NULL) {
        jsize plen = (*env)->GetArrayLength(env, jpassword);
        password = malloc((size_t) plen + 1);
        if (password == NULL) {
            close(d->fd); free(d);
            set_open_error(env, jerr, FPDF_ERR_UNKNOWN);
            return 0;
        }
        (*env)->GetByteArrayRegion(env, jpassword, 0, plen, (jbyte *) password);
        password[plen] = '\0';   /* FPDF_BYTESTRING is a NUL-terminated C string */
    }

    pthread_mutex_lock(&g_pdfium);
    d->doc = FPDF_LoadCustomDocument(&d->access, password);
    unsigned long err = (d->doc == NULL) ? FPDF_GetLastError() : FPDF_ERR_SUCCESS;
    if (d->doc != NULL) d->page_count = FPDF_GetPageCount(d->doc);
    pthread_mutex_unlock(&g_pdfium);

    d->password = password;

    if (d->doc == NULL) {
        LOGE("FPDF_LoadCustomDocument failed, err=%lu", err);
        free_password(d);
        close(d->fd);
        free(d);
        if (err == FPDF_ERR_SUCCESS) err = FPDF_ERR_UNKNOWN;
        set_open_error(env, jerr, (jint) err);
        return 0;
    }
    return (jlong) (intptr_t) d;
}

static void free_remote_resources(JNIEnv *env, PdfDoc *d) {
    if (d->blocks != NULL) {
        for (size_t i = 0; i < d->num_blocks; i++) {
            free(d->blocks[i]);
        }
        free(d->blocks);
        d->blocks = NULL;
        d->num_blocks = 0;
    }
    if (d->block_lru != NULL) {
        free(d->block_lru);
        d->block_lru = NULL;
    }
    if (d->block_epoch != NULL) {
        free(d->block_epoch);
        d->block_epoch = NULL;
    }
    if (d->block_pinned != NULL) {
        free(d->block_pinned);
        d->block_pinned = NULL;
    }
    d->pinned_bytes = 0;
    d->pin_active_stage = 0;
    d->active_stage_epoch = 0;
    d->cached_bytes = 0;
    d->lru_clock = 0;
    if (d->cache_lock_init) {
        pthread_mutex_destroy(&d->cache_lock);
        d->cache_lock_init = 0;
    }
    if (d->avail_lock_init) {
        pthread_mutex_destroy(&d->avail_lock);
        d->avail_lock_init = 0;
    }
    if (d->callback != NULL) {
        (*env)->DeleteGlobalRef(env, d->callback);
        d->callback = NULL;
    }
}

JNIEXPORT jlong JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativeOpenCallback(JNIEnv *env, jclass clazz,
                                                        jobject reader, jlong file_len,
                                                        jbyteArray jpassword, jintArray jerr) {
    (void) clazz;
    pthread_once(&g_init_once, init_pdfium);

    set_open_error(env, jerr, FPDF_ERR_SUCCESS);
    if (reader == NULL || file_len <= 0 ||
        (unsigned long long) file_len > (unsigned long long) (SIZE_MAX - REMOTE_BLOCK_SIZE)) {
        set_open_error(env, jerr, FPDF_ERR_FILE);
        return 0;
    }

    PdfDoc *d = calloc(1, sizeof(PdfDoc));
    if (d == NULL) { set_open_error(env, jerr, FPDF_ERR_UNKNOWN); return 0; }
    d->fd = -1;
    d->is_remote = 1;
    d->page_index = -1;
    d->cached_img_page = -1;
    d->cached_img_tried = -1;
    d->last_rendered_page = -1;
    atomic_init(&d->cancelled, 0);
    d->file_len = (size_t) file_len;

    if (pthread_mutex_init(&d->avail_lock, NULL) != 0) {
        free(d);
        set_open_error(env, jerr, FPDF_ERR_UNKNOWN);
        return 0;
    }
    d->avail_lock_init = 1;
    atomic_init(&d->high_prio_stage_waiters, 0);

    if (pthread_mutex_init(&d->cache_lock, NULL) != 0) {
        free_remote_resources(env, d);
        free(d);
        set_open_error(env, jerr, FPDF_ERR_UNKNOWN);
        return 0;
    }
    d->cache_lock_init = 1;

    d->num_blocks = (d->file_len + REMOTE_BLOCK_SIZE - 1) / REMOTE_BLOCK_SIZE;
    d->blocks = calloc(d->num_blocks, sizeof(uint8_t *));
    d->block_lru = calloc(d->num_blocks, sizeof(uint64_t));
    d->block_epoch = calloc(d->num_blocks, sizeof(uint64_t));
    d->block_pinned = calloc(d->num_blocks, sizeof(uint8_t));
    if (d->blocks == NULL || d->block_lru == NULL || d->block_epoch == NULL || d->block_pinned == NULL) {
        free_remote_resources(env, d);
        free(d);
        set_open_error(env, jerr, FPDF_ERR_UNKNOWN);
        return 0;
    }

    if ((*env)->GetJavaVM(env, &d->jvm) != JNI_OK || d->jvm == NULL) {
        free_remote_resources(env, d);
        free(d);
        set_open_error(env, jerr, FPDF_ERR_UNKNOWN);
        return 0;
    }

    jclass reader_cls = (*env)->GetObjectClass(env, reader);
    if (reader_cls == NULL) {
        free_remote_resources(env, d);
        free(d);
        set_open_error(env, jerr, FPDF_ERR_FILE);
        return 0;
    }
    d->read_at_mid = (*env)->GetMethodID(env, reader_cls, "readAt", "(JI)[B");
    (*env)->DeleteLocalRef(env, reader_cls);
    if (d->read_at_mid == NULL) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        free_remote_resources(env, d);
        free(d);
        set_open_error(env, jerr, FPDF_ERR_FILE);
        return 0;
    }

    d->callback = (*env)->NewGlobalRef(env, reader);
    if (d->callback == NULL) {
        free_remote_resources(env, d);
        free(d);
        set_open_error(env, jerr, FPDF_ERR_UNKNOWN);
        return 0;
    }

    d->file_avail.version     = 1;
    d->file_avail.IsDataAvail = is_data_avail_remote;

    d->access.m_FileLen  = (unsigned long) file_len;
    d->access.m_GetBlock = get_block_remote;
    d->access.m_Param    = d;

    char *password = NULL;
    if (jpassword != NULL) {
        jsize plen = (*env)->GetArrayLength(env, jpassword);
        password = malloc((size_t) plen + 1);
        if (password == NULL) {
            free_remote_resources(env, d);
            free(d);
            set_open_error(env, jerr, FPDF_ERR_UNKNOWN);
            return 0;
        }
        (*env)->GetByteArrayRegion(env, jpassword, 0, plen, (jbyte *) password);
        password[plen] = '\0';
    }

    pthread_mutex_lock(&g_pdfium);
    d->avail = FPDFAvail_Create(&d->file_avail, &d->access);
    pthread_mutex_unlock(&g_pdfium);

    unsigned long err = FPDF_ERR_SUCCESS;
    if (d->avail != NULL) {
        int doc_avail = stage_doc_avail(d);
        if (doc_avail == PDF_DATA_AVAIL) {
            pthread_mutex_lock(&g_pdfium);
            d->doc = FPDFAvail_GetDocument(d->avail, password);
            if (d->doc == NULL) err = FPDF_GetLastError();
            pthread_mutex_unlock(&g_pdfium);
        }
    }

    /* Fallback for non-standard/non-linearized remote files where FPDFAvail did not converge,
     * never retrying when FPDFAvail_GetDocument already reported a password error. */
    if (d->doc == NULL && err != FPDF_ERR_PASSWORD) {
        pthread_mutex_lock(&g_pdfium);
        d->doc = FPDF_LoadCustomDocument(&d->access, password);
        err = (d->doc == NULL) ? FPDF_GetLastError() : FPDF_ERR_SUCCESS;
        pthread_mutex_unlock(&g_pdfium);
    }
    if (d->doc != NULL) {
        pthread_mutex_lock(&g_pdfium);
        d->page_count = FPDF_GetPageCount(d->doc);
        pthread_mutex_unlock(&g_pdfium);
    }

    d->password = password;

    if (d->doc == NULL) {
        LOGE("remote PDF open failed, err=%lu", err);
        if (d->avail != NULL) {
            pthread_mutex_lock(&g_pdfium);
            FPDFAvail_Destroy(d->avail);
            d->avail = NULL;
            pthread_mutex_unlock(&g_pdfium);
        }
        free_password(d);
        free_remote_resources(env, d);
        free(d);
        if (err == FPDF_ERR_SUCCESS) err = FPDF_ERR_UNKNOWN;
        set_open_error(env, jerr, (jint) err);
        return 0;
    }
    return (jlong) (intptr_t) d;
}

JNIEXPORT void JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativeCancel(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env; (void) clazz;
    PdfDoc *d = (PdfDoc *) (intptr_t) handle;
    if (d == NULL) return;
    atomic_store_explicit(&d->cancelled, 1, memory_order_release);
}

JNIEXPORT void JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativeClose(JNIEnv *env, jclass clazz, jlong handle) {
    (void) clazz;
    PdfDoc *d = (PdfDoc *) (intptr_t) handle;
    if (d == NULL) return;

    atomic_store_explicit(&d->cancelled, 1, memory_order_release);

    pthread_mutex_lock(&g_pdfium);
    clear_cached_image_locked(d);
    if (d->page != NULL) FPDF_ClosePage(d->page);
    if (d->doc != NULL) FPDF_CloseDocument(d->doc);
    if (d->avail != NULL) FPDFAvail_Destroy(d->avail);
    pthread_mutex_unlock(&g_pdfium);

    free_password(d);
    if (d->is_remote) {
        free_remote_resources(env, d);
    } else if (d->fd >= 0) {
        close(d->fd);
    }
    free(d);
    purge_native_heap();
}

JNIEXPORT jint JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativePageCount(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env; (void) clazz;
    PdfDoc *d = (PdfDoc *) (intptr_t) handle;
    if (d == NULL) return 0;
    pthread_mutex_lock(&g_pdfium);
    int n = FPDF_GetPageCount(d->doc);
    pthread_mutex_unlock(&g_pdfium);
    return (jint) n;
}

/*
 * Page size in PostScript points, written into out[0]=width, out[1]=height.
 *
 * Uses FPDF_GetPageSizeByIndexF rather than FPDF_LoadPage + FPDF_GetPageWidthF: it reads the
 * MediaBox straight out of the page dictionary without building the page's content tree.
 * That is what makes a whole-book size pass (needed to lay out the scroll strip before any
 * page renders) cheap rather than a full parse of every page.
 */
JNIEXPORT jboolean JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativePageSize(JNIEnv *env, jclass clazz,
                                                    jlong handle, jint index, jfloatArray out) {
    (void) clazz;
    PdfDoc *d = (PdfDoc *) (intptr_t) handle;
    if (d == NULL || out == NULL) return JNI_FALSE;
    if ((*env)->GetArrayLength(env, out) < 2) return JNI_FALSE;

    FS_SIZEF size;
    unsigned long fpdf_err = FPDF_ERR_SUCCESS;
    int doc_null = 0;
    pthread_mutex_lock(&g_pdfium);
    int ok = 0;
    if (ensure_doc_locked(d)) {
        ok = FPDF_GetPageSizeByIndexF(d->doc, index, &size);
        if (!ok) fpdf_err = FPDF_GetLastError();
    } else {
        doc_null = (d->doc == NULL);
    }
    pthread_mutex_unlock(&g_pdfium);

    /* In FPDFAvail streaming mode, FPDF_GetPageSizeByIndexF returns 0 (with fpdf_err=0)
     * whenever the page dictionary block is unstaged or was evicted from d->blocks[].
     * Stage the page outside g_pdfium and retry once so evicted pages never fail spuriously. */
    if (!ok && !is_cancelled(d) && d->is_remote && d->avail != NULL) {
        stage_page_avail(d, index, 0);
        if (!is_cancelled(d)) {
            pthread_mutex_lock(&g_pdfium);
            if (ensure_doc_locked(d)) {
                ok = FPDF_GetPageSizeByIndexF(d->doc, index, &size);
                if (!ok) fpdf_err = FPDF_GetLastError();
                doc_null = 0;
            } else {
                doc_null = (d->doc == NULL);
            }
            pthread_mutex_unlock(&g_pdfium);
        }
    }

    if (!ok) {
        if (!is_cancelled(d)) {
            LOGE("nativePageSize failed page=%d doc_null=%d fpdf_err=%lu cached=%zuB evictions=%llu read=%lluB",
                 (int) index, doc_null, fpdf_err, d->cached_bytes,
                 (unsigned long long) d->eviction_count,
                 (unsigned long long) d->total_bytes_read);
        }
        return JNI_FALSE;
    }

    jfloat wh[2] = { size.width, size.height };
    (*env)->SetFloatArrayRegion(env, out, 0, 2, wh);
    return JNI_TRUE;
}

static inline float absf_inline(float v) {
    return v < 0.0f ? -v : v;
}

/* Caller must hold g_pdfium. Checks whether `page` consists solely of a single upright,
 * opaque image object covering the page bounds (e.g. a FlateDecode/JPX webtoon PDF like
 * 008.pdf) and caches its decoded FPDF_BITMAP once per page so subsequent strip bands blit
 * in ~2-5 ms instead of re-decompressing a 50 MB zlib stream on every scroll band. */
static FPDF_BITMAP ensure_cached_single_image_locked(PdfDoc *d, FPDF_PAGE page, int pageIndex) {
    if (d->cached_img_page == pageIndex && d->cached_img_bmp != NULL) {
        return d->cached_img_bmp;
    }
    if (d->cached_img_tried == pageIndex) {
        return NULL;
    }
    d->cached_img_tried = pageIndex;

    if (FPDFPage_CountObjects(page) != 1) return NULL;
    FPDF_PAGEOBJECT obj = FPDFPage_GetObject(page, 0);
    if (obj == NULL || FPDFPageObj_GetType(obj) != FPDF_PAGEOBJ_IMAGE) return NULL;
    if (FPDFPageObj_HasTransparency(obj)) return NULL;

    int page_rot = FPDFPage_GetRotation(page);
    if (page_rot < 0) page_rot = 0;
    if ((page_rot & 3) != 0) return NULL;

    FPDF_IMAGEOBJ_METADATA meta;
    memset(&meta, 0, sizeof(meta));
    if (!FPDFImageObj_GetImageMetadata(obj, page, &meta)) return NULL;
    if (meta.width == 0 || meta.height == 0) return NULL;
    uint64_t approx_bytes = (uint64_t) meta.width * (uint64_t) meta.height * 4ull;
    if (approx_bytes == 0 || approx_bytes > (uint64_t) SINGLE_IMAGE_CACHE_MAX_BYTES) return NULL;

    float page_w = FPDF_GetPageWidthF(page);
    float page_h = FPDF_GetPageHeightF(page);
    if (page_w <= 0.0f || page_h <= 0.0f) return NULL;

    float left = 0.0f, bottom = 0.0f, right = 0.0f, top = 0.0f;
    if (!FPDFPageObj_GetBounds(obj, &left, &bottom, &right, &top)) return NULL;
    float obj_w = right - left;
    float obj_h = top - bottom;
    float tol_w = page_w * FAST_JPEG_BOUNDS_TOLERANCE;
    float tol_h = page_h * FAST_JPEG_BOUNDS_TOLERANCE;
    if (obj_w < page_w - tol_w || obj_w > page_w + tol_w) return NULL;
    if (obj_h < page_h - tol_h || obj_h > page_h + tol_h) return NULL;
    if (absf_inline(left) > tol_w || absf_inline(bottom) > tol_h) return NULL;

    FS_MATRIX m;
    if (!FPDFPageObj_GetMatrix(obj, &m)) return NULL;
    float max_dim = page_w > page_h ? page_w : page_h;
    float eps = max_dim * FAST_JPEG_MATRIX_EPS;
    if (!(absf_inline(m.b) <= eps && absf_inline(m.c) <= eps && m.a > eps && m.d > eps)) {
        return NULL;
    }

    FPDF_BITMAP img_bmp = FPDFImageObj_GetBitmap(obj);
    if (img_bmp == NULL) return NULL;
    int fmt = FPDFBitmap_GetFormat(img_bmp);
    int iw = FPDFBitmap_GetWidth(img_bmp);
    int ih = FPDFBitmap_GetHeight(img_bmp);
    if (iw <= 0 || ih <= 0 || FPDFBitmap_GetBuffer(img_bmp) == NULL ||
        (fmt != FPDFBitmap_Gray && fmt != FPDFBitmap_BGR &&
         fmt != FPDFBitmap_BGRx && fmt != FPDFBitmap_BGRA)) {
        FPDFBitmap_Destroy(img_bmp);
        return NULL;
    }

    d->cached_img_bmp = img_bmp;
    d->cached_img_page = pageIndex;
    return img_bmp;
}

/* Fast integer bilinear blit from a cached upright FPDF_BITMAP into an RGBA_8888 Android tile. */
static int blit_cached_image_rgba(FPDF_BITMAP img_bmp, int tileLeft, int tileTop,
                                  int scaledWidth, int scaledHeight,
                                  uint8_t *dst_pixels, int out_w, int out_h, int out_stride) {
    if (img_bmp == NULL || scaledWidth <= 0 || scaledHeight <= 0 || out_w <= 0 || out_h <= 0) {
        return 0;
    }
    const int img_w = FPDFBitmap_GetWidth(img_bmp);
    const int img_h = FPDFBitmap_GetHeight(img_bmp);
    const int img_stride = FPDFBitmap_GetStride(img_bmp);
    const int fmt = FPDFBitmap_GetFormat(img_bmp);
    const uint8_t *src_buf = (const uint8_t *) FPDFBitmap_GetBuffer(img_bmp);
    if (src_buf == NULL || img_w <= 0 || img_h <= 0 || img_stride <= 0) return 0;

    const int bpp = (fmt == FPDFBitmap_Gray) ? 1 : (fmt == FPDFBitmap_BGR) ? 3 : 4;

    int *x0_arr = (int *) malloc((size_t) out_w * sizeof(int));
    int *x1_arr = (int *) malloc((size_t) out_w * sizeof(int));
    int *wx_arr = (int *) malloc((size_t) out_w * sizeof(int));
    uint8_t *valid_x = (uint8_t *) malloc((size_t) out_w);
    if (x0_arr == NULL || x1_arr == NULL || wx_arr == NULL || valid_x == NULL) {
        free(x0_arr); free(x1_arr); free(wx_arr); free(valid_x);
        return 0;
    }

    const float scale_x = (float) img_w / (float) scaledWidth;
    const float scale_y = (float) img_h / (float) scaledHeight;
    for (int dx = 0; dx < out_w; dx++) {
        int px = tileLeft + dx;
        if (px < 0 || px >= scaledWidth) {
            valid_x[dx] = 0;
            x0_arr[dx] = 0;
            x1_arr[dx] = 0;
            wx_arr[dx] = 0;
        } else {
            valid_x[dx] = 1;
            float fx = ((float) px + 0.5f) * scale_x - 0.5f;
            if (fx < 0.0f) fx = 0.0f;
            if (fx > (float) (img_w - 1)) fx = (float) (img_w - 1);
            int ix0 = (int) fx;
            int ix1 = (ix0 + 1 < img_w) ? (ix0 + 1) : ix0;
            int wx = (int) ((fx - (float) ix0) * 256.0f + 0.5f);
            x0_arr[dx] = ix0 * bpp;
            x1_arr[dx] = ix1 * bpp;
            wx_arr[dx] = wx;
        }
    }

    for (int dy = 0; dy < out_h; dy++) {
        uint8_t *dst = dst_pixels + (size_t) dy * (size_t) out_stride;
        int py = tileTop + dy;
        if (py < 0 || py >= scaledHeight) {
            memset(dst, 0xFF, (size_t) out_w * 4u);
            continue;
        }
        float fy = ((float) py + 0.5f) * scale_y - 0.5f;
        if (fy < 0.0f) fy = 0.0f;
        if (fy > (float) (img_h - 1)) fy = (float) (img_h - 1);
        int iy0 = (int) fy;
        int iy1 = (iy0 + 1 < img_h) ? (iy0 + 1) : iy0;
        int wy = (int) ((fy - (float) iy0) * 256.0f + 0.5f);
        int iwy = 256 - wy;

        const uint8_t *r0 = src_buf + (size_t) iy0 * (size_t) img_stride;
        const uint8_t *r1 = src_buf + (size_t) iy1 * (size_t) img_stride;

        if (bpp == 1) {
            for (int dx = 0; dx < out_w; dx++) {
                uint8_t *p = dst + dx * 4;
                if (!valid_x[dx]) {
                    p[0] = 0xFF; p[1] = 0xFF; p[2] = 0xFF; p[3] = 0xFF;
                    continue;
                }
                int o0 = x0_arr[dx], o1 = x1_arr[dx];
                int wx = wx_arr[dx], iwx = 256 - wx;
                int top_v = r0[o0] * iwx + r0[o1] * wx;
                int bot_v = r1[o0] * iwx + r1[o1] * wx;
                uint8_t g = (uint8_t) ((top_v * iwy + bot_v * wy + 32768) >> 16);
                p[0] = g; p[1] = g; p[2] = g; p[3] = 0xFF;
            }
        } else {
            for (int dx = 0; dx < out_w; dx++) {
                uint8_t *p = dst + dx * 4;
                if (!valid_x[dx]) {
                    p[0] = 0xFF; p[1] = 0xFF; p[2] = 0xFF; p[3] = 0xFF;
                    continue;
                }
                int o0 = x0_arr[dx], o1 = x1_arr[dx];
                int wx = wx_arr[dx], iwx = 256 - wx;
                int b_top = r0[o0]     * iwx + r0[o1]     * wx;
                int b_bot = r1[o0]     * iwx + r1[o1]     * wx;
                int g_top = r0[o0 + 1] * iwx + r0[o1 + 1] * wx;
                int g_bot = r1[o0 + 1] * iwx + r1[o1 + 1] * wx;
                int r_top = r0[o0 + 2] * iwx + r0[o1 + 2] * wx;
                int r_bot = r1[o0 + 2] * iwx + r1[o1 + 2] * wx;
                p[0] = (uint8_t) ((r_top * iwy + r_bot * wy + 32768) >> 16);
                p[1] = (uint8_t) ((g_top * iwy + g_bot * wy + 32768) >> 16);
                p[2] = (uint8_t) ((b_top * iwy + b_bot * wy + 32768) >> 16);
                p[3] = 0xFF;
            }
        }
    }

    free(x0_arr); free(x1_arr); free(wx_arr); free(valid_x);
    return 1;
}

/*
 * Renders one tile straight into an ARGB_8888 Bitmap's own pixels.
 *
 * `bitmap` is tile-sized. (tileLeft, tileTop) is the tile's origin within the full page
 * rendered at scale, and (scaledWidth, scaledHeight) is that full page's pixel size. PDFium
 * places the whole page at (-tileLeft, -tileTop) and clips to the bitmap, which is exactly
 * the per-tile render the platform PdfRenderer cannot express — it only ever scales a whole
 * page into a whole bitmap, so a zoomed page would have to be rasterised in full before it
 * could be cropped.
 *
 * Two pixel-format details, both load-bearing:
 *  - FPDFBitmap_BGRA writes B,G,R,A; Android's ARGB_8888 is R,G,B,A in memory. The
 *    FPDF_REVERSE_BYTE_ORDER render flag flips PDFium's output to match, so no swizzle pass.
 *  - Android treats ARGB_8888 as premultiplied, PDFium's BGRA is not. Filling the tile
 *    opaque white first makes alpha 255 everywhere, where the two representations coincide.
 *    White is also simply what a comic page wants behind it. If a transparent render is ever
 *    needed, switch to FPDFBitmap_BGRA_Premul rather than dropping the fill.
 *
 * Rendering into the locked Bitmap avoids the intermediate full-tile buffer and the copy out
 * of it — at 120 Hz that copy is the difference between a smooth pan and a visible hitch.
 */
JNIEXPORT jboolean JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativeRenderTile(JNIEnv *env, jclass clazz, jlong handle,
                                                      jint pageIndex, jint tileLeft, jint tileTop,
                                                      jint scaledWidth, jint scaledHeight,
                                                      jint flags, jboolean preemptible,
                                                      jobject bitmap) {
    (void) clazz;
    PdfDoc *d = (PdfDoc *) (intptr_t) handle;
    if (d == NULL || bitmap == NULL || is_cancelled(d)) return JNI_FALSE;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        LOGE("AndroidBitmap_getInfo failed");
        return JNI_FALSE;
    }
    /* RGBA_8888 only. RGB_565 is banned project-wide and the reverse-byte-order path above
     * assumes a 4-byte pixel, so anything else is a caller bug, not a fallback. */
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        LOGE("tile bitmap must be ARGB_8888, got format %d", info.format);
        return JNI_FALSE;
    }
    if (info.width == 0 || info.height == 0) return JNI_FALSE;

    /* Before loading a different page on huge PDFs, recycle FPDF_DOCUMENT first so the
     * previous page's decompressed image stream (~100-200 MB) is freed before allocating
     * the new page's stream, bounding active Native Heap to one page (#59). */
    if (preemptible == JNI_FALSE && d->last_rendered_page != -1 && d->last_rendered_page != pageIndex) {
        recycle_document_if_needed(d);
    }

    /* For remote PDFs, stage all page bytes outside g_pdfium before acquiring the render lock.
     * Skip staging when the decoded single-image bitmap for this exact page is already cached. */
    int stage_status = PDF_DATA_AVAIL;
    if (d->is_remote && d->avail != NULL &&
        !(preemptible == JNI_FALSE && d->cached_img_page == pageIndex && d->cached_img_bmp != NULL)) {
        stage_status = stage_page_avail(d, pageIndex, preemptible == JNI_TRUE);
        if (is_cancelled(d)) return JNI_FALSE;
        if (preemptible == JNI_TRUE && stage_status == PDF_DATA_NOTAVAIL && should_preempt_stage(d)) {
            return JNI_FALSE;
        }
    }

    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        LOGE("AndroidBitmap_lockPixels failed page=%d", (int) pageIndex);
        return JNI_FALSE;
    }

    jboolean ok = JNI_FALSE;
    unsigned long fpdf_err = FPDF_ERR_SUCCESS;
    int doc_null = 0;
    if (preemptible == JNI_TRUE) {
        /* Preemptible progressive render: uses an owned local FPDF_PAGE handle so another
         * thread calling ensure_page(d, otherIndex) while g_pdfium is released cannot close
         * the page mid-render. active_preemptible_renders blocks recycle while page is live. */
        IFSDK_PAUSE pause;
        pause.version = 1;
        pause.NeedToPauseNow = need_to_pause_now;
        pause.user = &d->cancelled;

        pthread_mutex_lock(&g_pdfium);
        if (ensure_doc_locked(d)) {
            d->active_preemptible_renders++;
            FPDF_PAGE page = NULL;
            if (!is_cancelled(d)) {
                d->in_load_page = 1;
                page = FPDF_LoadPage(d->doc, pageIndex);
                d->in_load_page = 0;
            }
            if (page != NULL) {
                FPDF_BITMAP bmp = FPDFBitmap_CreateEx((int) info.width, (int) info.height,
                                                      FPDFBitmap_BGRA, pixels, (int) info.stride);
                if (bmp != NULL) {
                    FPDFBitmap_FillRect(bmp, 0, 0, (int) info.width, (int) info.height, 0xFFFFFFFF);
                    int status = FPDF_RenderPageBitmap_Start(
                        bmp, page, -tileLeft, -tileTop, scaledWidth, scaledHeight,
                        0 /* no extra rotation; page /Rotate is already applied */,
                        flags | FPDF_REVERSE_BYTE_ORDER, &pause);
                    while (status == FPDF_RENDER_TOBECONTINUED && !is_cancelled(d)) {
                        pthread_mutex_unlock(&g_pdfium);
                        /* Yield so waiting high-priority visible/zoom renders acquire g_pdfium first. */
                        sched_yield();
                        pthread_mutex_lock(&g_pdfium);
                        if (is_cancelled(d)) break;
                        status = FPDF_RenderPage_Continue(page, &pause);
                    }
                    FPDF_RenderPage_Close(page);
                    FPDFBitmap_Destroy(bmp);
                    ok = (status == FPDF_RENDER_DONE) ? JNI_TRUE : JNI_FALSE;
                }
                FPDF_ClosePage(page);
                if (d->last_rendered_page != pageIndex) {
                    d->pages_since_recycle++;
                }
            } else {
                fpdf_err = FPDF_GetLastError();
            }
            d->active_preemptible_renders--;
        } else {
            doc_null = (d->doc == NULL);
        }
        pthread_mutex_unlock(&g_pdfium);
    } else {
        lock_pdfium_high();
        if (ensure_doc_locked(d)) {
            FPDF_PAGE page = ensure_page(d, pageIndex);
            if (page != NULL) {
                FPDF_BITMAP cached_img = ensure_cached_single_image_locked(d, page, pageIndex);
                if (cached_img != NULL &&
                    blit_cached_image_rgba(cached_img, tileLeft, tileTop, scaledWidth, scaledHeight,
                                           (uint8_t *) pixels, (int) info.width, (int) info.height,
                                           (int) info.stride)) {
                    ok = JNI_TRUE;
                    if (d->last_rendered_page != pageIndex) {
                        d->last_rendered_page = pageIndex;
                        d->pages_since_recycle++;
                    }
                } else {
                    FPDF_BITMAP bmp = FPDFBitmap_CreateEx((int) info.width, (int) info.height,
                                                          FPDFBitmap_BGRA, pixels, (int) info.stride);
                    if (bmp != NULL) {
                        FPDFBitmap_FillRect(bmp, 0, 0, (int) info.width, (int) info.height, 0xFFFFFFFF);
                        FPDF_RenderPageBitmap(bmp, page, -tileLeft, -tileTop, scaledWidth, scaledHeight,
                                              0 /* no extra rotation; page /Rotate is already applied */,
                                              flags | FPDF_REVERSE_BYTE_ORDER);
                        FPDFBitmap_Destroy(bmp);   /* does not free `pixels` — the Bitmap still owns them */
                        ok = JNI_TRUE;
                        if (d->last_rendered_page != pageIndex) {
                            d->last_rendered_page = pageIndex;
                            d->pages_since_recycle++;
                        }
                    }
                }
            } else {
                fpdf_err = FPDF_GetLastError();
            }
        } else {
            doc_null = (d->doc == NULL);
        }
        pthread_mutex_unlock(&g_pdfium);
    }

    AndroidBitmap_unlockPixels(env, bitmap);
    if (ok != JNI_TRUE && !is_cancelled(d)) {
        LOGE("nativeRenderTile failed page=%d preempt=%d stage=%d doc_null=%d fpdf_err=%lu cached=%zuB evictions=%llu read=%lluB",
             (int) pageIndex, (preemptible == JNI_TRUE) ? 1 : 0, stage_status, doc_null,
             fpdf_err, d->cached_bytes, (unsigned long long) d->eviction_count,
             (unsigned long long) d->total_bytes_read);
    }
    if (ok == JNI_TRUE && preemptible == JNI_FALSE) {
        if (d->is_remote) {
            trim_remote_cache(d);
        }
        if (recycle_interval_for(d) > RECYCLE_INTERVAL_HUGE) {
            recycle_document_if_needed(d);
        }
    }
    return ok;
}

static inline float absf_val(float v) {
    return v < 0.0f ? -v : v;
}

/* Verifies that a PDF page consists solely of a single opaque, standard-colorspace
 * DCTDecode (JPEG) image XObject covering the page bounds with a pure axis-aligned
 * 0/90/180/270-degree transform (no shear or mirror flips). Returns 1 and writes
 * clockwise display rotation (0/90/180/270) when eligible, 0 to fall back to PDFium (#61). */
static int inspect_single_jpeg_transform(FPDF_PAGE page, FPDF_PAGEOBJECT obj,
                                         int *rot_out, int *flip_x_out, int *flip_y_out) {
    if (FPDFPageObj_GetType(obj) != FPDF_PAGEOBJ_IMAGE) return 0;
    if (FPDFPageObj_HasTransparency(obj)) return 0;

    if (FPDFImageObj_GetImageFilterCount(obj) != 1) return 0;
    char filter_name[64];
    memset(filter_name, 0, sizeof(filter_name));
    unsigned long flen = FPDFImageObj_GetImageFilter(obj, 0, filter_name, sizeof(filter_name));
    if (flen == 0 || flen >= sizeof(filter_name)) return 0;
    if (strcmp(filter_name, "DCTDecode") != 0) return 0;

    FPDF_IMAGEOBJ_METADATA meta;
    memset(&meta, 0, sizeof(meta));
    if (!FPDFImageObj_GetImageMetadata(obj, page, &meta)) return 0;
    if (meta.width == 0 || meta.height == 0) return 0;
    int cs = meta.colorspace;
    int cs_ok = (cs == FPDF_COLORSPACE_DEVICERGB ||
                 cs == FPDF_COLORSPACE_DEVICEGRAY ||
                 cs == FPDF_COLORSPACE_CALRGB ||
                 cs == FPDF_COLORSPACE_CALGRAY ||
                 (cs == FPDF_COLORSPACE_ICCBASED &&
                  (meta.bits_per_pixel == 24 || meta.bits_per_pixel == 8)));
    if (!cs_ok) return 0;

    float page_w = FPDF_GetPageWidthF(page);
    float page_h = FPDF_GetPageHeightF(page);
    if (page_w <= 0.0f || page_h <= 0.0f) return 0;
    int page_rot = FPDFPage_GetRotation(page);
    if (page_rot < 0) page_rot = 0;
    page_rot &= 3;
    float unrot_w = (page_rot == 1 || page_rot == 3) ? page_h : page_w;
    float unrot_h = (page_rot == 1 || page_rot == 3) ? page_w : page_h;

    float left = 0.0f, bottom = 0.0f, right = 0.0f, top = 0.0f;
    if (!FPDFPageObj_GetBounds(obj, &left, &bottom, &right, &top)) return 0;
    float obj_w = right - left;
    float obj_h = top - bottom;
    float tol_w = unrot_w * FAST_JPEG_BOUNDS_TOLERANCE;
    float tol_h = unrot_h * FAST_JPEG_BOUNDS_TOLERANCE;
    if (obj_w < unrot_w - tol_w || obj_w > unrot_w + tol_w) return 0;
    if (obj_h < unrot_h - tol_h || obj_h > unrot_h + tol_h) return 0;
    if (absf_val(left) > tol_w || absf_val(bottom) > tol_h) return 0;

    FS_MATRIX m;
    if (!FPDFPageObj_GetMatrix(obj, &m)) return 0;
    float max_dim = unrot_w > unrot_h ? unrot_w : unrot_h;
    float eps = max_dim * FAST_JPEG_MATRIX_EPS;
    int obj_rot = 0;
    if (absf_val(m.b) <= eps && absf_val(m.c) <= eps) {
        if (m.a > eps && m.d > eps) {
            obj_rot = 0;
        } else if (m.a < -eps && m.d < -eps) {
            obj_rot = 180;
        } else {
            return 0;
        }
    } else if (absf_val(m.a) <= eps && absf_val(m.d) <= eps) {
        if (m.b < -eps && m.c > eps) {
            obj_rot = 90;
        } else if (m.b > eps && m.c < -eps) {
            obj_rot = 270;
        } else {
            return 0;
        }
    } else {
        return 0;
    }

    *rot_out = (obj_rot + page_rot * 90) % 360;
    *flip_x_out = 0;
    *flip_y_out = 0;
    return 1;
}

/* Extracts raw compressed JPEG bytes from an eligible single-image DCTDecode page without
 * invoking PDFium's full-resolution CFX_DIBitmap software decode (#61). Returns NULL on
 * any ineligible or mixed-content page so callers fall back seamlessly to PDFium. */
JNIEXPORT jbyteArray JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativeExtractSingleJpeg(JNIEnv *env, jclass clazz,
                                                            jlong handle, jint pageIndex,
                                                            jintArray transformOut) {
    (void) clazz;
    PdfDoc *d = (PdfDoc *) (intptr_t) handle;
    if (d == NULL || is_cancelled(d) || transformOut == NULL) return NULL;
    if ((*env)->GetArrayLength(env, transformOut) < 3) return NULL;

    if (d->is_remote && d->avail != NULL) {
        stage_page_avail(d, pageIndex, 0);
        if (is_cancelled(d)) return NULL;
    }

    uint8_t *raw_buf = NULL;
    unsigned long raw_got = 0;
    int rot = 0;
    int flip_x = 0;
    int flip_y = 0;
    int valid = 0;

    lock_pdfium_high();
    if (ensure_doc_locked(d)) {
        FPDF_PAGE page = ensure_page(d, pageIndex);
        if (page != NULL && !is_cancelled(d)) {
            int obj_count = FPDFPage_CountObjects(page);
            if (obj_count == 1) {
                FPDF_PAGEOBJECT obj = FPDFPage_GetObject(page, 0);
                if (obj != NULL &&
                    inspect_single_jpeg_transform(page, obj, &rot, &flip_x, &flip_y)) {
                    unsigned long raw_len = FPDFImageObj_GetImageDataRaw(obj, NULL, 0);
                    if (raw_len >= 4 && raw_len <= FAST_JPEG_MAX_BYTES) {
                        raw_buf = (uint8_t *) malloc(raw_len);
                        if (raw_buf != NULL) {
                            raw_got = FPDFImageObj_GetImageDataRaw(obj, raw_buf, raw_len);
                            if (raw_got >= 4 && raw_buf[0] == 0xFF && raw_buf[1] == 0xD8) {
                                d->fast_path_bytes_since_recycle += (size_t) raw_got;
                                valid = 1;
                            } else {
                                free(raw_buf);
                                raw_buf = NULL;
                            }
                        }
                    }
                }
            }
        }
    }
    pthread_mutex_unlock(&g_pdfium);

    if (!valid || raw_buf == NULL) return NULL;

    if (d->is_remote) {
        trim_remote_cache(d);
    }
    size_t fast_cap = atomic_load_explicit(&g_fast_jpeg_recycle_bytes, memory_order_relaxed);
    if (d->fast_path_bytes_since_recycle >= fast_cap) {
        recycle_document_if_needed(d);
    }

    jbyteArray out = (*env)->NewByteArray(env, (jsize) raw_got);
    if (out != NULL) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize) raw_got, (const jbyte *) raw_buf);
        jint tf[3] = { (jint) rot, (jint) flip_x, (jint) flip_y };
        (*env)->SetIntArrayRegion(env, transformOut, 0, 3, tf);
    }
    free(raw_buf);
    return out;
}

/* Pre-stages a remote PDF page's blocks into the bounded LRU cache outside g_pdfium so
 * upcoming page turns hit memory instead of serial SMB round-trips (#49). */
JNIEXPORT jboolean JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativePrefetchPage(JNIEnv *env, jclass clazz,
                                                       jlong handle, jint pageIndex) {
    (void) env; (void) clazz;
    PdfDoc *d = (PdfDoc *) (intptr_t) handle;
    if (d == NULL || !d->is_remote || d->avail == NULL || pageIndex < 0) return JNI_FALSE;
    int status = stage_page_avail(d, pageIndex, 1 /* preemptible */);
    return (status == PDF_DATA_AVAIL) ? JNI_TRUE : JNI_FALSE;
}

/* Resolves a bookmark to a 0-based page index, or -1 when it points somewhere we cannot
 * follow (an external file, a URI, or a destination the document never defines). */
static int bookmark_page(FPDF_DOCUMENT doc, FPDF_BOOKMARK bm) {
    FPDF_DEST dest = FPDFBookmark_GetDest(doc, bm);
    if (dest == NULL) {
        FPDF_ACTION action = FPDFBookmark_GetAction(bm);
        if (action != NULL && FPDFAction_GetType(action) == PDFACTION_GOTO) {
            dest = FPDFAction_GetDest(doc, action);
        }
    }
    return dest != NULL ? FPDFDest_GetDestPageIndex(doc, dest) : -1;
}

typedef struct {
    JNIEnv       *env;
    FPDF_DOCUMENT doc;
    int           n;        /* entries emitted so far */
    int           cap;
    jobjectArray  titles;   /* NULL on the counting pass */
    jint         *depths;
    jint         *pages;
} OutlineWalk;

/* Pre-order DFS. Runs twice with identical ordering: once to count, once to fill. Two passes
 * rather than a growable list because each title is a JNI local ref, and the default local
 * reference table holds far fewer than OUTLINE_MAX_ENTRIES of them. */
static void walk_outline(OutlineWalk *w, FPDF_BOOKMARK parent, int depth) {
    if (depth > OUTLINE_MAX_DEPTH) return;

    FPDF_BOOKMARK bm = FPDFBookmark_GetFirstChild(w->doc, parent);
    int siblings = 0;
    while (bm != NULL && w->n < w->cap && siblings < OUTLINE_MAX_SIBLINGS) {
        int slot = w->n++;

        if (w->titles != NULL) {
            /* FPDFBookmark_GetTitle returns UTF-16LE including the terminating NUL, and
             * returns the required byte count whatever buffer you pass. jchar is UTF-16 and
             * arm64 Android is little-endian, so NewString takes the buffer as-is. */
            unsigned long bytes = FPDFBookmark_GetTitle(bm, NULL, 0);
            jstring title = NULL;
            if (bytes >= 2 * sizeof(jchar)) {
                jchar *buf = malloc(bytes);
                if (buf != NULL) {
                    FPDFBookmark_GetTitle(bm, buf, bytes);
                    title = (*w->env)->NewString(w->env, buf,
                                                 (jsize) (bytes / sizeof(jchar)) - 1);
                    free(buf);
                }
            }
            if (title == NULL) title = (*w->env)->NewStringUTF(w->env, "");
            (*w->env)->SetObjectArrayElement(w->env, w->titles, slot, title);
            (*w->env)->DeleteLocalRef(w->env, title);

            w->depths[slot] = depth;
            w->pages[slot]  = bookmark_page(w->doc, bm);
        }

        walk_outline(w, bm, depth + 1);
        bm = FPDFBookmark_GetNextSibling(w->doc, bm);
        siblings++;
    }
}

/*
 * Returns the outline flattened into {String[] titles, int[] depths, int[] pageIndices},
 * all the same length, in pre-order. Flat parallel arrays rather than a node tree built in
 * C: the tree shape is fully recoverable from the depth column, and this needs no FindClass
 * or constructor lookup across the JNI boundary. A document with no outline returns three
 * empty arrays, never null.
 */
JNIEXPORT jobjectArray JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativeOutline(JNIEnv *env, jclass clazz, jlong handle) {
    (void) clazz;
    PdfDoc *d = (PdfDoc *) (intptr_t) handle;
    if (d == NULL) return NULL;

    jclass stringClass = (*env)->FindClass(env, "java/lang/String");
    jclass objectClass = (*env)->FindClass(env, "java/lang/Object");
    if (stringClass == NULL || objectClass == NULL) return NULL;

    pthread_mutex_lock(&g_pdfium);
    int n = 0;
    if (!is_cancelled(d) && d->doc != NULL) {
        OutlineWalk count = { env, d->doc, 0, OUTLINE_MAX_ENTRIES, NULL, NULL, NULL };
        walk_outline(&count, NULL, 0);
        n = count.n;
    }
    pthread_mutex_unlock(&g_pdfium);

    jobjectArray titles = (*env)->NewObjectArray(env, (jsize) n, stringClass, NULL);
    jintArray    depths = (*env)->NewIntArray(env, (jsize) n);
    jintArray    pages  = (*env)->NewIntArray(env, (jsize) n);
    if (titles == NULL || depths == NULL || pages == NULL) return NULL;

    if (n > 0) {
        jint *depthBuf = calloc((size_t) n, sizeof(jint));
        jint *pageBuf  = calloc((size_t) n, sizeof(jint));
        if (depthBuf == NULL || pageBuf == NULL) { free(depthBuf); free(pageBuf); return NULL; }

        pthread_mutex_lock(&g_pdfium);
        if (!is_cancelled(d) && d->doc != NULL) {
            OutlineWalk fill = { env, d->doc, 0, n, titles, depthBuf, pageBuf };
            walk_outline(&fill, NULL, 0);
        }
        pthread_mutex_unlock(&g_pdfium);

        (*env)->SetIntArrayRegion(env, depths, 0, (jsize) n, depthBuf);
        (*env)->SetIntArrayRegion(env, pages, 0, (jsize) n, pageBuf);
        free(depthBuf);
        free(pageBuf);
    }

    jobjectArray out = (*env)->NewObjectArray(env, 3, objectClass, NULL);
    if (out == NULL) return NULL;
    (*env)->SetObjectArrayElement(env, out, 0, titles);
    (*env)->SetObjectArrayElement(env, out, 1, depths);
    (*env)->SetObjectArrayElement(env, out, 2, pages);
    return out;
}

JNIEXPORT void JNICALL
Java_com_inkvault_source_pdf_Pdfium_nativeConfigureRemoteCache(
    JNIEnv *env, jclass clazz, jlong cacheMaxBytes, jint prefetchChunkBytes) {
    (void) env;
    (void) clazz;
    size_t cap = (cacheMaxBytes > 0) ? (size_t) cacheMaxBytes : REMOTE_CACHE_MAX_BYTES;
    if (cap < REMOTE_CACHE_MIN_BYTES) cap = REMOTE_CACHE_MIN_BYTES;
    if (cap > REMOTE_CACHE_CAP_BYTES) cap = REMOTE_CACHE_CAP_BYTES;
    atomic_store_explicit(&g_remote_cache_max_bytes, cap, memory_order_relaxed);

    size_t blocks = (prefetchChunkBytes > 0)
        ? ((size_t) prefetchChunkBytes + REMOTE_BLOCK_SIZE - 1u) / REMOTE_BLOCK_SIZE
        : DEFAULT_PREFETCH_BLOCKS;
    if (blocks < 1u) blocks = 1u;
    if (blocks > MAX_PREFETCH_BLOCKS) blocks = MAX_PREFETCH_BLOCKS;
    atomic_store_explicit(&g_prefetch_chunk_blocks, blocks, memory_order_relaxed);

    int huge_interval = RECYCLE_INTERVAL_HUGE;
    size_t fast_recycle = FAST_JPEG_RECYCLE_BYTES;
    if (cap >= FLAGSHIP_CACHE_THRESHOLD_BYTES) {
        huge_interval = RECYCLE_INTERVAL_HUGE_FLAGSHIP;
        fast_recycle = FAST_JPEG_RECYCLE_FLAGSHIP_BYTES;
    } else if (cap >= MIDRANGE_CACHE_THRESHOLD_BYTES) {
        huge_interval = RECYCLE_INTERVAL_HUGE_MID;
        fast_recycle = FAST_JPEG_RECYCLE_MID_BYTES;
    }
    atomic_store_explicit(&g_huge_recycle_interval, huge_interval, memory_order_relaxed);
    atomic_store_explicit(&g_fast_jpeg_recycle_bytes, fast_recycle, memory_order_relaxed);
}
