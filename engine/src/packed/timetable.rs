//! The timetable as the models of the packed file see it: texts, stations, stop sequences and trips one by one instead
//! of the blocks of the browser timetable file, which [`Timetable::read`] takes it from. `order` numbers it for the
//! models and writes it back into blocks.

use std::ops::Range;

use crate::blocks::{BlockReader, FrontCoded, NewOrKnown, PackedStrings, VarInts};
use crate::data_file::{self, FORMAT_VERSION, time_difference};
use crate::quick::{self, raw};

/// A time of a profile where the trip has none.
pub const NO_TIME: i32 = i32::MIN;

/// The blocks the models take over byte for byte: they name stations and trips by the numbers the file gives them.
pub const COPIED: [usize; 6] =
    [raw::NOTICE, raw::CITY_IDS, raw::CITY_SIZES, raw::CITY_STATIONS, raw::FEED_TRIPS, raw::FEED_DAYS];

#[derive(Default, Clone, PartialEq, Eq, Hash)]
pub struct Days {
    pub first_word: i32,
    pub words: Vec<u64>,
    pub every_day: bool,
}

/// Trips and stations are numbered from 0.
#[derive(Default, Clone)]
pub struct Timetable {
    pub copied: [Vec<u8>; COPIED.len()],
    pub ids: Vec<Vec<u8>>,
    pub names: Vec<Vec<u8>>,
    pub countries: Vec<Vec<u8>>,
    /// Bits of an f32, on the grid of the quick file (`quick::places`).
    pub latitudes: Vec<u32>,
    pub longitudes: Vec<u32>,
    pub change_minutes: Vec<u8>,
    pub check_in_minutes: Vec<u8>,
    /// The stations of each distinct stop sequence.
    pub sequences: Vec<Vec<u32>>,
    /// The feed most of a sequence's stations belong to, numbered from 0.
    pub sequence_feed: Vec<u16>,
    pub trip_sequence: Vec<u32>,
    /// Per stop arrival then departure, each in seconds since the time before.
    pub profiles: Vec<Vec<i32>>,
    pub trip_profile: Vec<u32>,
    /// The trip's first departure, in seconds.
    pub trip_base: Vec<i32>,
    pub trip_days: Vec<u16>,
    pub days: Vec<Days>,
    pub trip_quality: Vec<u8>,
    /// A bit per event, without the zero words at the end.
    pub no_boarding: Vec<u64>,
    pub no_alighting: Vec<u64>,
    /// The events whose departure is rare, and those with check-in, ascending.
    pub rare: Vec<u32>,
    pub check_in: Vec<u32>,
    /// The times of trips whose profile has not the usual shape, for which the models' profile stands in: the trip,
    /// the place in its profile and the time there.
    pub unusual: Vec<(u32, u32, i32)>,
}

impl Timetable {
    /// The browser timetable file, its places moved to the grid.
    pub fn read(file: &[u8]) -> Result<Timetable, String> {
        data_file::read(file)?;
        let mut reader = BlockReader::new(file, FORMAT_VERSION)?;
        let mut blocks = [&[][..]; raw::COUNT];
        for (index, block) in blocks.iter_mut().enumerate() {
            *block = if raw::LONGS.contains(&index) { reader.longs()?.bytes() } else { reader.bytes()? };
        }
        reader.check_all_read()?;
        let mut c = Timetable { copied: COPIED.map(|index| blocks[index].to_vec()), ..Timetable::default() };
        c.read_stations(&blocks)?;
        c.read_trips(&blocks)?;
        c.days = quick::days::read(&blocks)?.iter().map(|pattern| Days {
            first_word: pattern.first_word,
            words: pattern.words.as_chunks().0.iter().map(|&word| u64::from_le_bytes(word)).collect(),
            every_day: pattern.every_day,
        }).collect();
        Ok(c)
    }

    fn read_stations(&mut self, blocks: &[&[u8]]) -> Result<(), String> {
        let count = VarInts::new(blocks[raw::ID_SHARED]).count();
        let mut ids = FrontCoded::of(blocks[raw::ID_SHARED], blocks[raw::ID_RESTS]);
        self.ids = (0..count).map(|_| ids.next().map(|id| id.as_bytes().to_vec())).collect::<Result<_, _>>()?;
        let texts = |block| -> Result<Vec<Vec<u8>>, String> {
            let mut texts = PackedStrings::of(block);
            (0..count).map(|_| texts.next().map(|text| text.as_bytes().to_vec())).collect()
        };
        (self.names, self.countries) = (texts(blocks[raw::NAMES])?, texts(blocks[raw::COUNTRIES])?);
        let places = |block: &[u8]| -> Vec<u32> {
            (0..count)
                .map(|station| f32::from_le_bytes(std::array::from_fn(|byte| block[byte * count + station])))
                .map(|degrees| quick::places::on_grid(degrees).to_bits())
                .collect()
        };
        (self.latitudes, self.longitudes) = (places(blocks[raw::LATITUDES]), places(blocks[raw::LONGITUDES]));
        self.change_minutes = blocks[raw::CHANGE_MINUTES].to_vec();
        self.check_in_minutes = blocks[raw::CHECK_IN_MINUTES].to_vec();
        Ok(())
    }

