//! The trips' time profiles: each time told against the usual one.

use super::hash::FastMap;
use super::raw;
use super::trips::{DWELL, FIRST_TIMES, NEW_DWELL, NEW_RUN, RUN};
use super::zigzag;
use crate::blocks::VarInts;
use crate::data_file::{self, time_difference};
use crate::time::SECONDS_PER_MINUTE;

// A time of a profile where the trip has none (Java's `NO_TIME`)
pub(super) const NONE: i32 = i32::MIN;

/// The run and the dwell of the last new profile that rode from a station to the next.
#[derive(Default)]
pub(super) struct Legs(FastMap<(u32, u32), (i32, i32)>);

impl Legs {
    /// What each time of a new profile is likely to be, and the block its difference to that goes to: as in the
    /// sequence's last profile, or else as the last one that rode the leg.
    pub(super) fn usual(&self, stations: &[u32], last: Option<&[i32]>) -> impl Iterator<Item = (i32, usize)> {
        let last = last.filter(|last| last.len() == 2 * stations.len());
        (0..2 * stations.len()).map(move |time| {
            let (stop, departure) = (time / 2, time % 2 == 1);
            if stop == 0 {
                return (if departure { 0 } else { NONE }, FIRST_TIMES);
            }
            if departure && stop + 1 == stations.len() {
                return (NONE, FIRST_TIMES);
            }
            let known = last.map(|last| last[time]).or_else(|| {
                let leg = self.0.get(&(stations[stop - 1], stations[stop]))?;
                Some(if departure { leg.1 } else { leg.0 })
            });
            match known {
                Some(usual) => (usual, if departure { DWELL } else { RUN }),
                None => (NONE, if departure { NEW_DWELL } else { NEW_RUN }),
            }
        })
    }

    pub(super) fn learn(&mut self, stations: &[u32], times: &[i32]) {
        for stop in 1..stations.len() {
            let leg = self.0.entry((stations[stop - 1], stations[stop])).or_default();
            leg.0 = times[2 * stop];
            if stop + 1 < stations.len() {
                leg.1 = times[2 * stop + 1];
            }
        }
    }
}

/// A time as told against the usual one: 0 if it is that, 1 if there is none, else its difference plus 2.
pub(super) fn residual(time: i32, usual: i32) -> u64 {
    if time == usual {
        0
    } else if time == NONE {
        1
    } else {
        time_code(time.wrapping_sub(if usual == NONE { 0 } else { usual })) + 2
    }
}

pub(super) fn time_of(residual: u64, usual: i32) -> i32 {
    match residual {
        0 => usual,
        1 => NONE,
        code => time_difference((code - 2) as u32).wrapping_add(if usual == NONE { 0 } else { usual }),
    }
}

/// Java's `BrowserTripTimes.code`: whole minutes as an even number, seconds as an odd one.
pub(super) fn time_code(seconds: i32) -> u64 {
    if seconds % SECONDS_PER_MINUTE == 0 {
        zigzag(seconds / SECONDS_PER_MINUTE) << 1
    } else {
        zigzag(seconds) << 1 | 1
    }
}

/// The distinct time profiles of the file being packed, and each trip's.
pub(crate) struct Profiles {
    pub(crate) times: Vec<Vec<i32>>,
    pub(crate) of_trip: Vec<u32>,
}

/// The time profiles as they are unpacked, their times one after the other.
pub(crate) struct Times {
    pub(crate) values: Vec<i32>,
    // Where each profile's times begin, and one more
    starts: Vec<usize>,
}

impl Times {
    pub(crate) fn new() -> Times {
        Times { values: Vec::new(), starts: vec![0] }
    }

    pub(super) fn count(&self) -> usize {
        self.starts.len() - 1
    }

    pub(super) fn get(&self, profile: u32) -> &[i32] {
        &self.values[self.starts[profile as usize]..self.starts[profile as usize + 1]]
    }

    /// Ends the profile whose times were added, and answers its number.
    pub(crate) fn close(&mut self) -> Result<u32, String> {
        let number = u32::try_from(self.count()).map_err(|_| "Too many time profiles")?;
        self.starts.push(self.values.len());
        Ok(number)
    }
}

pub(crate) fn read_profiles(sequence_start: &[u32], blocks: &[&[u8]]) -> Result<Profiles, String> {
    let differences = blocks[raw::DIFFERENCES];
    let read = data_file::profiles(sequence_start, blocks[raw::TRIP_SEQUENCE], blocks[raw::PROFILE_CODES],
                                   differences)?;
    // A profile's numbers end where the next one's begin
    let starts: Vec<usize> = read.starts.iter().map(|&start| (start >> 1) as usize).chain([differences.len()]).collect();
    let times = starts.windows(2).map(|bounds| {
        let mut codes = VarInts::new(&differences[bounds[0]..bounds[1]]);
        std::iter::from_fn(|| codes.has_next().then(|| codes.next()))
            .map(|code| code.map(|code| if code == 0 { NONE } else { time_difference((code - 1) as u32) }))
            .collect::<Result<Vec<_>, _>>()
    }).collect::<Result<_, _>>()?;
    Ok(Profiles { times, of_trip: read.trip_profile })
}
