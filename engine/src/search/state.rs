//! What a search knows of a trip: from which stop on which days are settled, and what this round's rides reached so
//! far. Both only grow along the trip, as a ride stays on it, so each is a few steps: the stop a step begins at, the
//! days up to there, and for the round the latest start. The few trips that need more steps get a state per stop. Only
//! trips a search rides have a state at all.
//!
//! A search within a journey limit settles nothing: there "this round" is all rounds so far.

use super::common::{NO_RIDE, PART_TRIPS};

const SETTLED_STEPS: usize = 3;
const ROUND_STEPS: usize = 5;
// A step not in use begins after every stop
const UNUSED: u8 = u8::MAX;
pub const UNREACHED: i16 = i16::MIN;

#[derive(Clone, Copy)]
struct State {
    // The last ride on it in this round
    ride: u32,
    settled_days: [u64; SETTLED_STEPS],
    round_days: [u64; ROUND_STEPS],
    round_start: [i16; ROUND_STEPS],
    settled_stop: [u8; SETTLED_STEPS],
    round_stop: [u8; ROUND_STEPS],
    stop_count: u8,
    // Whether its stops have a state each, from settled_days[0] on
    per_stop: bool,
}

const NEW_STATE: State = State {
    ride: NO_RIDE,
    settled_days: [0; SETTLED_STEPS],
    round_days: [0; ROUND_STEPS],
    round_start: [0; ROUND_STEPS],
    settled_stop: [UNUSED; SETTLED_STEPS],
    round_stop: [UNUSED; ROUND_STEPS],
    stop_count: 0,
    per_stop: false,
};
// A part's states grow by at least this many
const MORE_STATES: usize = 128;

#[derive(Clone, Copy)]
struct Stop {
    settled: u64,
    days: u64,
    start: i16,
}

pub struct TripStates {
    // Per trip the place of its state in its part, plus one
    place: Vec<u16>,
    parts: Vec<States>,
}

#[derive(Default)]
struct States {
    states: Vec<State>,
    // The states per stop of the trips that need them
    stops: Vec<Stop>,
}

/// The states of one part's trips, for the thread that changes them.
pub struct StatesPart<'a> {
    first_trip: usize,
    place: &'a mut [u16],
    states: &'a mut Vec<State>,
    stops: &'a mut Vec<Stop>,
}

/// What a stop has: the days this round reached, and the latest start of a journey that did.
#[derive(Clone, Copy)]
pub struct At {
    days: u64,
    start: i16,
}

pub const NOTHING_REACHED: At = At { days: 0, start: UNREACHED };

impl At {
    /// Of the days those on which a ride started then or earlier brings something this round has not.
    pub fn left(&self, days: u64, start: i32) -> u64 {
        if i32::from(self.start) >= start { days & !self.days } else { days }
    }
}

impl State {
    fn settled_at(&self, stop: usize) -> u64 {
        let mut settled = 0;
        for i in 0..SETTLED_STEPS {
            if usize::from(self.settled_stop[i]) <= stop {
                settled = self.settled_days[i];
            }
        }
        settled
    }

    fn round_at(&self, stop: usize) -> (u64, i16) {
        let mut last = usize::MAX;
        for i in 0..ROUND_STEPS {
            if usize::from(self.round_stop[i]) <= stop {
                last = i;
            }
        }
        if last < ROUND_STEPS { (self.round_days[last], self.round_start[last]) } else { (0, UNREACHED) }
    }

    /// The first stop after this one, where nothing has the ride yet, at which its days are settled or this round
    /// has them no later started; the stop count if none.
    fn end_of(&self, stop: usize, days: u64, start: i16) -> usize {
        let mut end = usize::from(self.stop_count);
        for i in 0..SETTLED_STEPS {
            let begins = usize::from(self.settled_stop[i]);
            if begins > stop && begins < end && days & !self.settled_days[i] == 0 {
                end = begins;
            }
        }
        for i in 0..ROUND_STEPS {
            let begins = usize::from(self.round_stop[i]);
            if begins >= end {
                break;
            }
            let next = self.round_stop.get(i + 1).map_or(end, |&next| usize::from(next).min(end));
            if next <= stop || self.round_start[i] < start {
                continue;
            }
            let covered = self.round_days[i];
            if begins > stop && days & !covered == 0 {
                return begins;
            }
            // Or from where the days it lacks are settled, before the next step
            for j in 0..SETTLED_STEPS {
                let settles = usize::from(self.settled_stop[j]).max(begins);
                if settles > stop && settles < next && days & !(covered | self.settled_days[j]) == 0 {
                    return settles;
                }
            }
        }
        end
    }