    fn read_trips(&mut self, blocks: &[&[u8]]) -> Result<(), String> {
        let mut counts = VarInts::new(blocks[raw::STOP_COUNTS]);
        let mut starts = vec![0u32];
        while counts.has_next() {
            starts.push(starts[starts.len() - 1] + counts.next()? as u32);
        }
        let stops = starts[starts.len() - 1] as usize;
        let stations = data_file::sequence_stations(blocks[raw::STATION_CODES], stops, self.ids.len())?;
        self.sequences = starts.windows(2).map(|w| stations[w[0] as usize..w[1] as usize].to_vec()).collect();
        // Told with the packed file's order (`order`)
        self.sequence_feed = vec![0; self.sequences.len()];
        let mut codes = NewOrKnown::new(blocks[raw::TRIP_SEQUENCE]);
        while codes.has_next() {
            self.trip_sequence.push(codes.next()?);
        }
        let profiles = quick::profiles::read_profiles(&starts, blocks)?;
        (self.profiles, self.trip_profile) = (profiles.times, profiles.of_trip);
        let mut bases = VarInts::new(blocks[raw::TRIP_BASE]);
        let mut base = 0i32;
        for _ in 0..self.trip_sequence.len() {
            base = base.wrapping_add(time_difference(bases.next()? as u32));
            self.trip_base.push(base);
        }
        self.trip_days = blocks[raw::TRIP_DAYS].as_chunks().0.iter().map(|&two| u16::from_le_bytes(two)).collect();
        self.trip_quality = blocks[raw::QUALITY].to_vec();
        let words = |block: &[u8]| {
            let mut words: Vec<u64> = block.as_chunks().0.iter().map(|&word| u64::from_le_bytes(word)).collect();
            without_end_zeros(&mut words);
            words
        };
        (self.no_boarding, self.no_alighting) = (words(blocks[raw::NO_BOARDING]), words(blocks[raw::NO_ALIGHTING]));
        (self.rare, self.check_in) = (ascending(blocks[raw::RARE])?, ascending(blocks[raw::CHECK_IN])?);
        Ok(())
    }

    pub fn event_count(&self) -> usize {
        self.trip_sequence.iter().map(|&sequence| self.sequences[sequence as usize].len()).sum()
    }

    /// Each trip's first event, and the end.
    pub fn event_starts(&self) -> Vec<usize> {
        let mut at = 0;
        let ends = self.trip_sequence.iter().map(|&sequence| {
            at += self.sequences[sequence as usize].len();
            at
        });
        std::iter::once(0).chain(ends).collect()
    }

    /// The models take a profile of a fixed shape: no first arrival, the first departure at the trip's base, no last
    /// departure and every other time. Gives the trips of other shapes a profile of that shape and notes what it stands
    /// in for.
    pub fn even_out_profiles(&mut self) -> Result<(), String> {
        let mut known = std::collections::HashMap::new();
        for trip in 0..self.trip_sequence.len() {
            let profile = &self.profiles[self.trip_profile[trip] as usize];
            if profile.len() < 4 {
                return Err("A trip with fewer than two stops".to_string());
            }
            if usual_shape(profile) {
                continue;
            }
            let mut even: Vec<i32> = profile.iter().map(|&time| if time == NO_TIME { 0 } else { time }).collect();
            self.trip_base[trip] += even[0] + even[1];
            (even[0], even[1], even[profile.len() - 1]) = (NO_TIME, 0, NO_TIME);
            for (place, (&time, &stand_in)) in profile.iter().zip(&even).enumerate() {
                if time != stand_in {
                    self.unusual.push((trip as u32, place as u32, time));
                }
            }
            self.trip_profile[trip] = *known.entry(even).or_insert_with_key(|even| {
                self.profiles.push(even.clone());
                self.profiles.len() as u32 - 1
            });
        }
        Ok(())
    }

