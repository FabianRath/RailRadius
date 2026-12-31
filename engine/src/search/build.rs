//! Building a [`Timetable`] in one go: the source's trips are read in order, three times (count, ride, twins), and
//! every array gets its final size at once, as WebAssembly's memory never shrinks. What concerns a trip's stops is held
//! in one number, a bit per stop.
//!
//! The work per trip and per station sits in functions of its own that are not inlined: the browser compiles a function
//! well only once it is called again and again, and a call that is running stays on the slow code.

use std::collections::HashMap;

use super::lists::{EventList, MAX_STOPS, MAX_TRIPS, OFF_CLOCK, Shadow, place};
use super::phases::Phases;
use super::timetable::{NOT_LEFT, Timetable};
use crate::days::{DAYS_PER_WORD, DayMoves, HORIZON_DAYS, Horizon, Mode, PAST_DAYS, ServiceDays, clock_phase, is_estimated};
use crate::time::{NO_LEG, SECONDS_PER_DAY, SECONDS_PER_MINUTE, clock_change_days, diff_minutes};

// Dates are kept this many days beyond those a journey can begin on, for its later rides
const LONGEST_DAY_SHIFT: u32 = 11;
// Dates of the four weeks and of the later rides of their journeys
const FOUR_WEEKS_DATES: u64 = (1 << ((PAST_DAYS + HORIZON_DAYS) as u32 + LONGEST_DAY_SHIFT)) - 1;
// A trip names its days in two bytes
const MAX_DAY_PATTERNS: usize = 1 << u16::BITS;
// A leg or dwell of a sequence no ride's seconds are known of yet
const UNKNOWN: u16 = u16::MAX;

/// What a timetable is built from: trips with their stops and times, handed out one trip at a time so that no array
/// of every event's times is needed beside the finished timetable.
pub trait Source {
    fn station_count(&self) -> usize;
    /// The trips in order, as cheap to go through as can be.
    fn trips(&self) -> impl Iterator<Item = SourceTrip>;
    /// How many stop sequences the trips name; two can be the same.
    fn sequence_count(&self) -> usize;
    /// Where a sequence's stops are among all sequences'.
    fn sequence(&self, sequence: usize) -> std::ops::Range<usize>;
    fn station_at(&self, sequence_stop: usize) -> u32;
    /// Fills in the trip's times.
    fn times(&self, trip: &SourceTrip, times: &mut Times);
    /// What passengers can do at the trip's stops, a bit per stop; those after its last don't matter.
    fn stops(&self, trip: &SourceTrip) -> StopBits;
    /// The least minutes a change at the station takes, 0 if none.
    fn change_minutes(&self, station: usize) -> u8;
    /// Those onto its departures with check-in ([`StopBits::check_in`]), 0 without any.
    fn check_in_minutes(&self, station: usize) -> u8;
    /// The stations of each city that a search can start from as a whole.
    fn cities(&self) -> impl Iterator<Item = Vec<u32>>;
    /// The days of each day pattern.
    fn day_patterns(&self) -> impl Iterator<Item = ServiceDays>;
    /// The trips by feed: the first one of each run of a feed's trips, and the epoch day its timetable ends on.
    fn feed_ends(&self) -> impl Iterator<Item = (u32, i32)>;
}

/// A trip as its source knows it.
#[derive(Clone, Copy)]
pub struct SourceTrip {
    pub index: usize,
    pub first_event: usize,
    pub stop_count: usize,
    pub sequence: usize,
    pub first_sequence_stop: usize,
    pub day_pattern: usize,
    pub quality: u8,
    // The source's own: where the times are
    pub profile: u32,
    pub base: i32,
    // Whether the trip surely has every time but that of the first arrival and the last departure
    pub whole: bool,
}

#[derive(Clone, Copy)]
pub struct StopBits {
    pub no_boarding: u128,
    pub no_alighting: u128,
    // Departures that run regularly
    pub regular: u128,
    // Departures that a change can only catch after their station's check-in
    pub check_in: u128,
}

/// A trip's arrival and departure seconds, [`NO_LEG`] where it has none.
pub struct Times {
    pub arrivals: [i32; MAX_STOPS],
    pub departures: [i32; MAX_STOPS],
    // A bit per stop with a departure
    pub leaves: u128,
    // It has every time but the first arrival and last departure, and none is before the one before it
    pub steady: bool,
}

