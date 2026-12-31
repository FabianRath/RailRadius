//! Reading the server's binary block files (Java's `BinaryBlocks.Reader`, `VarInts`, `PackedStrings`): the
//! magic `RRST`, a format version, a 32-byte hash, the block count, then each block as its element size (1, 4 or 8
//! bytes), its length in elements and the elements, little-endian.

const MAGIC: &[u8] = b"RRST";
const HASH_BYTES: usize = 32;
// About what a front-coded string shares with the one before
const SHARED_BYTES: usize = 16;

pub struct BlockReader<'a> {
    bytes: &'a [u8],
    position: usize,
    block_count: usize,
    blocks_read: usize,
}

impl<'a> BlockReader<'a> {
    /// Fails before reading any block if the bytes are no block file of this format version.
    pub fn new(bytes: &'a [u8], format_version: i32) -> Result<Self, String> {
        let mut reader = BlockReader { bytes, position: 0, block_count: 0, blocks_read: 0 };
        if reader.take(MAGIC.len())? != MAGIC {
            return Err("The file is no binary cache file".to_string());
        }
        let version = reader.int()?;
        if version != format_version {
            return Err(format!("The file has format version {version}, expected {format_version}"));
        }
        reader.take(HASH_BYTES)?;
        reader.block_count = reader.int()? as usize;
        Ok(reader)
    }

    pub fn bytes(&mut self) -> Result<&'a [u8], String> {
        let length = self.block_length(1)?;
        self.take(length)
    }

    /// The block's words where they are in the file.
    pub fn longs(&mut self) -> Result<Longs<'a>, String> {
        let length = self.block_length(8)?;
        Ok(Longs(self.take(length * 8)?.as_chunks().0))
    }

    /// Fails if blocks are left: the reader and the writer disagree about the layout.
    pub fn check_all_read(&self) -> Result<(), String> {
        if self.blocks_read != self.block_count {
            return Err(format!("Read {} of {} blocks", self.blocks_read, self.block_count));
        }
        Ok(())
    }

    fn block_length(&mut self, element_bytes: i32) -> Result<usize, String> {
        if self.blocks_read == self.block_count {
            return Err(format!("No block left of {}", self.block_count));
        }
        let actual = self.int()?;
        if actual != element_bytes {
            return Err(format!("Block {} has {actual}-byte elements, expected {element_bytes}", self.blocks_read));
        }
        self.blocks_read += 1;
        let length = self.int()?;
        usize::try_from(length).map_err(|_| format!("Block {} has a negative length", self.blocks_read - 1))
    }

    fn int(&mut self) -> Result<i32, String> {
        Ok(i32::from_le_bytes(self.take(4)?.try_into().unwrap()))
    }

    fn take(&mut self, count: usize) -> Result<&'a [u8], String> {
        let end = self.position.checked_add(count).filter(|&end| end <= self.bytes.len());
        let end = end.ok_or_else(|| format!("The file ends in block {}", self.blocks_read))?;
        let taken = &self.bytes[self.position..end];
        self.position = end;
        Ok(taken)
    }
}

/// Writes a block file as [`BlockReader`] reads it, its hash all zeros.
pub struct BlockWriter {
    bytes: Vec<u8>,
    block_count: i32,
}

impl BlockWriter {
    pub fn new(format_version: i32) -> Self {
        let bytes = [MAGIC, &format_version.to_le_bytes(), &[0; HASH_BYTES], &[0; 4]].concat();
        BlockWriter { bytes, block_count: 0 }
    }

    pub fn bytes(&mut self, values: &[u8]) {
        self.block(1, values);
    }

    /// Words given as their bytes, little-endian.
    pub fn longs(&mut self, words: &[u8]) {
        self.block(8, words);
    }

    pub fn finish(mut self) -> Vec<u8> {
        let count_at = MAGIC.len() + 4 + HASH_BYTES;
        self.bytes[count_at..count_at + 4].copy_from_slice(&self.block_count.to_le_bytes());
        self.bytes
    }

    fn block(&mut self, element_bytes: i32, values: &[u8]) {
        self.block_count += 1;
        self.bytes.extend_from_slice(&element_bytes.to_le_bytes());
        // A file has no block of 2 GB
        self.bytes.extend_from_slice(&((values.len() / element_bytes as usize) as i32).to_le_bytes());
        self.bytes.extend_from_slice(values);
    }
}

/// Little-endian words that need not be aligned.
#[derive(Clone, Copy)]
pub struct Longs<'a>(&'a [[u8; 8]]);

impl<'a> Longs<'a> {
    pub fn bytes(self) -> &'a [u8] {
        self.0.as_flattened()
    }

    /// 0 past the end.
    #[inline(always)]
    pub fn word(&self, index: usize) -> u64 {
        self.0.get(index).map_or(0, |&bytes| u64::from_le_bytes(bytes))
    }
}

/// Strings stored as one UTF-8 blob, each ended by a zero byte, read in order.
#[derive(Clone)]
pub struct PackedStrings<'a> {
    blob: &'a [u8],
}

impl<'a> PackedStrings<'a> {
    pub fn read(reader: &mut BlockReader<'a>) -> Result<Self, String> {
        Ok(PackedStrings::of(reader.bytes()?))
    }

    pub fn of(blob: &'a [u8]) -> Self {
        PackedStrings { blob }
    }

    pub fn next(&mut self) -> Result<&'a str, String> {
        let end = self.blob.iter().position(|&byte| byte == 0).ok_or("The strings end inside one")?;
        let string = &self.blob[..end];
        self.blob = &self.blob[end + 1..];
        std::str::from_utf8(string).map_err(|_| "A string is no UTF-8".to_string())
    }

    /// How many strings are left.
    pub fn len(&self) -> usize {
        self.blob.iter().filter(|&&byte| byte == 0).count()
    }

    /// How much text is left.
    pub fn bytes(&self) -> usize {
        self.blob.len()
    }
}

