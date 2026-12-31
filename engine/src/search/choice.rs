//! Which of the rides that arrive at a station its path arrives with: among those at most half an hour slower than the
//! fastest, the fastest that runs on at least half as many days as the one that runs most often (B26), and of equally
//! fast ones the first boarded.
//!
//! A ride's own days are only those no earlier round had. The dates its journey really runs on, with those of trains at
//! the same times, are worked out here, and only where they can change the choice.

use super::boarding::Round;
use super::common::NO_RIDE;
use super::frequency::Departures;
use super::lists::{stop_of, trip_of};
use super::rides::Ride;
use super::timetable::{KnownRides, Timetable};
use super::window::Arrival;
use crate::days::{DAYS_PER_WORD, Horizon};
#[cfg(doc)]
use crate::days::DayMoves;
use crate::time::days_to_departure;

/// A journey this much slower than the fastest can still be shown for a station, if it runs more often.
pub const MAX_SLOWER_MINUTES: i32 = 30;
/// A journey running on fewer than this share of the most frequent one's days doesn't hide it.
pub const MIN_DAY_SHARE_DIVISOR: u32 = 2;

const UNKNOWN: u16 = u16::MAX;
// As many as a large round has rides that candidates arrive with, and fewer for a small timetable: a power of two
const MOST_KNOWN_DATES: usize = 1 << 16;
const KNOWN_DATES_PER_TRIP: usize = 4;

/// One thread's room for choosing.
#[derive(Default)]
pub struct Chooser {
    // Where the last round's trips arrive at the station, and the least minutes each can take there
    pub places: Vec<(u32, u32)>,
    pub least_minutes: Vec<i32>,
    // Those of the ride that arrives fastest
    pub fastest_minutes: i32,
    candidates: Vec<(i32, Arrival)>,
    known_dates: Vec<KnownDates>,
    known_rides: KnownRides,
    // Per ride on how many dates it is boarded; UNKNOWN until worked out
    date_counts: Vec<u16>,
    // For `Chooser::frequency`, empty between stations
    pub departures: Departures,
}

/// A word of the dates on which a journey reaches a ride, and how many days after its first train that ride runs, below
/// 0 if it left on an earlier service day.
#[derive(Clone, Copy)]
struct KnownDates {
    ride: u32,
    word: u8,
    day_shift: i8,
    dates: u64,
}

const NO_DATES: KnownDates = KnownDates { ride: NO_RIDE, word: 0, day_shift: 0, dates: 0 };

impl Timetable {
    /// A word of the dates a journey can begin on.
    fn first_dates(&self, word: usize) -> u64 {
        match self.horizon.days_ahead().saturating_sub(word as u32 * DAYS_PER_WORD) {
            left @ 0..DAYS_PER_WORD => (1 << left) - 1,
            _ => u64::MAX,
        }
    }

    /// A word of the dates on which the clocks change between a train that runs `day_shift` days after the journey's
    /// first one and one that runs `waits_days` after that: no journey changes over that night ([`DayMoves`]).
    fn dates_over_clock_change(&self, word: usize, day_shift: i32, waits_days: i32) -> u64 {
        let earlier = day_shift + waits_days.min(0);
        let first_date = (word as u32 * DAYS_PER_WORD) as i32;
        self.clock_changes.iter()
            .flat_map(|day| (1..=waits_days.abs()).map(move |days| day - earlier - days - first_date))
            .filter(|date| (0..DAYS_PER_WORD as i32).contains(date))
            .fold(0, |dates, date| dates | 1 << date)
    }

    /// On how many dates at least a journey with these days runs: over the whole timetable, days in common are not yet
    /// a date in common.
    fn least_dates(&self, days: u64) -> u32 {
        if self.horizon == Horizon::FourWeeks { days.count_ones() } else { 0 }
    }
}

impl Chooser {
    pub fn start_search(&mut self) {
        self.known_dates.clear();
        self.date_counts.clear();
    }

    /// Fills the caches, for the first station of a search that needs them: most threads of a small round never do.
    fn fill_caches(&mut self, table: &Timetable) {
        let known_dates = (table.ridden_trips * KNOWN_DATES_PER_TRIP).next_power_of_two().min(MOST_KNOWN_DATES);
        self.known_dates.resize(known_dates, NO_DATES);
        self.known_rides.reset(table);
    }