    /// Adds the ride to the round's steps; false if they are full.
    fn add(&mut self, stop: usize, days: u64, start: i16) -> bool {
        let mut stops = [UNUSED; ROUND_STEPS + 1];
        let mut all_days = [0u64; ROUND_STEPS + 1];
        let mut starts = [0i16; ROUND_STEPS + 1];
        let mut kept = 0;
        let mut last = (0, UNREACHED);
        let mut push = |begins: usize, state: (u64, i16)| {
            if state != last {
                (stops[kept], all_days[kept], starts[kept]) = (begins as u8, state.0, state.1);
                last = state;
                kept += 1;
            }
        };
        let mut plain = (0, UNREACHED);
        let mut i = 0;
        while i < ROUND_STEPS && usize::from(self.round_stop[i]) <= stop {
            plain = (self.round_days[i], self.round_start[i]);
            if usize::from(self.round_stop[i]) < stop {
                push(usize::from(self.round_stop[i]), plain);
            }
            i += 1;
        }
        push(stop, (plain.0 | days, plain.1.max(start)));
        while i < ROUND_STEPS && self.round_stop[i] != UNUSED {
            push(usize::from(self.round_stop[i]), (self.round_days[i] | days, self.round_start[i].max(start)));
            i += 1;
        }
        if kept > ROUND_STEPS {
            return false;
        }
        self.round_stop.copy_from_slice(&stops[..ROUND_STEPS]);
        self.round_days.copy_from_slice(&all_days[..ROUND_STEPS]);
        self.round_start.copy_from_slice(&starts[..ROUND_STEPS]);
        true
    }

    /// Settles the round's days; false if that takes more steps than there are.
    fn settle(&mut self) -> bool {
        let mut stops = [UNUSED; SETTLED_STEPS];
        let mut all_days = [0; SETTLED_STEPS];
        let (mut i, mut j, mut count, mut last) = (0, 0, 0, 0);
        loop {
            let a = self.settled_stop.get(i).copied().unwrap_or(UNUSED);
            let b = self.round_stop.get(j).copied().unwrap_or(UNUSED);
            let begins = a.min(b);
            if begins == UNUSED {
                break;
            }
            i += usize::from(a == begins);
            j += usize::from(b == begins);
            let days = if i > 0 { self.settled_days[i - 1] } else { 0 }
                | if j > 0 { self.round_days[j - 1] } else { 0 };
            if days != last {
                if count == SETTLED_STEPS {
                    return false;
                }
                (stops[count], all_days[count]) = (begins, days);
                last = days;
                count += 1;
            }
        }
        (self.settled_stop, self.settled_days) = (stops, all_days);
        self.round_stop = [UNUSED; ROUND_STEPS];
        true
    }
}

