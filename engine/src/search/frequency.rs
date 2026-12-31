//! How often a station can be reached the way its path shows (#421): over the four weeks, on how many days there is a
//! journey with as many changes that is little slower than the fastest ([`most_minutes`]), and how many
//! departures from the start those days have. Whoever leaves earlier only to wait longer for the same last train has
//! no other journey: of each train that arrives, a day counts the latest departure that gets to it, which is the one
//! the rounds keep.

use super::boarding::Round;
use super::choice::{Chooser, MAX_SLOWER_MINUTES};
use super::common::{NO_RIDE, bits_of, set};
use super::lists::{stop_of, trip_of};
use super::rides::Ride;
use super::timetable::Timetable;
use super::window::Arrival;
use crate::days::{HORIZON_DAYS, Horizon, PAST_DAYS};
use crate::time::days_to_departure;

/// Two feeds give one train times a minute or two apart: departures this close after one another count as one.
pub const SAME_DEPARTURE_MINUTES: usize = 2;
/// A timetable goes on after its feed ends, such as in another feed, if the days after have at least this part of the
/// departures a day.
pub const GOES_ON_DIVISOR: u32 = 2;

// A journey counts up to a quarter slower than the fastest: on long trips the half hour of a path that may be shown
// leaves out trains that a traveller would take
const SLOWER_DIVISOR: i32 = 4;

/// The most minutes of a journey that counts, given the fastest one's: at least any that a path may show.
pub fn most_minutes(fastest: i32) -> i32 {
    fastest + (fastest / SLOWER_DIVISOR).max(MAX_SLOWER_MINUTES)
}

/// Of the days from today on, on how many the journey can be made, and how many departures those have together. All 0
/// over the whole timetable, whose days a search compares by weekday only.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Frequency {
    pub days: u8,
    /// How many days that is out of: the four weeks', or fewer where a timetable the path needs ends before
    pub covered_days: u8,
    pub departures: u16,
}

/// The departures from the starts that get to a station. Two trains that leave two stations of a city in the same
/// minute are two; of one station they count as one (#423).
#[derive(Default)]
pub struct Departures {
    // Per minute of the first train's service day, start by start, the days on which one leaves there then
    days: Vec<u64>,
    // Bits: those with any
    leaves: Vec<u64>,
    // How many starts there are
    starts: usize,
}

impl Departures {
    fn add(&mut self, minute: usize, start: usize, days: u64) {
        let place = minute * self.starts + start;
        if place >= self.days.len() {
            self.leaves.resize(place / 64 + 1, 0);
            self.days.resize(self.leaves.len() * 64, 0);
        }
        self.days[place] |= days;
        set(&mut self.leaves, place);
    }

    /// The places in `days` with any.
    fn places(&self) -> impl Iterator<Item = usize> {
        self.leaves.iter().enumerate().flat_map(|(word, &bits)| bits_of(word, bits))
    }

    /// Counts what leaves on the first of the four weeks' days.
    fn count(&self, first_days: i32) -> Frequency {
        let among = ((1 << first_days) - 1) << PAST_DAYS;
        let (mut all_days, mut count) = (0, 0);
        for place in self.places() {
            let days = self.days[place] & among;
            let before = |minutes: usize| place.checked_sub(minutes * self.starts).map_or(0, |place| self.days[place]);
            let just_left = (1..=SAME_DEPARTURE_MINUTES).fold(0, |left, minutes| left | before(minutes));
            all_days |= days;
            count += (days & !just_left).count_ones();
        }
        Frequency {
            days: all_days.count_ones() as u8,
            covered_days: first_days as u8,
            departures: u16::try_from(count).unwrap_or(u16::MAX),
        }
    }

    /// Counts the departures; over the days their timetable covers only, if it ends within the four weeks and few leave
    /// after that. Forgets them.
    fn take_frequency(&mut self, covered_days: i32) -> Frequency {
        let mut frequency = self.count(HORIZON_DAYS);
        if (1..HORIZON_DAYS).contains(&covered_days) {
            let covered = self.count(covered_days);
            let after = u32::from(frequency.departures) - u32::from(covered.departures);
            let goes_on = after * GOES_ON_DIVISOR * covered_days as u32
                >= u32::from(covered.departures) * (HORIZON_DAYS - covered_days) as u32;
            if !goes_on {
                frequency = covered;
            }
        }
        for (word, bits) in self.leaves.iter_mut().enumerate() {
            bits_of(word, std::mem::take(bits)).for_each(|place| self.days[place] = 0);
        }
        frequency
    }
}

impl Timetable {
    /// On how many days from today on the timetable of the trip's feed has trains.
    fn covered_days(&self, trip: usize) -> i32 {
        let feed = self.feed_ends.partition_point(|&(first_trip, _)| first_trip <= self.trip_id[trip]);
        feed.checked_sub(1).map_or(i32::MAX, |feed| self.feed_ends[feed].1.saturating_add(1))
    }
}

impl Chooser {
    /// How often the station last chosen for is reached like by the ride chosen.
    pub fn frequency(&mut self, round: &Round, chosen: &Arrival) -> Frequency {
        if round.table.horizon != Horizon::FourWeeks {
            return Frequency::default();
        }
        self.find_departures(round);
        self.departures.take_frequency(covered_days(round, chosen.ride))
    }