impl Times {
    pub fn new() -> Times {
        Times { arrivals: [0; MAX_STOPS], departures: [0; MAX_STOPS], leaves: 0, steady: false }
    }

    /// Takes the times of a trip that has few enough.
    #[cfg(any(test, not(target_arch = "wasm32")))]
    pub fn set(&mut self, arrivals: &[i32], departures: &[i32]) {
        self.arrivals[..arrivals.len()].copy_from_slice(arrivals);
        self.departures[..departures.len()].copy_from_slice(departures);
        self.leaves = departures.iter().rev().fold(0, |leaves, &seconds| leaves << 1 | u128::from(seconds != NO_LEG));
        let legs = arrivals.iter().skip(1).zip(departures).all(|(&to, &from)| 0 <= from && from <= to);
        self.steady = legs && arrivals.iter().zip(departures).skip(1).rev().skip(1).all(|(from, to)| from <= to);
    }
}

/// What passengers and rides can do at a trip's stops, a bit per stop.
#[derive(Clone, Copy)]
struct Stops {
    leaves: u128,
    may_board: u128,
    // At all but the first
    may_alight: u128,
    // A ride can start there
    departs: u128,
    // A ride can get there and leave the trip there
    arrives: u128,
    // No ride can stay on the trip up to there
    starts_part: u128,
}

impl Stops {
    #[inline(always)]
    fn of(trip: &SourceTrip, bits: StopBits, leaves: u128) -> Stops {
        let all = first_bits(trip.stop_count);
        let (may_board, may_alight) = (all & !bits.no_boarding, all & !1 & !bits.no_alighting);
        let rideable = leaves & bits.regular;
        Stops {
            leaves,
            may_board,
            may_alight,
            departs: rideable & may_board,
            arrives: rideable << 1 & may_alight,
            starts_part: all & !(rideable << 1),
        }
    }

    /// Something happens at a stop that no ride does: a departure or arrival a twin may have, or a leg is missing.
    #[inline(always)]
    fn is_odd(&self, trip: &SourceTrip) -> bool {
        self.leaves & self.may_board & !self.departs | self.may_alight & !self.arrives | self.without_leg(trip) != 0
    }

    /// The stops no leg leads to, though not the first.
    #[inline(always)]
    fn without_leg(&self, trip: &SourceTrip) -> u128 {
        first_bits(trip.stop_count) & !1 & !(self.leaves << 1)
    }
}

fn first_bits(count: usize) -> u128 {
    (1 << count) - 1
}

/// The bits of a trip that has every leg.
fn all_legs(trip: &SourceTrip) -> u128 {
    first_bits(trip.stop_count) >> 1
}

/// The 128 bits from the index on, of the words by their place.
#[inline(always)]
pub fn window(index: usize, word: impl Fn(usize) -> u64) -> u128 {
    let word = |at: usize| u128::from(word(index / 64 + at));
    let low = word(0) | word(1) << 64;
    match index % 64 {
        0 => low,
        shift => low >> shift | word(2) << (128 - shift),
    }
}

/// The 128 bits from the index on of the words; 0 past their end.
#[inline(always)]
pub fn window_of(words: &[u64], index: usize) -> u128 {
    window(index, |at| words.get(at).copied().unwrap_or(0))
}

#[inline(always)]
fn bits_of(mut bits: u128) -> impl Iterator<Item = usize> {
    std::iter::from_fn(move || {
        let bit = (bits != 0).then(|| bits.trailing_zeros() as usize);
        bits &= bits.wrapping_sub(1);
        bit
    })
}

/// What is known of a stop sequence of the source.
#[derive(Clone, Copy, Default)]
struct Sequence {
    // Where the rides of its first variant can be left
    arrives: u128,
    // Trips that ride it whole, with nothing left out
    whole_trips: u32,
    // Where its first variant starts in the timetable, plus one
    first: u32,
    returns: bool,
}

struct Builder<'a, S: Source> {
    source: &'a S,
    mode: Mode,
    table: Timetable,
    sequences: Vec<Sequence>,
    // The other variants of the sequences, by where their rides can be left
    variants: HashMap<(u32, u128), u32>,
    times: Times,
    // Per trip its day pattern in the table: its own, or for a train that passes midnight one with days before today
    trip_patterns: Vec<u16>,
}

