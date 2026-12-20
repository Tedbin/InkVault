//! Standard PKWARE ZipCrypto stream decryptor (compatibility opening only).

use std::sync::OnceLock;

use crate::zip::ContainerError;

const KEY0_INIT: u32 = 0x1234_5678;
const KEY1_INIT: u32 = 0x2345_6789;
const KEY2_INIT: u32 = 0x3456_7890;
const KEY1_MULT: u32 = 134_775_813;

/// Length of the ZipCrypto encryption header preceding each encrypted entry's payload.
pub const ENCRYPTION_HEADER_LEN: usize = 12;

fn crc32_table() -> &'static [u32; 256] {
    static TABLE: OnceLock<[u32; 256]> = OnceLock::new();
    TABLE.get_or_init(|| {
        let mut table = [0u32; 256];
        for (i, slot) in table.iter_mut().enumerate() {
            let mut c = i as u32;
            for _ in 0..8 {
                c = if (c & 1) != 0 {
                    0xEDB8_8320 ^ (c >> 1)
                } else {
                    c >> 1
                };
            }
            *slot = c;
        }
        table
    })
}

#[inline]
fn crc32_byte(crc: u32, byte: u8) -> u32 {
    let table = crc32_table();
    (crc >> 8) ^ table[((crc ^ u32::from(byte)) & 0xFF) as usize]
}

/// Computes standard IEEE CRC-32 checksum used by ZIP entries and index blobs.
pub fn crc32(data: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in data {
        crc = crc32_byte(crc, b);
    }
    !crc
}

/// Streaming ZipCrypto decryptor maintaining the 3×32-bit PKWARE key state.
#[derive(Debug, Clone)]
pub struct ZipCryptoDecryptor {
    keys: [u32; 3],
}

impl ZipCryptoDecryptor {
    /// Initializes key state from `password` and validates the 12-byte encryption `header`
    /// against `check_byte` (`(crc32 >> 24) as u8`, or `(mod_time >> 8) as u8` when bit 3 is set).
    pub fn new(
        password: &[u8],
        header: &[u8; ENCRYPTION_HEADER_LEN],
        check_byte: u8,
    ) -> Result<Self, ContainerError> {
        let mut decryptor = Self::from_password(password);
        let mut decrypted = *header;
        decryptor.decrypt_in_place(&mut decrypted);
        if decrypted[ENCRYPTION_HEADER_LEN - 1] != check_byte {
            return Err(ContainerError::InvalidPassword);
        }
        Ok(decryptor)
    }

    fn from_password(password: &[u8]) -> Self {
        let mut state = Self {
            keys: [KEY0_INIT, KEY1_INIT, KEY2_INIT],
        };
        for &b in password {
            state.update_keys(b);
        }
        state
    }

    #[inline]
    fn keystream_byte(&self) -> u8 {
        let temp = (self.keys[2] | 2) & 0xFFFF;
        (((temp * (temp ^ 1)) >> 8) & 0xFF) as u8
    }

    #[inline]
    fn update_keys(&mut self, plaintext_byte: u8) {
        self.keys[0] = crc32_byte(self.keys[0], plaintext_byte);
        self.keys[1] = self.keys[1]
            .wrapping_add(self.keys[0] & 0xFF)
            .wrapping_mul(KEY1_MULT)
            .wrapping_add(1);
        self.keys[2] = crc32_byte(self.keys[2], (self.keys[1] >> 24) as u8);
    }

    /// Decrypts `buf` in place, advancing the streaming key state.
    pub fn decrypt_in_place(&mut self, buf: &mut [u8]) {
        for byte in buf.iter_mut() {
            let plain = *byte ^ self.keystream_byte();
            self.update_keys(plain);
            *byte = plain;
        }
    }

    /// Decrypts `data` into a newly allocated buffer, advancing the streaming key state.
    pub fn decrypt_vec(&mut self, data: &[u8]) -> Vec<u8> {
        let mut out = data.to_vec();
        self.decrypt_in_place(&mut out);
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encrypt_payload(password: &[u8], check_byte: u8, plaintext: &[u8]) -> ([u8; 12], Vec<u8>) {
        let mut state = ZipCryptoDecryptor::from_password(password);
        let mut header = [
            0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xAA, 0xBB, check_byte,
        ];
        for b in header.iter_mut() {
            let plain = *b;
            let cipher = plain ^ state.keystream_byte();
            state.update_keys(plain);
            *b = cipher;
        }
        let mut body = plaintext.to_vec();
        for b in body.iter_mut() {
            let plain = *b;
            let cipher = plain ^ state.keystream_byte();
            state.update_keys(plain);
            *b = cipher;
        }
        (header, body)
    }

    #[test]
    fn decrypts_valid_password_streaming_in_chunks() {
        let password = b"secret-manga-pw";
        let plaintext = b"JPEG-like stream bytes 0123456789abcdef!";
        let check_byte = (crc32(plaintext) >> 24) as u8;
        let (header, cipher) = encrypt_payload(password, check_byte, plaintext);

        let mut dec = ZipCryptoDecryptor::new(password, &header, check_byte).unwrap();
        let (c1, c2) = cipher.split_at(11);
        let mut out = dec.decrypt_vec(c1);
        out.extend_from_slice(&dec.decrypt_vec(c2));
        assert_eq!(out, plaintext);
    }

    #[test]
    fn rejects_wrong_password() {
        let plaintext = b"top secret page";
        let check_byte = (crc32(plaintext) >> 24) as u8;
        let (header, _) = encrypt_payload(b"correct-horse", check_byte, plaintext);

        let err = ZipCryptoDecryptor::new(b"wrong-password", &header, check_byte).unwrap_err();
        assert_eq!(err, ContainerError::InvalidPassword);
    }

    #[test]
    fn crc32_matches_standard_test_vector() {
        assert_eq!(crc32(b"123456789"), 0xCBF4_3926);
    }
}
