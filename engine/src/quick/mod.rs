//! The quick file (#485): the browser's timetable as the server sends it. It holds the columns of Java's
//! `BrowserDataFile` as small numbers, each the difference to what is likely (the last trip on the same stops, the last
//! time on the same leg), which gzip and brotli pack much better. [`pack`] makes it of such a file and [`unpack`] makes
//! the file again, byte for byte, but that the stations' places are moved to a grid ([`places`]). Trips and stations keep
//! their order, so searches find the same.
//!
//! The file is a block file like the one it was made of (`blocks`), all its blocks bytes, its format version the same;
//! the hash in its head is a checksum of all that follows, so that a damaged file ends with an error.

pub(crate) mod days;
mod hash;
mod marks;
#[cfg(not(target_arch = "wasm32"))]
pub(crate) mod native;
pub(crate) mod places;
pub(crate) mod profiles;
pub(crate) mod trips;

use crate::blocks::{BlockReader, BlockWriter, VarInts};
use crate::data_file::{self, FORMAT_VERSION};

/// The blocks of the quick file, in order: first those taken over as they are.
const KEPT: [usize; 18] = [
    raw::NOTICE, raw::ID_SHARED, raw::ID_RESTS, raw::NAMES, raw::COUNTRIES, raw::CITY_IDS, raw::CITY_SIZES,
    raw::CITY_STATIONS, raw::STOP_COUNTS, raw::STATION_CODES, raw::TRIP_SEQUENCE, raw::QUALITY, raw::RARE,
    raw::CHANGE_MINUTES, raw::CHECK_IN_MINUTES, raw::CHECK_IN, raw::FEED_TRIPS, raw::FEED_DAYS,
];

/// The blocks of the unpacked file, in the order Java writes them.
pub(crate) mod raw {
    pub const NOTICE: usize = 0;
    pub const ID_SHARED: usize = 1;
    pub const ID_RESTS: usize = 2;
    pub const NAMES: usize = 3;
    pub const COUNTRIES: usize = 4;
    pub const LATITUDES: usize = 5;
    pub const LONGITUDES: usize = 6;
    pub const CITY_IDS: usize = 7;
    pub const CITY_SIZES: usize = 8;
    pub const CITY_STATIONS: usize = 9;
    pub const STOP_COUNTS: usize = 10;
    pub const STATION_CODES: usize = 11;
    pub const TRIP_SEQUENCE: usize = 12;
    pub const DIFFERENCES: usize = 13;
    pub const PROFILE_CODES: usize = 14;
    pub const TRIP_BASE: usize = 15;
    pub const NO_BOARDING: usize = 16;
    pub const NO_ALIGHTING: usize = 17;
    pub const FIRST_WORDS: usize = 18;
    pub const WORD_COUNTS: usize = 19;
    pub const WORDS: usize = 20;
    pub const EVERY_DAY: usize = 21;
    pub const TRIP_DAYS: usize = 22;
    pub const QUALITY: usize = 23;
    pub const RARE: usize = 24;
    pub const CHANGE_MINUTES: usize = 25;
    pub const CHECK_IN_MINUTES: usize = 26;
    pub const CHECK_IN: usize = 27;
    pub const FEED_TRIPS: usize = 28;
    pub const FEED_DAYS: usize = 29;
    pub const COUNT: usize = 30;
    /// Those of 8-byte words; the others are bytes.
    pub const LONGS: [usize; 3] = [NO_BOARDING, NO_ALIGHTING, WORDS];
}

/// A block's numbers, written one after the other.
#[derive(Default)]
pub(crate) struct Numbers(pub(crate) Vec<u8>);

impl Numbers {
    pub(crate) fn put(&mut self, mut number: u64) {
        while number >= 0x80 {
            self.0.push(number as u8 | 0x80);
            number >>= 7;
        }
        self.0.push(number as u8);
    }
}

pub(crate) fn zigzag(value: i32) -> u64 {
    let value = i64::from(value);
    (value << 1 ^ value >> 63) as u64
}

/// The quick file of the browser timetable file.
pub fn pack(file: &[u8]) -> Result<Vec<u8>, String> {
    data_file::read(file)?;
    let mut reader = BlockReader::new(file, FORMAT_VERSION)?;
    let mut blocks = [&[][..]; raw::COUNT];
    for (index, block) in blocks.iter_mut().enumerate() {
        *block = if raw::LONGS.contains(&index) { reader.longs()?.bytes() } else { reader.bytes()? };
    }
    // A block that Java writes and this list lacks would not come back
    reader.check_all_read()?;
    let trips = trips::Sequences::read(blocks[raw::STOP_COUNTS], blocks[raw::STATION_CODES],
                                       blocks[raw::ID_SHARED], blocks[raw::TRIP_SEQUENCE])?;
    let mut out = BlockWriter::new(FORMAT_VERSION);
    for index in KEPT {
        out.bytes(blocks[index]);
    }
    places::pack(blocks[raw::LATITUDES], blocks[raw::LONGITUDES], &mut out);
    let patterns = trips.pack(&blocks, &mut out)?;
    days::pack(&blocks, &patterns, &mut out)?;
    marks::pack(&blocks, &trips, &mut out)?;
    let mut file = out.finish();
    let checksum = checksum(&file[HEAD_BYTES..]);
    file[CHECKSUM].copy_from_slice(&checksum);
    Ok(file)
}

// Magic, version and hash; the checksum lies at the hash's start
const HEAD_BYTES: usize = 40;
const CHECKSUM: std::ops::Range<usize> = 8..16;

/// The browser timetable file of the quick file.
pub fn unpack(file: &[u8]) -> Result<Vec<u8>, String> {
    let mut reader = BlockReader::new(file, FORMAT_VERSION)?;
    if file.get(CHECKSUM) != Some(&checksum(&file[HEAD_BYTES..])[..]) {
        return Err("The file is damaged: its checksum is another".to_string());
    }
    let mut blocks: [Vec<u8>; raw::COUNT] = std::array::from_fn(|_| Vec::new());
    for index in KEPT {
        blocks[index] = reader.bytes()?.to_vec();
    }
    let station_count = VarInts::new(&blocks[raw::ID_SHARED]).count();
    places::unpack(&mut reader, station_count, &mut blocks)?;
    let trips = trips::Sequences::read(&blocks[raw::STOP_COUNTS], &blocks[raw::STATION_CODES],
                                       &blocks[raw::ID_SHARED], &blocks[raw::TRIP_SEQUENCE])?;
    let patterns = trips.unpack(&mut reader, &mut blocks)?;
    days::unpack(&mut reader, &patterns, &mut blocks)?;
    marks::unpack(&mut reader, &trips, &mut blocks)?;
    reader.check_all_read()?;
    let mut out = BlockWriter::new(FORMAT_VERSION);
    for (index, block) in blocks.iter().enumerate() {
        if raw::LONGS.contains(&index) { out.longs(block) } else { out.bytes(block) }
    }
    Ok(out.finish())
}

/// FNV-1a, 64 bits.
pub(crate) fn checksum(bytes: &[u8]) -> [u8; 8] {
    bytes.iter()
        .fold(0xcbf2_9ce4_8422_2325u64, |hash, &byte| (hash ^ u64::from(byte)).wrapping_mul(0x100_0000_01b3))
        .to_le_bytes()
}

#[cfg(test)]
pub(crate) mod tests;