/// The timetable of the trips the mode rides and that run in the horizon. Fails if one has more stops or a later time
/// than the lists can hold, or if there are too many.
pub fn build(source: &impl Source, today: i32, mode: Mode, horizon: Horizon) -> Result<Timetable, String> {
    let mut table = Timetable::empty(source.station_count(), horizon);
    table.today = today;
    table.change_minutes = (0..source.station_count()).map(|station| source.change_minutes(station)).collect();
    table.check_in_minutes = (0..source.station_count()).map(|station| source.check_in_minutes(station)).collect();
    table.cities = source.cities().collect();
    table.day_moves = DayMoves::new(horizon, today);
    let last_date = today + (horizon.days_ahead() + LONGEST_DAY_SHIFT) as i32;
    table.clock_changes = clock_change_days(today - PAST_DAYS..last_date).map(|day| day - today).collect();
    table.feed_ends = source.feed_ends().map(|(first_trip, day)| (first_trip, day.saturating_sub(today))).collect();
    if table.feed_ends.iter().all(|&(_, days)| days >= HORIZON_DAYS + LONGEST_DAY_SHIFT as i32) {
        table.feed_ends.clear();
    }
    table.date_words = (last_date - today + PAST_DAYS).unsigned_abs().div_ceil(DAYS_PER_WORD) as usize;
    let mut times = Times::new();
    let trip_patterns = add_patterns(&mut table, source, today, &mut times);
    if table.pattern_days.len() > MAX_DAY_PATTERNS {
        return Err(format!("The timetable has more than the {MAX_DAY_PATTERNS} day patterns the search takes"));
    }
    let mut builder = Builder {
        source,
        mode,
        table,
        sequences: vec![Sequence::default(); source.sequence_count()],
        variants: HashMap::new(),
        times,
        trip_patterns,
    };
    builder.build().ok_or("The timetable has more or longer trips than the search takes")?;
    let mut table = builder.table;
    if horizon == Horizon::WholeTimetable {
        table.phases = Phases::of(&table);
    }
    Ok(table)
}

/// Adds the source's day patterns, with the days from today on, and after them those with the days before today from
/// which a train is still caught after as many midnights. Answers each trip's.
fn add_patterns(table: &mut Timetable, source: &impl Source, today: i32, times: &mut Times) -> Vec<u16> {
    let patterns: Vec<ServiceDays> = source.day_patterns().collect();
    let horizon = table.horizon;
    let mut add = |days: &ServiceDays, past_days: i32| {
        table.pattern_first_days.push(horizon.mask(days, today, 0));
        table.pattern_days.push(horizon.mask(days, today, past_days));
        table.pattern_dates.push(days.recent_dates(today, past_days));
        let word = |word| days.dates_from(today - PAST_DAYS + word as i32 * DAYS_PER_WORD as i32);
        table.pattern_dates.extend((1..table.date_words).map(word));
    };
    patterns.iter().for_each(|days| add(days, 0));
    let ran_since = |pattern: usize, past_days: i32| {
        patterns[pattern].recent_dates(today, past_days) != patterns[pattern].recent_dates(today, 0)
    };
    let has_past: Vec<bool> = (0..patterns.len()).map(|pattern| ran_since(pattern, PAST_DAYS)).collect();
    let mut count = patterns.len();
    let mut late = HashMap::new();
    source.trips().map(|trip| {
        let pattern = trip.day_pattern;
        if !has_past[pattern] || trip.stop_count >= MAX_STOPS {
            return pattern as u16;
        }
        source.times(&trip, times);
        let last_departure = bits_of(times.leaves).map(|stop| times.departures[stop]).max();
        let midnights = last_departure.map_or(0, |seconds| (seconds / SECONDS_PER_DAY).min(PAST_DAYS));
        *late.entry((pattern, midnights)).or_insert_with(|| {
            // Without room for another pattern the train is caught from today's service day on only
            if !ran_since(pattern, midnights) || count >= MAX_DAY_PATTERNS {
                return pattern as u16;
            }
            add(&patterns[pattern], midnights);
            count += 1;
            (count - 1) as u16
        })
    }).collect()
}