    /// Lists the latest departure to each train that arrives in time, with the days on which it is that.
    fn find_departures(&mut self, round: &Round) {
        let Round { table, starts, .. } = *round;
        self.departures.starts = starts.count();
        let most_minutes = most_minutes(self.fastest_minutes).min(round.most_minutes);
        for (&(position, place), _) in
            self.places.iter().zip(&self.least_minutes).filter(|&(_, &least)| least <= most_minutes)
        {
            let earliest = table.arrival_minute(position as usize) - most_minutes;
            let mut later = 0;
            for ride in round.last.of(trip_of(place)).take_while(|ride| i32::from(ride.start) >= earliest) {
                if !ride.calls_at(stop_of(place)) || ride.days & !later == 0 {
                    continue;
                }
                let (departure, day_shift) = first_departure(round, ride.number());
                let days = ride.days | days_after_the_weeks(round, ride.number(), day_shift);
                let minute = table.departures.minute(departure) as usize;
                let first_days = table.horizon.moved(days & !later, -day_shift);
                self.departures.add(minute, starts.of_departure(departure), first_days);
                later |= days;
            }
        }
    }
}

/// The ride and those before it, each with the service days its train runs on after the one before it.
fn rides_back<'a>(round: &Round<'a>, last: u32) -> impl Iterator<Item = (Ride, i32)> + use<'a> {
    let Round { table, rides, .. } = *round;
    let mut next = last;
    std::iter::from_fn(move || {
        let ride = *rides.get(next as usize)?;
        next = ride.previous;
        let days = if ride.previous == NO_RIDE {
            0
        } else {
            days_to_departure(table.arrivals.seconds(ride.left_at as usize),
                              table.departures.seconds(ride.departure as usize))
        };
        Some((ride, days))
    })
}

/// The departure the ride's journey starts with, and how many service days after its first train the ride's train runs.
fn first_departure(round: &Round, ride: u32) -> (usize, i32) {
    rides_back(round, ride).fold((0, 0), |(_, day_shift), (ride, days)| (ride.departure as usize, day_shift + days))
}

/// The days after the four weeks on which the ride's train still takes on a journey that began within them. The search
/// looks at no train of those days, but whoever leaves on the last evening gets to them.
fn days_after_the_weeks(round: &Round, ride: u32, day_shift: i32) -> u64 {
    let table = round.table;
    let all_run = |mut day: i32| rides_back(round, ride).all(|(ride, days)| {
        let (runs_on, before) = (day, day - days);
        day = before;
        table.runs_on(trip_of(table.departures.place(ride.departure as usize)), runs_on)
            && !table.clocks_change_between(before, runs_on)
    });
    (HORIZON_DAYS..HORIZON_DAYS + day_shift).filter(|&day| all_run(day))
        .fold(0, |days, day| days | 1 << (PAST_DAYS + day))
}

/// On how many days from today on the journey can begin before one of its trains is past its timetable's end.
fn covered_days(round: &Round, last: u32) -> i32 {
    let table = round.table;
    if table.feed_ends.is_empty() {
        return HORIZON_DAYS;
    }
    // Counted back from the last train, whose days after the first one are known at the end only
    let (mut least, mut days_back) = (i32::MAX, 0);
    for (ride, days) in rides_back(round, last) {
        let trip = trip_of(table.departures.place(ride.departure as usize));
        least = least.min(table.covered_days(trip).saturating_add(days_back));
        days_back += days;
    }
    least.saturating_sub(days_back)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frequency(departures: &[(usize, std::ops::Range<i32>)], covered_days: i32) -> (u8, u8, u16) {
        let of_one_station: Vec<_> = departures.iter().map(|(minute, days)| (*minute, 0, days.clone())).collect();
        frequency_from(1, &of_one_station, covered_days)
    }

    /// With the start each departure leaves.
    fn frequency_from(starts: usize, departures: &[(usize, usize, std::ops::Range<i32>)], covered_days: i32)
                      -> (u8, u8, u16) {
        let mut all = Departures { starts, ..Departures::default() };
        for (minute, start, days) in departures {
            all.add(*minute, *start, days.clone().fold(0, |mask, day| mask | 1 << (PAST_DAYS + day)));
        }
        let Frequency { days, covered_days, departures } = all.take_frequency(covered_days);
        assert_eq!(all.places().count(), 0);
        (days, covered_days, departures)
    }

    #[test]
    fn a_departure_counts_on_each_day_it_leaves_and_once_for_all_trains_it_gets_to() {
        assert_eq!(frequency(&[(600, 0..28), (480, 0..2), (480, 0..2)], 28), (28, 28, 30));
    }

    #[test]
    fn another_feeds_copy_a_minute_or_two_later_is_no_departure_of_its_own() {
        // The copy also runs on two days the first one does not
        assert_eq!(frequency(&[(480, 0..2), (482, 0..4), (485, 0..1)], 28), (4, 28, 5));
    }

    #[test]
    fn trains_that_leave_two_stations_of_a_city_in_the_same_minute_are_two_departures() {
        assert_eq!(frequency_from(2, &[(480, 0, 0..3), (480, 1, 0..3)], 28), (3, 28, 6));
        // A minute later a train is a copy of its own station's, not of the other one's
        assert_eq!(frequency_from(2, &[(0, 0, 0..3), (1, 1, 0..3)], 28), (3, 28, 6));
        assert_eq!(frequency_from(2, &[(0, 1, 0..3), (1, 1, 0..3)], 28), (3, 28, 3));
    }

    #[test]
    fn a_timetable_that_ends_counts_over_the_days_it_covers() {
        assert_eq!(frequency(&[(480, 0..5), (600, 0..5)], 5), (5, 5, 10));
        // One train of many goes on after it
        assert_eq!(frequency(&[(480, 0..5), (600, 0..5), (700, 0..5), (800, 0..28)], 5), (5, 5, 20));
    }

    #[test]
    fn a_timetable_that_goes_on_after_its_feed_ends_counts_over_the_four_weeks() {
        assert_eq!(frequency(&[(480, 0..28)], 5), (28, 28, 28));
        // As does one whose feed ended before today
        assert_eq!(frequency(&[(480, 0..5)], 0), (5, 28, 5));
    }
}
