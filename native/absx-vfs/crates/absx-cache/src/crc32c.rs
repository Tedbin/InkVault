//! Pure Rust CRC32C (Castagnoli, polynomial 0x82F6_3B78) with no external dependencies.

const CRC32C_TABLE: [u32; 256] = {
    let mut table = [0u32; 256];
    let mut i = 0;
    while i < 256 {
        let mut crc = i as u32;
        let mut j = 0;
        while j < 8 {
            if (crc & 1) != 0 {
                crc = (crc >> 1) ^ 0x82F6_3B78;
            } else {
                crc >>= 1;
            }
            j += 1;
        }
        table[i] = crc;
        i += 1;
    }
    table
};

/// Computes incremental CRC32C over `bytes` starting from `initial` (pass `0` for a fresh digest).
pub fn crc32c_update(initial: u32, bytes: &[u8]) -> u32 {
    let mut crc = !initial;
    for &b in bytes {
        let idx = ((crc ^ (b as u32)) & 0xFF) as usize;
        crc = (crc >> 8) ^ CRC32C_TABLE[idx];
    }
    !crc
}