impl<S: Source> Builder<'_, S> {
    /// The trip's day pattern in the table.
    fn pattern(&self, trip: &SourceTrip) -> usize {
        usize::from(self.trip_patterns[trip.index])
    }

    fn build(&mut self) -> Option<()> {
        let parts = self.count()?;
        if parts >= MAX_TRIPS {
            return None;
        }
        let (mut next_departure, mut next_arrival) = (self.table.departures.allocate(), self.table.arrivals.allocate());
        // None are left once every trip's days are past
        let last_sequence = self.source.sequence_count().checked_sub(1);
        self.table.reserve(parts, last_sequence.map_or(0, |last| self.source.sequence(last).end));
        let mut odd_trips = Vec::new();
        for trip in self.source.trips() {
            if self.is_ridden(&trip) && self.add_ridden(&trip, &mut next_departure, &mut next_arrival)? {
                odd_trips.push(trip.index as u32);
            }
        }
        self.table.ridden_trips = self.table.trip_id.len();
        drop((next_departure, next_arrival));
        self.table.departures.sort();
        self.table.arrivals.sort();
        self.add_twins(&odd_trips)?;
        self.table.sequence_start.push(self.table.sequence_station.len() as u32);
        self.table.add_up_minutes()?;
        self.table.gaps.sort_unstable();
        self.table.shrink();
        (self.table.trip_id.len() <= MAX_TRIPS).then_some(())
    }

    fn is_ridden(&self, trip: &SourceTrip) -> bool {
        self.table.pattern_days[self.pattern(trip)] != 0 && self.mode.rides(trip.quality) && trip.stop_count > 0
    }

    /// Whether the trip runs on a day one of the search's journeys may.
    fn runs_with_journeys(&self, trip: &SourceTrip) -> bool {
        let dates = self.table.pattern_words(self.pattern(trip));
        match self.table.horizon {
            Horizon::FourWeeks => dates[0] & FOUR_WEEKS_DATES != 0,
            Horizon::WholeTimetable => dates.iter().any(|&word| word != 0),
        }
    }

    /// Counts the stations' departures and arrivals; answers how many parts the ridden trips have.
    fn count(&mut self) -> Option<usize> {
        let mut parts = 0;
        for trip in self.source.trips() {
            if self.is_ridden(&trip) {
                parts += self.count_trip(&trip)?;
            }
        }
        // Each sequence's whole trips at once
        let (departures, arrivals) = (&mut self.table.departures.start, &mut self.table.arrivals.start);
        for (index, sequence) in self.sequences.iter().enumerate().filter(|(_, sequence)| sequence.whole_trips > 0) {
            let stops = self.source.sequence(index);
            for stop in stops.clone() {
                let station = self.source.station_at(stop) as usize;
                departures[station + 1] += if stop + 1 < stops.end { sequence.whole_trips } else { 0 };
                arrivals[station + 1] += if stop > stops.start { sequence.whole_trips } else { 0 };
            }
        }
        Some(parts)
    }

    #[inline(never)]
    fn count_trip(&mut self, trip: &SourceTrip) -> Option<usize> {
        // The search packs stops into so many bits
        if trip.stop_count >= MAX_STOPS {
            return None;
        }
        let leaves = if trip.whole {
            all_legs(trip)
        } else {
            self.source.times(trip, &mut self.times);
            self.times.leaves
        };
        let stops = Stops::of(trip, self.source.stops(trip), leaves);
        if stops.departs == all_legs(trip) && stops.arrives == all_legs(trip) << 1 {
            self.sequences[trip.sequence].whole_trips += 1;
            return Some(1);
        }
        for stop in bits_of(stops.departs) {
            self.table.departures.start[self.source.station_at(trip.first_sequence_stop + stop) as usize + 1] += 1;
        }
        for stop in bits_of(stops.arrives) {
            self.table.arrivals.start[self.source.station_at(trip.first_sequence_stop + stop) as usize + 1] += 1;
        }
        Some(stops.starts_part.count_ones() as usize)
    }

    /// Adds a ridden trip and puts its events in their stations' places; answers whether some are not ridden.
    #[inline(never)]
    fn add_ridden(&mut self, trip: &SourceTrip, next_departure: &mut [u32], next_arrival: &mut [u32]) -> Option<bool> {
        let source = self.source;
        source.times(trip, &mut self.times);
        let bits = self.source.stops(trip);
        let stops = Stops::of(trip, bits, self.times.leaves);
        let first_part = self.table.trip_id.len();
        self.add_trip(trip, &stops, true);
        self.add_check_in(&stops, first_part, bits.check_in);
        let odd = stops.is_odd(trip);
        if !self.times.steady || stops.starts_part != 1 {
            self.put_parts(trip, &stops, first_part, next_departure, next_arrival)?;
            return Some(odd);
        }
        let first = place(first_part, 0);
        let table = &mut self.table;
        let first_stop = table.trip_stations[first_part] as usize;
        for stop in 0..trip.stop_count {
            if stop > 0 {
                let (arrival, departures) = (self.times.arrivals[stop], &self.times.departures);
                let dwell = if stop + 1 < trip.stop_count { Some(departures[stop] - arrival) } else { None };
                table.shorten(first_stop + stop, arrival - departures[stop - 1], dwell);
            }
            let station = source.station_at(trip.first_sequence_stop + stop) as usize;
            if stops.departs >> stop & 1 != 0 {
                table.departures.put(next_departure, station, first + stop as u32, self.times.departures[stop], 0)?;
            }
            if stops.arrives >> stop & 1 != 0 {
                table.arrivals.put(next_arrival, station, first + stop as u32, self.times.arrivals[stop], 0)?;
            }
        }
        Some(odd)
    }

    /// Lists the trip's ridden departures with check-in by the places of its parts, in their order.
    fn add_check_in(&mut self, stops: &Stops, first_part: usize, check_in: u128) {
        for stop in bits_of(stops.departs & check_in) {
            let started = stops.starts_part & first_bits(stop + 1);
            let part = first_part + started.count_ones() as usize - 1;
            self.table.check_in_places.push(place(part, stop - started.ilog2() as usize));
        }
    }

    /// Puts the events of a trip in their stations' places that is ridden in parts, misses times or runs against the
    /// clock.
    fn put_parts(&mut self, trip: &SourceTrip, stops: &Stops, first_part: usize, next_departure: &mut [u32],
                 next_arrival: &mut [u32]) -> Option<()> {
        let table = &mut self.table;
        let first_stop = table.trip_stations[first_part] as usize;
        let (arrivals, departures) = (&self.times.arrivals, &self.times.departures);
        // Running minutes less clock minutes, as the legs and dwells add up
        let mut off = 0;
        let (mut part, mut part_stop) = (first_part, 0);
        for stop in 0..trip.stop_count {
            let starts_part = |stop: usize| stops.starts_part >> stop & 1 != 0;
            if stop > 0 && starts_part(stop) {
                (part, part_stop) = (part + 1, stop);
            } else if stop > 0 {
                let seconds = |from: i32, to: i32| diff_minutes(from, to).max(0) * SECONDS_PER_MINUTE;
                let goes_on = stop + 1 < trip.stop_count && !starts_part(stop + 1);
                let dwell = goes_on.then(|| seconds(arrivals[stop], departures[stop]));
                table.shorten(first_stop + stop, seconds(departures[stop - 1], arrivals[stop]), dwell);
            }
            let place = place(part, stop - part_stop);
            let station = self.source.station_at(trip.first_sequence_stop + stop) as usize;
            let (arrival, departure) = (arrivals[stop], departures[stop]);
            if stop > 0 && departures[stop - 1] != NO_LEG {
                off += minutes_off_clock(departures[stop - 1], arrival);
            }
            let off_arrival = off;
            if stop > 0 && arrival != NO_LEG && departure != NO_LEG {
                off += minutes_off_clock(arrival, departure);
            }
            if off_arrival != 0 || off != 0 {
                table.off_clock.push((place, i16::try_from(off_arrival).ok()?, i16::try_from(off).ok()?));
            }
            let flag = |off: i32| if off != 0 { OFF_CLOCK } else { 0 };
            if stops.departs >> stop & 1 != 0 {
                table.departures.put(next_departure, station, place, departure, flag(off))?;
            }
            if stops.arrives >> stop & 1 != 0 {
                table.arrivals.put(next_arrival, station, place, arrival, flag(off_arrival))?;
            }
        }
        Some(())
    }

    /// Finds the events that are no ridden ones but may give a ride at the same times their days, and adds the trips
    /// of such departures that are not ridden.
    fn add_twins(&mut self, odd_trips: &[u32]) -> Option<()> {
        let mut next_ridden = 0;
        let mut odd = odd_trips.iter().peekable();
        let (mut departures, mut arrivals) = (Vec::with_capacity(SHADOWS), Vec::with_capacity(SHADOWS));
        for trip in self.source.trips() {
            if odd.next_if_eq(&&(trip.index as u32)).is_some() {
                let ids = &self.table.trip_id[next_ridden..self.table.ridden_trips];
                next_ridden += ids.partition_point(|&id| (id as usize) < trip.index);
                self.add_shadows(&trip, Some(next_ridden), &mut departures, &mut arrivals)?;
            } else if trip.stop_count > 0 && self.mode.rides(trip.quality) && self.runs_with_journeys(&trip)
                && !self.is_ridden(&trip)
            {
                self.add_shadows(&trip, None, &mut departures, &mut arrivals)?;
            }
        }
        let stations = self.source.station_count();
        self.table.shadow_departures = EventList::of(stations, departures)?;
        self.table.shadow_arrivals = EventList::of(stations, arrivals)?;
        Some(())
    }

    /// Lists the trip's departures and arrivals that are not ridden at the time of one that is, given its first part if
    /// it has any; a trip without is added if it has such a departure.
    #[inline(never)]
    fn add_shadows(&mut self, trip: &SourceTrip, first_part: Option<usize>, departures: &mut Vec<Shadow>,
                   arrivals: &mut Vec<Shadow>) -> Option<()> {
        // Those that are not ridden were not looked at yet
        if trip.stop_count >= MAX_STOPS {
            return None;
        }
        let source = self.source;
        source.times(trip, &mut self.times);
        let stops = Stops::of(trip, self.source.stops(trip), self.times.leaves);
        let is_ridden = first_part.is_some();
        let first_part = first_part.unwrap_or(self.table.trip_id.len());
        let place_of = |stop: usize| {
            let started = if is_ridden { stops.starts_part & first_bits(stop + 1) } else { 1 };
            place(first_part + started.count_ones() as usize - 1, stop - started.ilog2() as usize)
        };
        let known = departures.len();
        let not_ridden = if is_ridden { !stops.departs } else { !0 };
        for stop in bits_of(stops.leaves & stops.may_board & not_ridden) {
            let (station, seconds) = (source.station_at(trip.first_sequence_stop + stop), self.times.departures[stop]);
            if self.table.departures.shadow(station as usize, seconds) {
                departures.push(Shadow { station, seconds, place: place_of(stop) });
            }
        }
        if !is_ridden {
            if departures.len() == known {
                return Some(());
            }
            self.add_trip(trip, &stops, false);
        }
        self.table.gaps.extend(bits_of(stops.without_leg(trip)).map(place_of));
        let not_ridden = if is_ridden { !stops.arrives } else { !0 };
        for stop in bits_of(stops.may_alight & stops.leaves << 1 & not_ridden) {
            let (station, seconds) = (source.station_at(trip.first_sequence_stop + stop), self.times.arrivals[stop]);
            if self.table.arrivals.shadow(station as usize, seconds) {
                arrivals.push(Shadow { station, seconds, place: place_of(stop) });
            }
        }
        Some(())
    }

    /// Adds a trip's columns, a row per part of a ridden trip.
    fn add_trip(&mut self, trip: &SourceTrip, stops: &Stops, ridden: bool) {
        let (first, returns) = self.sequence_of(trip, stops.arrives);
        let pattern = self.trip_patterns[trip.index];
        let table = &mut self.table;
        let estimated = is_estimated(trip.quality);
        let mut starts = bits_of(if ridden { stops.starts_part } else { 1 }).peekable();
        while let Some(stop) = starts.next() {
            let next = starts.peek().copied();
            let end = next.unwrap_or(trip.stop_count);
            let index = table.trip_id.len();
            if index % 64 == 0 {
                for bits in [&mut table.ends_early, &mut table.returning, &mut table.estimated] {
                    bits.push(0);
                }
            }
            table.ends_early[index / 64] |= u64::from(next.is_some()) << (index % 64);
            table.returning[index / 64] |= u64::from(returns) << (index % 64);
            table.estimated[index / 64] |= u64::from(estimated) << (index % 64);
            table.stop_count.push((end - stop) as u8);
            table.trip_id.push(trip.index as u32);
            table.trip_event.push((trip.first_event + stop) as u32);
            table.trip_pattern.push(pattern);
            table.trip_phase.push(clock_phase(trip.quality));
            table.trip_stations.push(first + stop as u32);
        }
    }

    /// Where the trip's stations start in the timetable, added if they are new with rides that can be left there, and
    /// whether it calls at one twice.
    fn sequence_of(&mut self, trip: &SourceTrip, arrives: u128) -> (u32, bool) {
        let known = &self.sequences[trip.sequence];
        if known.first != 0 {
            if known.arrives == arrives {
                return (known.first - 1, known.returns);
            }
            if let Some(&first) = self.variants.get(&(trip.sequence as u32, arrives)) {
                return (first, known.returns);
            }
        }
        let table = &mut self.table;
        let first = table.sequence_station.len();
        table.sequence_start.push(first as u32);
        table.sequence_station.extend((0..trip.stop_count).map(|stop| {
            let not_left = if arrives >> stop & 1 != 0 { 0 } else { NOT_LEFT };
            self.source.station_at(trip.first_sequence_stop + stop) | not_left
        }));
        table.sequence_minutes.resize(table.sequence_station.len(), (UNKNOWN, UNKNOWN));
        let sequence = &mut self.sequences[trip.sequence];
        if sequence.first == 0 {
            let stations = &table.sequence_station[first..];
            sequence.returns = stations.iter().enumerate()
                .any(|(stop, station)| stations[..stop].iter().any(|other| (other ^ station) & !NOT_LEFT == 0));
            (sequence.first, sequence.arrives) = (first as u32 + 1, arrives);
        } else {
            self.variants.insert((trip.sequence as u32, arrives), first as u32);
        }
        (first as u32, sequence.returns)
    }
}

