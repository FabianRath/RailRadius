//! Reading the server's binary block files (Java's `BinaryBlocks.Reader`, `VarInts.Reader`, `PackedStrings`): the
//! magic `RRST`, a format version, a 32-byte hash, the block count, then each block as its element size (1, 4 or 8
//! bytes), its length in elements and the elements, little-endian.

const MAGIC: &[u8] = b"RRST";
const HASH_BYTES: usize = 32;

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

    pub fn ints(&mut self) -> Result<Vec<i32>, String> {
        let length = self.block_length(4)?;
        Ok(self.take(length * 4)?.chunks_exact(4).map(|b| i32::from_le_bytes(b.try_into().unwrap())).collect())
    }

    /// The block's numbers where they are in the file.
    pub fn raw_ints(&mut self) -> Result<Ints<'a>, String> {
        let length = self.block_length(4)?;
        Ok(Ints(self.take(length * 4)?.as_chunks().0))
    }

    /// The block's numbers where they are in the file.
    pub fn raw_longs(&mut self) -> Result<Longs<'a>, String> {
        let length = self.block_length(8)?;
        Ok(Longs(self.take(length * 8)?.as_chunks().0))
    }

    pub fn longs(&mut self) -> Result<Vec<u64>, String> {
        let length = self.block_length(8)?;
        Ok(self.take(length * 8)?.chunks_exact(8).map(|b| u64::from_le_bytes(b.try_into().unwrap())).collect())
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

/// Little-endian numbers that need not be aligned.
#[derive(Clone, Copy)]
pub struct Ints<'a>(&'a [[u8; 4]]);

impl Ints<'_> {
    pub fn len(&self) -> usize {
        self.0.len()
    }

    #[inline(always)]
    pub fn get(&self, index: usize) -> i32 {
        i32::from_le_bytes(self.0[index])
    }

    pub fn iter(&self) -> impl Iterator<Item = i32> {
        self.0.iter().map(|&bytes| i32::from_le_bytes(bytes))
    }
}

/// Little-endian words that need not be aligned.
#[derive(Clone, Copy)]
pub struct Longs<'a>(&'a [[u8; 8]]);

impl Longs<'_> {
    pub fn iter(&self) -> impl Iterator<Item = u64> {
        self.0.iter().map(|&bytes| u64::from_le_bytes(bytes))
    }

    /// 0 past the end.
    #[inline(always)]
    pub fn word(&self, index: usize) -> u64 {
        self.0.get(index).map_or(0, |&bytes| u64::from_le_bytes(bytes))
    }
}

/// Strings stored as one UTF-8 blob and the offsets of each one's start, plus one for the end.
pub struct PackedStrings<'a> {
    blob: &'a [u8],
    offsets: Ints<'a>,
}

impl<'a> PackedStrings<'a> {
    pub fn read(reader: &mut BlockReader<'a>) -> Result<Self, String> {
        Ok(PackedStrings { blob: reader.bytes()?, offsets: reader.raw_ints()? })
    }

    pub fn len(&self) -> usize {
        self.offsets.len().saturating_sub(1)
    }

    pub fn get(&self, index: usize) -> Result<&'a str, String> {
        let bytes = &self.blob[self.offsets.get(index) as usize..self.offsets.get(index + 1) as usize];
        std::str::from_utf8(bytes).map_err(|_| format!("String {index} is no UTF-8"))
    }

    pub fn bytes(&self) -> usize {
        self.blob.len()
    }
}

/// Unsigned numbers of 7 bits per byte, the high bit set on all but the last.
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

    pub fn next(&mut self) -> Result<u64, String> {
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

    pub fn check_all_read(&self) -> Result<(), String> {
        if self.has_next() {
            return Err(format!("{} bytes of numbers left", self.bytes.len() - self.position));
        }
        Ok(())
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
    fn unzigzag_alternates_signs() {
        assert_eq!([0, 1, 2, 3].map(unzigzag), [0, -1, 1, -2]);
    }
}