    /// The ride of the last round that the station's path arrives with, and its journey's minutes; None if none arrives
    /// within the most minutes.
    pub fn choose_ride(&mut self, round: &Round, station: usize) -> Option<(i32, Arrival)> {
        let mut candidates = std::mem::take(&mut self.candidates);
        self.find_places(round, station);
        let chosen = self.choose(round, &mut candidates);
        self.candidates = candidates;
        chosen
    }

    /// The dates of the fastest settle most of it, and then the others need no look.
    fn choose(&mut self, round: &Round, candidates: &mut Vec<(i32, Arrival)>) -> Option<(i32, Arrival)> {
        let table = round.table;
        self.find_candidates(round, round.most_minutes, true, candidates);
        let place = |arrival: &Arrival| table.arrivals.place(arrival.position as usize);
        let order = |a: &(i32, Arrival), b: &(i32, Arrival)| {
            (a.0, a.1.ride).cmp(&(b.0, b.1.ride)).then_with(|| place(&a.1).cmp(&place(&b.1)))
        };
        let first = candidates.iter().min_by(|a, b| order(a, b)).copied()?;
        self.fastest_minutes = first.0;
        if table.least_dates(first.1.days) * MIN_DAY_SHARE_DIVISOR >= table.horizon.days_ahead() {
            return Some(first);
        }
        if self.known_dates.is_empty() {
            self.fill_caches(table);
        }
        self.date_counts.resize(round.rides.len(), UNKNOWN);
        let hidden_above = self.count_dates(round, &first.1, 0) * MIN_DAY_SHARE_DIVISOR;
        let most_minutes = (first.0 + MAX_SLOWER_MINUTES).min(round.most_minutes);
        if hidden_above >= table.horizon.days_ahead() || self.none_runs_on_more(round, most_minutes, hidden_above) {
            return Some(first);
        }
        self.find_candidates(round, most_minutes, false, candidates);
        let mut most = candidates.iter().map(|(_, other)| table.least_dates(other.days)).max()?
            .max(hidden_above / MIN_DAY_SHARE_DIVISOR);
        for (_, other) in candidates.iter() {
            most = most.max(self.dates_if_more(round, other, most));
        }
        let mut chosen = None;
        for candidate in candidates.iter() {
            let comes_first = chosen.as_ref().is_none_or(|chosen| order(candidate, chosen).is_lt());
            let enough = most.saturating_sub(1) / MIN_DAY_SHARE_DIVISOR;
            if comes_first && self.dates_if_more(round, &candidate.1, enough) * MIN_DAY_SHARE_DIVISOR >= most {
                chosen = Some(*candidate);
            }
        }
        chosen
    }

    /// On how many dates the journey runs; if the ride before its last one shows that they are not more than these, a
    /// number up to them instead.
    fn dates_if_more(&mut self, round: &Round, arrival: &Arrival, than: u32) -> u32 {
        let before = self.date_counts[arrival.ride as usize];
        if before != UNKNOWN && u32::from(before) <= than {
            return u32::from(before);
        }
        self.count_dates(round, arrival, than)
    }

    /// On how many dates the ride is boarded, which it keeps; if those are more than `more_than`, on how many dates the
    /// journey runs, which its last train can only lessen.
    fn count_dates(&mut self, round: &Round, arrival: &Arrival, more_than: u32) -> u32 {
        let table = round.table;
        let departure = round.rides[arrival.ride as usize].departure as usize;
        let words = 0..table.horizon.days_ahead().div_ceil(DAYS_PER_WORD) as usize;
        let before: u32 =
            words.clone().map(|word| self.dates_before(round, arrival.ride, word).dates.count_ones()).sum();
        self.date_counts[arrival.ride as usize] = before as u16;
        if before <= more_than {
            return before;
        }
        words.map(|word| {
            let KnownDates { dates, day_shift, .. } = self.dates_before(round, arrival.ride, word);
            let from_day = (word as u32 * DAYS_PER_WORD) as i32 + i32::from(day_shift);
            (dates & self.known_rides.dates(table, departure, arrival.position as usize, from_day)).count_ones()
        }).sum()
    }

