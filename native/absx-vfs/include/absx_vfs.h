#ifndef ABSX_VFS_H
#define ABSX_VFS_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct AbsxStream AbsxStream;

typedef enum {
    ABSX_PRIO_VISIBLE  = 0,  /* Current visible page / FPDFAvail urgent segment */
    ABSX_PRIO_HEADER   = 1,  /* Container directory / inline header short read (32-64 KiB) */
    ABSX_PRIO_PREFETCH = 2,  /* Background prefetch window (512 KiB - 1 MiB) */
    ABSX_PRIO_COVER    = 3,  /* Shelf cover extraction (cancellable) */
} AbsxPriority;

/**
 * Exact-or-error backend read callback: fills [dst, dst+len) from [offset, offset+len).
 * Returns bytes read (== len on success), or negative errno / -1 on failure.
 */
typedef int64_t (*AbsxBackendReadFn)(void *ctx, uint64_t offset, uint8_t *dst, size_t len);
typedef void (*AbsxBackendCloseFn)(void *ctx);

typedef struct {
    uint64_t bytes_per_sec;
    uint64_t l1_hit_bytes;
    uint64_t l2_hit_bytes;
    uint64_t net_fetched_bytes;
    uint32_t in_flight_credits;
} AbsxStreamMetrics;

/**
 * Creates a cached stream backed by an arbitrary callback (JVM RangeTransport, file, or native SMB).
 * [cache_dir] and [cache_key] may be NULL to disable L2 disk persistence (RAM-only L1).
 */
AbsxStream *absx_stream_create_callback(
    uint64_t file_size,
    AbsxBackendReadFn read_fn,
    AbsxBackendCloseFn close_fn,
    void *ctx,
    const char *cache_dir,
    const char *cache_key
);

void absx_stream_destroy(AbsxStream *stream);
uint64_t absx_stream_size(const AbsxStream *stream);

/**
 * Reads exactly [len] bytes starting at [offset] into [dst].
 * Returns bytes read (>= 0) or negative error code on failure/EOF.
 */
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
void absx_stream_metrics(const AbsxStream *stream, AbsxStreamMetrics *out);

#ifdef __cplusplus
}
#endif

#endif /* ABSX_VFS_H */
