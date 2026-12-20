//! Crash-safe L1 RAM + L2 Sparse File Block Cache for Absolutex VFS.

pub const BLOCK_SIZE: usize = 512 * 1024;
pub const HEADER_SUB_BLOCK_SIZE: usize = 64 * 1024;
