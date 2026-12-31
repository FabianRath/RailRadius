//! Changes between trains of two phases of the clocks ([`clock_phase`]), over the whole timetable (#454). Its masks
//! compare weekdays of 6-week periods, so two parts of one zone's trains, which never run on the same date, look as if
//! they met. Which clock rules a station's trains have is not known, but their dates are: a change to a train of another
//! phase is taken only on the dates on which one of that phase leaves the station, so a border between two clock rules
//! stays open.

use super::common::bits_of;
use super::lists::trip_of;
use super::timetable::Timetable;
use crate::days::{DAYS_PER_WORD, PAST_DAYS, bits_from, period_bit};
#[cfg(doc)]
use crate::days::{DayMoves, clock_phase};

// As many as Java's `ClockPhase` has
const PHASES: usize = 3;
const ONE_PHASE: u32 = u32::MAX;

/// Of the stations whose trains are of several phases: the dates on which those of each leave. None in a timetable of
/// dates, whose masks tell such trains apart themselves.
#[derive(Default)]
pub struct Phases {
    // Per station where its words start in `dates`; ONE_PHASE if its trains are all of one
    start: Vec<u32>,
    // Per such station and phase the dates from PAST_DAYS before today on, the timetable's date words
    dates: Vec<u64>,
}

impl Phases {
    pub fn of(table: &Timetable) -> Phases {
        let several: Vec<usize> =
            (0..table.station_count).filter(|&station| has_several_phases(table, station)).collect();
        let size = PHASES * table.date_words;
        let start = vec![ONE_PHASE; table.station_count];
        let mut phases = Phases { start, dates: vec![0; several.len() * size] };
        for (index, station) in several.into_iter().enumerate() {
            phases.add(table, station, index * size);
        }
        phases
    }

    fn add(&mut self, table: &Timetable, station: usize, start: usize) {
        let words = table.date_words;
        self.start[station] = start as u32;
        for place in table.departures.places(table.departures.range(station)) {
            let trip = trip_of(place);
            let of_phase = start + usize::from(table.trip_phase[trip]) * words;
            let trips = table.pattern_words(usize::from(table.trip_pattern[trip]));
            self.dates[of_phase..of_phase + words].iter_mut().zip(trips).for_each(|(dates, &runs)| *dates |= runs);
        }
    }

    /// What to look at the station's departures by, one after the other: each phase they are of by itself, so that
    /// [`Timetable::change_days`] can tell what each may change from; all at once (None) where that is one phase.
    pub fn of_departures(&self, station: usize, words: usize) -> impl Iterator<Item = Option<u8>> + Clone + '_ {
        let several = self.of_several_phases(station);
        let phases = (0..PHASES).filter(move |&phase| {
            several.is_some() && self.departing(station, phase, words).iter().any(|&dates| dates != 0)
        });
        Some(None).filter(|_| several.is_none()).into_iter().chain(phases.map(|phase| Some(phase as u8)))
    }

    /// Where the station's words start, if its trains are of several phases.
    fn of_several_phases(&self, station: usize) -> Option<usize> {
        self.start.get(station).filter(|&&start| start != ONE_PHASE).map(|&start| start as usize)
    }

    /// The dates on which departures of the phase leave the station, one with trains of several.
    fn departing(&self, station: usize, phase: usize, words: usize) -> &[u64] {
        &self.dates[self.start[station] as usize + phase * words..][..words]
    }
}

fn has_several_phases(table: &Timetable, station: usize) -> bool {
    let departures = table.departures.places(table.departures.range(station));
    let arrivals = table.arrivals.places(table.arrivals.range(station));
    let mut of_trains = departures.chain(arrivals).map(|place| table.trip_phase[trip_of(place)]);
    let first = of_trains.next();
    !of_trains.all(|phase| Some(phase) == first)
}

impl Timetable {
    /// The days, as a mask of the departure's, on which one can change from the arriving trip to a departure of the
    /// phase that runs `day_shift` service days later: all of them for the arriving trip's own phase, without a phase,
    /// and at a station whose trains are all of one.
    #[inline(always)]
    pub fn change_days(&self, station: usize, arriving: usize, phase: Option<u8>, day_shift: i32) -> u64 {
        match phase {
            Some(phase) if phase != self.trip_phase[arriving] && self.phases.of_several_phases(station).is_some() => {
                self.days_of_another_phase(station, arriving, usize::from(phase), day_shift)
            }
            _ => u64::MAX,
        }
    }

    /// Those of the dates on which the arriving trip runs `day_shift` days before a departure of the phase leaves, but
    /// not over a night in which the clocks change: no journey changes over it ([`DayMoves`]), and it can be the only
    /// one the two phases have.
    fn days_of_another_phase(&self, station: usize, arriving: usize, phase: usize, day_shift: i32) -> u64 {
        let departing = self.phases.departing(station, phase, self.date_words);
        let trips = self.pattern_words(usize::from(self.trip_pattern[arriving]));
        let runs = |word: i32| usize::try_from(word).ok().and_then(|word| trips.get(word)).map_or(0, |&runs| runs);
        let mut days = 0;
        for (word, &departs) in departing.iter().enumerate() {
            let both = departs & bits_from((word as u32 * DAYS_PER_WORD) as i32 - day_shift, runs);
            for date in bits_of(word, both) {
                // Days after today on which the departure leaves
                let leaves = date as i32 - PAST_DAYS;
                if !self.clocks_change_between(leaves - day_shift, leaves) {
                    days |= period_bit(self.today + leaves, self.today);
                }
            }
        }
        days
    }

    /// Whether the clocks change between the service days this many days after today, so that they are not 24 hours
    /// apart for each day between.
    pub fn clocks_change_between(&self, day: i32, other: i32) -> bool {
        self.clock_changes.iter().any(|&change| change > day.min(other) && change <= day.max(other))
    }
}