// The shadows are not known before they are found; this many fit into the room the counts leave
const SHADOWS: usize = 1 << 17;

impl Timetable {
    /// Makes room for the ridden trips and some twins.
    fn reserve(&mut self, ridden: usize, sequence_stops: usize) {
        let trips = ridden + ridden / 16;
        self.stop_count.reserve_exact(trips);
        self.trip_pattern.reserve_exact(trips);
        self.trip_phase.reserve_exact(trips);
        for column in [&mut self.trip_id, &mut self.trip_event, &mut self.trip_stations] {
            column.reserve_exact(trips);
        }
        for bits in [&mut self.ends_early, &mut self.returning, &mut self.estimated] {
            bits.reserve_exact(trips / 64 + 1);
        }
        self.sequence_station.reserve_exact(sequence_stops + sequence_stops / 8);
        self.sequence_minutes.reserve_exact(sequence_stops + sequence_stops / 8);
    }

    fn shrink(&mut self) {
        self.stop_count.shrink_to_fit();
        self.trip_pattern.shrink_to_fit();
        self.trip_phase.shrink_to_fit();
        self.sequence_minutes.shrink_to_fit();
        for column in [&mut self.trip_id, &mut self.trip_event, &mut self.trip_stations, &mut self.sequence_station,
                       &mut self.sequence_start, &mut self.gaps] {
            column.shrink_to_fit();
        }
    }