    /// A word of the dates from today on on which the journey reaches the ride.
    fn dates_before(&mut self, round: &Round, ride: u32, word: usize) -> KnownDates {
        let table = round.table;
        let Ride { departure, previous, left_at, .. } = round.rides[ride as usize];
        if previous == NO_RIDE {
            return KnownDates { ride, word: word as u8, day_shift: 0, dates: table.first_dates(word) };
        }
        let slot = (ride as usize * table.date_words + word) & (self.known_dates.len() - 1);
        let known = self.known_dates[slot];
        if known.ride == ride && usize::from(known.word) == word {
            return known;
        }
        let before = self.dates_before(round, previous, word);
        let from_day = (word as u32 * DAYS_PER_WORD) as i32 + i32::from(before.day_shift);
        let boarded = round.rides[previous as usize].departure as usize;
        let waits_days = days_to_departure(table.arrivals.seconds(left_at as usize),
                                           table.departures.seconds(departure as usize));
        let known = KnownDates {
            ride,
            word: word as u8,
            day_shift: before.day_shift + waits_days as i8,
            dates: before.dates & self.known_rides.dates(table, boarded, left_at as usize, from_day)
                & !table.dates_over_clock_change(word, i32::from(before.day_shift), waits_days),
        };
        self.known_dates[slot] = known;
        known
    }

    /// Whether none of the rides that arrive with at most these minutes runs on more dates.
    fn none_runs_on_more(&mut self, round: &Round, most_minutes: i32, dates: u32) -> bool {
        let table = round.table;
        let places = std::mem::take(&mut self.places);
        let least_minutes = std::mem::take(&mut self.least_minutes);
        let mut in_time = places.iter().zip(&least_minutes).filter(|&(_, &least)| least <= most_minutes);
        let none = in_time.all(|(&(position, place), _)| {
            let earliest = table.arrival_minute(position as usize) - most_minutes;
            let rides = round.last.of(trip_of(place)).take_while(|ride| i32::from(ride.start) >= earliest);
            rides.filter(|ride| ride.calls_at(stop_of(place))).all(|ride| {
                let arrival = Arrival { ride: ride.number(), position, days: ride.days, seconds: 0 };
                table.least_dates(ride.days) <= dates && self.dates_if_more(round, &arrival, dates) <= dates
            })
        });
        (self.places, self.least_minutes) = (places, least_minutes);
        none
    }

    /// Lists where the last round's trips arrive at the station, with the least minutes each can take there, by its
    /// latest ride wherever that was boarded.
    fn find_places(&mut self, round: &Round, station: usize) {
        let (table, last) = (round.table, round.last);
        let range = table.arrivals.range(station);
        self.places.clear();
        self.places.resize(range.len(), (0, 0));
        // Without a branch: which of them have rides of the last round is hard to foresee
        let mut kept = 0;
        for (position, place) in range.clone().zip(table.arrivals.places(range)) {
            self.places[kept] = (position as u32, place);
            kept += usize::from(last.has(trip_of(place)));
        }
        self.places.truncate(kept);
        self.least_minutes.clear();
        self.least_minutes.extend(self.places.iter().map(|&(position, place)| {
            table.arrival_minute(position as usize) - i32::from(last.latest[trip_of(place)])
        }));
    }

    /// Makes the rides that arrive with at most these minutes the candidates, or the fastest of them only.
    fn find_candidates(&self, round: &Round, most_minutes: i32, only_fastest: bool,
                       candidates: &mut Vec<(i32, Arrival)>) {
        candidates.clear();
        let mut most = most_minutes;
        let mut add_place = |i: usize| {
            if self.least_minutes[i] > most {
                return;
            }
            let (position, place) = self.places[i];
            let arrives = round.table.arrival_minute(position as usize);
            for ride in round.last.of(trip_of(place)) {
                let minutes = arrives - i32::from(ride.start);
                if minutes > most {
                    break;
                }
                if !ride.calls_at(stop_of(place)) {
                    continue;
                }
                if only_fastest && minutes < most {
                    most = minutes;
                    candidates.clear();
                }
                candidates.push((minutes, Arrival { ride: ride.number(), position, days: ride.days, seconds: 0 }));
            }
        };
        // The least first shows which others need no look at their rides
        let least = (0..self.places.len()).min_by_key(|&i| self.least_minutes[i]).filter(|_| only_fastest);
        least.into_iter().for_each(&mut add_place);
        (0..self.places.len()).filter(|&i| Some(i) != least).for_each(&mut add_place);
    }
}
