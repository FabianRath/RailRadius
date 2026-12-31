//! A small hash table of numbers, and lists by station: what the parts look up.

/// Hashed keys (not 0) with a number each, 0 where there is none. Only half of a key is kept: rarely, two are taken for
/// one, by both ends alike.
pub struct Table {
    places: Vec<(u32, u32)>,
    /// A bit for each of eight times as many places: most keys asked for are not there, and this says so from less
    /// memory.
    met: Vec<u64>,
    used: usize,
}

fn half(key: u64) -> u32 {
    (key.wrapping_mul(0x9E37_79B9_7F4A_7C15) >> 32) as u32 | 1
}

impl Table {
    pub fn new() -> Self {
        Table { places: vec![(0, 0); 1 << 10], met: vec![0; 1 << 7], used: 0 }
    }

    #[inline(always)]
    fn place(&self, key: u32) -> usize {
        let mask = self.places.len() - 1;
        let mut place = (key.wrapping_mul(0x9E37_79B1) >> 7) as usize & mask;
        while self.places[place].0 != key && self.places[place].0 != 0 { place = (place + 1) & mask; }
        place
    }

    fn bit(&self, key: u32) -> (usize, u64) {
        let bit = key.wrapping_mul(0x9E37_79B1) >> 4;
        (bit as usize / 64 & (self.met.len() - 1), 1 << (bit % 64))
    }

    #[inline(never)]
    pub fn get(&self, key: u64) -> u32 {
        let key = half(key);
        let (word, bit) = self.bit(key);
        if self.met[word] & bit == 0 { return 0; }
        self.places[self.place(key)].1
    }

    fn put(&mut self, key: u32, number: u32) {
        let place = self.place(key);
        self.places[place] = (key, number);
        let (word, bit) = self.bit(key);
        self.met[word] |= bit;
    }

    #[inline(never)]
    pub fn entry(&mut self, key: u64) -> &mut u32 {
        let key = half(key);
        if self.used * 2 > self.places.len() {
            let larger = vec![(0, 0); self.places.len() * 2];
            self.met = vec![0; self.met.len() * 2];
            for (key, number) in std::mem::replace(&mut self.places, larger) {
                if key != 0 { self.put(key, number); }
            }
        }
        let place = self.place(key);
        if self.places[place].0 == 0 { self.put(key, 0); self.used += 1; }
        &mut self.places[place].1
    }
}

/// Numbers by station, those of each in ascending order.
pub struct ByStation {
    from: Vec<u32>,
    pub all: Vec<u64>,
}

impl ByStation {
    /// Of what `each` names, the same both times it is called: a station and a number.
    #[inline(never)]
    pub fn new(stations: usize, each: &dyn Fn(&mut dyn FnMut(u32, u64))) -> Self {
        let mut from = vec![0u32; stations + 1];
        each(&mut |station, _| from[station as usize + 1] += 1);
        for i in 1..from.len() { from[i] += from[i - 1]; }
        let mut all = vec![0; from[stations] as usize];
        let mut next = from.clone();
        each(&mut |station, number| {
            all[next[station as usize] as usize] = number;
            next[station as usize] += 1;
        });
        for station in 0..stations { all[from[station] as usize..from[station + 1] as usize].sort_unstable(); }
        ByStation { from, all }
    }

    pub fn of(&self, station: usize) -> &[u64] {
        &self.all[self.from[station] as usize..self.from[station + 1] as usize]
    }

    /// The station's numbers, and the place of the first one that is not below.
    #[inline(never)]
    pub fn from(&self, station: usize, number: u64) -> (&[u64], usize) {
        let all = self.of(station);
        (all, all.partition_point(|&other| other < number))
    }
}

impl Default for Table {
    fn default() -> Self {
        Table::new()
    }
}