    /// Lowers the seconds of the leg to the sequence stop to a trip's, and those of the dwell if a ride goes on there.
    #[inline(always)]
    fn shorten(&mut self, sequence_stop: usize, leg: i32, dwell: Option<i32>) {
        // Too long ones count as the longest known
        let known = |seconds: i32| seconds.min(i32::from(UNKNOWN - 1)) as u16;
        let shortest = &mut self.sequence_minutes[sequence_stop];
        shortest.0 = shortest.0.min(known(leg));
        if let Some(dwell) = dwell {
            shortest.1 = shortest.1.min(known(dwell));
        }
    }

    /// Makes the shortest legs and dwells of each sequence minutes since its first stop; None if they are too many.
    /// Whole minutes of the seconds are never more than the clock shows.
    fn add_up_minutes(&mut self) -> Option<()> {
        let known = |seconds: u16| if seconds == UNKNOWN { 0 } else { u32::from(seconds) / SECONDS_PER_MINUTE as u32 };
        for sequence in self.sequence_start.windows(2) {
            let mut minutes = 0;
            for (arrival, departure) in &mut self.sequence_minutes[sequence[0] as usize..sequence[1] as usize] {
                minutes += known(*arrival);
                *arrival = u16::try_from(minutes).ok()?;
                minutes += known(*departure);
                *departure = u16::try_from(minutes).ok()?;
            }
        }
        Some(())
    }
}

/// What a leg or dwell adds to the journey's minutes less what the clock shows.
fn minutes_off_clock(from_seconds: i32, to_seconds: i32) -> i32 {
    let clock = to_seconds.div_euclid(SECONDS_PER_MINUTE) - from_seconds.div_euclid(SECONDS_PER_MINUTE);
    diff_minutes(from_seconds, to_seconds).max(0) - clock
}