/// Strings stored as how many bytes each shares with the one before and, packed, the rest of each; read in order.
#[derive(Clone)]
pub struct FrontCoded<'a> {
    shared: VarInts<'a>,
    pub rests: PackedStrings<'a>,
    // The one read last
    string: String,
}

impl<'a> FrontCoded<'a> {
    pub fn read(reader: &mut BlockReader<'a>) -> Result<Self, String> {
        Ok(FrontCoded::of(reader.bytes()?, reader.bytes()?))
    }

    pub fn of(shared: &'a [u8], rests: &'a [u8]) -> Self {
        FrontCoded { shared: VarInts::new(shared), rests: PackedStrings::of(rests), string: String::new() }
    }

    pub fn next(&mut self) -> Result<&str, String> {
        let shared = self.shared.next()? as usize;
        if !self.string.is_char_boundary(shared) {
            return Err("A string shares more than the one before has".to_string());
        }
        self.string.truncate(shared);
        self.string.push_str(self.rests.next()?);
        Ok(&self.string)
    }

    /// How many strings there are.
    pub fn len(&self) -> usize {
        self.shared.count()
    }

    /// About how much text is left. A guess at the shared bytes: a damaged file's numbers are only checked as read.
    pub fn bytes(&self) -> usize {
        self.rests.bytes() + self.len() * SHARED_BYTES
    }
}

/// Unsigned numbers of 7 bits per byte, the high bit set on all but the last.
#[derive(Clone)]
pub struct VarInts<'a> {
    bytes: &'a [u8],
    position: usize,
}

impl<'a> VarInts<'a> {
    pub fn new(bytes: &'a [u8]) -> Self {
        VarInts { bytes, position: 0 }
    }

    pub fn has_next(&self) -> bool {
        self.position < self.bytes.len()
    }

    #[inline(always)]
    pub fn next(&mut self) -> Result<u64, String> {
        // Most take one byte
        if let Some(&first) = self.bytes.get(self.position).filter(|&&first| first & 0x80 == 0) {
            self.position += 1;
            return Ok(u64::from(first));
        }
        let mut value = 0u64;
        let mut shift = 0;
        loop {
            let current = *self.bytes.get(self.position).ok_or("Numbers end inside one")?;
            self.position += 1;
            value |= u64::from(current & 0x7f).checked_shl(shift).unwrap_or(0);
            shift += 7;
            if current & 0x80 == 0 {
                return Ok(value);
            }
        }
    }

    /// How many numbers there are, read or not.
    pub fn count(&self) -> usize {
        self.bytes.iter().filter(|&&byte| byte & 0x80 == 0).count()
    }

    pub fn check_all_read(&self) -> Result<(), String> {
        if self.has_next() {
            return Err(format!("{} bytes of numbers left", self.bytes.len() - self.position));
        }
        Ok(())
    }
}

/// Numbers given out from 0 on as each is first used: 0 stands for the next new one, else how far a known one is below
/// that.
pub struct NewOrKnown<'a> {
    codes: VarInts<'a>,
    next: u32,
}

impl<'a> NewOrKnown<'a> {
    pub fn new(bytes: &'a [u8]) -> Self {
        NewOrKnown { codes: VarInts::new(bytes), next: 0 }
    }

    #[inline(always)]
    pub fn next(&mut self) -> Result<u32, String> {
        let code = self.codes.next()? as u32;
        if code == 0 {
            self.next += 1;
            return Ok(self.next - 1);
        }
        self.next.checked_sub(code).ok_or_else(|| "A number below 0".to_string())
    }

    pub fn has_next(&self) -> bool {
        self.codes.has_next()
    }
}

/// 0, 1, 2, 3, … back to 0, -1, 1, -2, …
pub fn unzigzag(code: u64) -> i32 {
    ((code >> 1) as i64 ^ -((code & 1) as i64)) as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn varints_read_seven_bits_a_byte() {
        let mut numbers = VarInts::new(&[0x05, 0xac, 0x02]);
        assert_eq!(numbers.next().unwrap(), 5);
        assert_eq!(numbers.next().unwrap(), 300);
        assert!(numbers.check_all_read().is_ok());
    }

    #[test]
    fn numbers_given_out_by_first_use_come_back() {
        let mut numbers = NewOrKnown::new(&[0, 0, 1, 2, 0, 3]);
        assert_eq!([0; 6].map(|_| numbers.next().unwrap()), [0, 1, 1, 0, 2, 0]);
        assert!(NewOrKnown::new(&[1]).next().is_err());
    }

    #[test]
    fn front_coded_strings_take_the_start_of_the_one_before() {
        let shared = VarInts::new(&[0, 2, 3]);
        let rests = PackedStrings { blob: b"abc\0d\0\0" };
        let mut strings = FrontCoded { shared, rests, string: String::new() };
        assert_eq!([(); 3].map(|_| strings.next().unwrap().to_string()), ["abc", "abd", "abd"]);
    }

    #[test]
    fn a_file_of_another_format_version_is_refused() {
        let file = [&MAGIC[..], &8i32.to_le_bytes()].concat();
        let refusal = BlockReader::new(&file, 9).err();
        assert_eq!(refusal, Some("The file has format version 8, expected 9".to_string()));
    }

    #[test]
    fn unzigzag_alternates_signs() {
        assert_eq!([0, 1, 2, 3].map(unzigzag), [0, -1, 1, -2]);
    }
}