impl StatesPart<'_> {
    /// Records a ride that arrives at the stop with these days, open there, up to the first stop where its days are
    /// settled or a ride of this round has them no later started. Answers that stop, the stop count if it rides to
    /// the end; None if it brings nothing.
    #[inline]
    pub fn ride(&mut self, trip: usize, stop: usize, stop_count: u8, days: u64, start: i16) -> Option<usize> {
        let place = &mut self.place[trip - self.first_trip];
        if *place == 0 {
            if self.states.len() == self.states.capacity() {
                self.states.reserve_exact((self.states.len() / 2).max(MORE_STATES));
            }
            self.states.push(State { stop_count, ..NEW_STATE });
            *place = self.states.len() as u16;
        }
        let state = &mut self.states[usize::from(*place) - 1];
        if !state.per_stop {
            let (reached, latest) = state.round_at(stop);
            if latest >= start && days & !reached == 0 {
                return None;
            }
            let end = state.end_of(stop, days, start);
            if state.add(stop, days, start) {
                return Some(end);
            }
            spread(state, self.stops);
        }
        ride_stops(state, self.stops, stop, days, start)
    }

    /// Puts the ride on the trip in this round; answers the one before it.
    pub fn link(&mut self, trip: usize, ride: u32) -> u32 {
        std::mem::replace(&mut self.state(trip).ride, ride)
    }

    fn state(&mut self, trip: usize) -> &mut State {
        &mut self.states[usize::from(self.place[trip - self.first_trip]) - 1]
    }

    /// Ends the round with nothing settled: what it reached stays, for the rounds after it to compare with. Answers its
    /// last ride.
    pub fn keep(&mut self, trip: usize) -> u32 {
        std::mem::replace(&mut self.state(trip).ride, NO_RIDE)
    }

    /// Ends the round and settles the days it reached. Answers its last ride.
    pub fn settle(&mut self, trip: usize) -> u32 {
        let state = &mut self.states[usize::from(self.place[trip - self.first_trip]) - 1];
        let ride = std::mem::replace(&mut state.ride, NO_RIDE);
        if !state.per_stop {
            if state.settle() {
                return ride;
            }
            spread(state, self.stops);
        }
        let first = state.settled_days[0] as usize;
        for stop in &mut self.stops[first..first + usize::from(state.stop_count)] {
            *stop = Stop { settled: stop.settled | stop.days, days: 0, start: UNREACHED };
        }
        ride
    }
}

/// Gives each stop of the trip a state.
fn spread(state: &mut State, stops: &mut Vec<Stop>) {
    let first = stops.len();
    for stop in 0..usize::from(state.stop_count) {
        let (days, start) = state.round_at(stop);
        stops.push(Stop { settled: state.settled_at(stop), days, start });
    }
    state.per_stop = true;
    state.settled_days[0] = first as u64;
}

fn ride_stops(state: &State, stops: &mut [Stop], stop: usize, days: u64, start: i16) -> Option<usize> {
    let first = state.settled_days[0] as usize;
    let mut end = stop;
    while end < usize::from(state.stop_count) {
        let state = &mut stops[first + end];
        let left = days & !state.settled;
        if left == 0 || (state.start >= start && left & !state.days == 0) {
            break;
        }
        state.days |= left;
        state.start = state.start.max(start);
        end += 1;
    }
    (end > stop).then_some(end)
}

impl TripStates {
    pub fn new(trip_count: usize) -> TripStates {
        let mut parts = Vec::new();
        parts.resize_with(trip_count.div_ceil(PART_TRIPS), States::default);
        TripStates { place: vec![0; trip_count], parts }
    }

    /// Frees the states; the next search starts with none.
    pub fn give_back(&mut self) {
        self.start_search();
        self.parts.iter_mut().for_each(|part| *part = States::default());
    }

    pub fn start_search(&mut self) {
        self.place.fill(0);
        for part in &mut self.parts {
            part.states.clear();
            part.stops.clear();
        }
    }

    #[inline(always)]
    pub fn at(&self, trip: usize, stop: usize) -> At {
        let place = self.place[trip];
        if place == 0 {
            return NOTHING_REACHED;
        }
        let part = &self.parts[trip / PART_TRIPS];
        let state = &part.states[usize::from(place) - 1];
        if state.per_stop {
            let Stop { days, start, .. } = part.stops[state.settled_days[0] as usize + stop];
            return At { days, start };
        }
        let (days, start) = state.round_at(stop);
        At { days, start }
    }

    /// Every part's states, in order.
    pub fn parts(&mut self) -> impl ExactSizeIterator<Item = StatesPart<'_>> {
        self.place.chunks_mut(PART_TRIPS).zip(&mut self.parts).enumerate().map(|(part, (place, states))| {
            StatesPart { first_trip: part * PART_TRIPS, place, states: &mut states.states, stops: &mut states.stops }
        })
    }

    /// The states of the part the trip is in.
    #[inline(always)]
    pub fn part_of(&mut self, trip: usize) -> StatesPart<'_> {
        let part = trip / PART_TRIPS;
        let first_trip = part * PART_TRIPS;
        let end = self.place.len().min(first_trip + PART_TRIPS);
        let States { states, stops } = &mut self.parts[part];
        StatesPart { first_trip, place: &mut self.place[first_trip..end], states, stops }
    }
}
