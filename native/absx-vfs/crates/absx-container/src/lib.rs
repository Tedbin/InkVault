//! ZIP/ZIP64/ZipCrypto central directory parser and archive header offset checkpoint index.

pub mod zip;
pub mod zipcrypto;

pub use zip::{
    ContainerError, ReadRange, ZipDirectory, ZipEntry, CD_MAX_BYTES, METHOD_DEFLATED,
    METHOD_STORED,
};
pub use zipcrypto::ZipCryptoDecryptor;
