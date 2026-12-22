//! Random numbers for the search's tests.

/// A xorshift generator: the same numbers on every run, without a crate.
pub struct Random(pub u64);

impl Random {
    pub fn below(&mut self, bound: u64) -> u64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        self.0 % bound
    }

    pub fn sorted(&mut self, count: usize, bound: u64) -> Vec<i32> {
        let mut values: Vec<i32> = (0..count).map(|_| self.below(bound) as i32).collect();
        values.sort_unstable();
        values
    }
}