    /// Puts back what [`even_out_profiles`](Self::even_out_profiles) stood in for.
    pub fn restore_profiles(&mut self) -> Result<(), String> {
        for of_trip in self.unusual.chunk_by(|a, b| a.0 == b.0) {
            let trip = of_trip[0].0 as usize;
            let profile = *self.trip_profile.get(trip).ok_or("Times of an unknown trip")?;
            let mut times = self.profiles[profile as usize].clone();
            for &(_, place, time) in of_trip {
                *times.get_mut(place as usize).ok_or("A time beyond its trip")? = time;
            }
            let start = times[..2].iter().filter(|&&time| time != NO_TIME).fold(0i32, |sum, &t| sum.wrapping_add(t));
            self.trip_base[trip] = self.trip_base[trip].wrapping_sub(start);
            self.trip_profile[trip] = self.profiles.len() as u32;
            self.profiles.push(times);
        }
        self.unusual.clear();
        Ok(())
    }

    /// The models know only listed days: "every day" becomes one day some months after all others. Answers whether it
    /// did.
    pub fn mark_every_day(&mut self) -> bool {
        let listed = self.days.iter().filter(|days| !days.every_day);
        let end = listed.map(|days| days.first_word + days.words.len() as i32).max().unwrap_or(0);
        let mut marked = false;
        for days in self.days.iter_mut().filter(|days| days.every_day) {
            *days = Days { first_word: end + 1, words: vec![1], every_day: false };
            marked = true;
        }
        marked
    }

    /// Undoes [`mark_every_day`](Self::mark_every_day) where it answered yes: the last pattern stands for every day.
    pub fn unmark_every_day(&mut self) {
        let end = |days: &Days| days.first_word + days.words.len() as i32;
        let Some(last) = self.days.iter().map(end).max() else { return };
        for days in self.days.iter_mut().filter(|days| end(days) == last) {
            *days = Days { every_day: true, ..Days::default() };
        }
    }

    /// What the times and days of these sequences are told by: the sequences, and where the stations are.
    pub fn with_sequences(&self, sequences: Range<usize>) -> Timetable {
        Timetable {
            sequences: self.sequences[sequences.clone()].to_vec(),
            sequence_feed: self.sequence_feed[sequences].to_vec(),
            latitudes: self.latitudes.clone(),
            longitudes: self.longitudes.clone(),
            ..Timetable::default()
        }
    }

    /// Adds the trips of the next sequences, told apart ([`with_sequences`](Self::with_sequences)); `before` is how
    /// many sequences came before these.
    pub fn append(&mut self, more: Timetable, before: usize) {
        let events = self.event_count();
        let count = more.event_count();
        let (profiles, patterns) = (self.profiles.len() as u32, self.days.len() as u16);
        self.profiles.extend(more.profiles);
        self.days.extend(more.days);
        self.trip_sequence.extend(more.trip_sequence.iter().map(|sequence| sequence + before as u32));
        self.trip_profile.extend(more.trip_profile.iter().map(|profile| profile + profiles));
        self.trip_days.extend(more.trip_days.iter().map(|pattern| pattern.wrapping_add(patterns)));
        self.trip_base.extend(more.trip_base);
        self.trip_quality.extend(more.trip_quality);
        self.rare.extend(more.rare.iter().map(|event| event + events as u32));
        self.check_in.extend(more.check_in.iter().map(|event| event + events as u32));
        for (all, words) in [(&mut self.no_boarding, more.no_boarding), (&mut self.no_alighting, more.no_alighting)] {
            all.resize((events + count).div_ceil(64) + 1, 0);
            for (i, word) in words.into_iter().enumerate() {
                all[events / 64 + i] |= word << (events % 64);
                all[events / 64 + i + 1] |= word >> 1 >> (63 - events % 64);
            }
            without_end_zeros(all);
        }
    }

    /// How many stations the sequences use, when numbered as they first use them.
    pub fn stations_in_sequences(&self) -> usize {
        self.sequences.iter().flatten().max().map_or(0, |&last| last as usize + 1)
    }
}

fn usual_shape(profile: &[i32]) -> bool {
    let last = profile.len() - 1;
    profile[1] == 0 && profile.iter().enumerate().all(|(i, &time)| (time == NO_TIME) == (i == 0 || i == last))
}

pub fn without_end_zeros(words: &mut Vec<u64>) {
    while words.last() == Some(&0) {
        words.pop();
    }
}

/// Events given each as the distance to the one before.
fn ascending(distances: &[u8]) -> Result<Vec<u32>, String> {
    let mut numbers = VarInts::new(distances);
    let mut event = 0u32;
    let mut events = Vec::new();
    while numbers.has_next() {
        event = event.wrapping_add(numbers.next()? as u32);
        events.push(event);
    }
    Ok(events)
}

/// A bit per event, set for those given.
pub fn bits(events: &[u32], count: usize) -> Vec<u64> {
    let mut words = vec![0u64; count.div_ceil(64)];
    for &event in events {
        words[event as usize / 64] |= 1 << (event % 64);
    }
    words
}
