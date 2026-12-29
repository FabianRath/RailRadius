//! What a search knows of a trip: from which stop on which days are settled, and this round's rides on it. A ride ends
//! where on each of its days left an earlier one got there no later started: the rule is per day, so a slower ride on
//! other days never cuts off a faster one. Settled days only grow along the trip, as a ride stays on it, so they are a
//! few steps: the stop a step begins at and the days from there on. The few trips that need more have days per stop,
//! those with many rides a list of them. Only trips a search rides have a state at all.
//!
//! A search within a journey limit settles nothing: there "this round" is all rounds so far.

use super::common::{NO_RIDE, PART_TRIPS, SETTLED_STEPS, UNUSED, last_step};

const OWN_RIDES: usize = 4;
// The count of a trip whose rides are in a list; the days of its first own one say in which
const LISTED: u8 = u8::MAX;

/// A ride of this round: from which stop on, its journey's start, and the days on which no other one is as good from
/// there on.
#[derive(Clone, Copy)]
struct Ridden {
    days: u64,
    start: i16,
    from: u8,
}

const NOT_RIDDEN: Ridden = Ridden { days: 0, start: 0, from: UNUSED };

#[derive(Clone, Copy)]
struct State {
    // By falling start, as in a list
    rides: [Ridden; OWN_RIDES],
    settled_days: [u64; SETTLED_STEPS],
    settled_stop: [u8; SETTLED_STEPS],
    ride_count: u8,
    // The last ride on it in this round
    last_ride: u32,
    stop_count: u8,
    // Whether its stops have settled days each, from settled_days[0] on
    per_stop: bool,
}

const NEW_STATE: State = State {
    rides: [NOT_RIDDEN; OWN_RIDES],
    settled_days: [0; SETTLED_STEPS],
    settled_stop: [UNUSED; SETTLED_STEPS],
    ride_count: 0,
    last_ride: NO_RIDE,
    stop_count: 0,
    per_stop: false,
};
// A part's states grow by at least this many
const MORE_STATES: usize = 128;

pub struct TripStates {
    // Per trip the place of its state in its part, plus one
    place: Vec<u16>,
    parts: Vec<States>,
}

#[derive(Default)]
struct States {
    states: Vec<State>,
    // The settled days per stop of the trips that need them, and the rides of those with many
    stops: Vec<u64>,
    lists: Vec<Vec<Ridden>>,
}

/// The states of one part's trips, for the thread that changes them.
pub struct StatesPart<'a> {
    first_trip: usize,
    place: &'a mut [u16],
    states: &'a mut States,
}

/// A stop of a trip, to ask what this round reached there.
#[derive(Clone, Copy)]
pub struct At {
    part: u32,
    // Of a trip nobody rode there is none
    state: Option<u16>,
    stop: u8,
}

impl State {
    fn settled_at(&self, stops: &[u64], stop: usize) -> u64 {
        if self.per_stop {
            return stops[self.settled_days[0] as usize + stop];
        }
        last_step(&self.settled_stop, &self.settled_days, stop)
    }

    #[inline(always)]
    fn rides<'a>(&'a self, lists: &'a [Vec<Ridden>]) -> &'a [Ridden] {
        if self.ride_count == LISTED {
            &lists[self.rides[0].days as usize]
        } else {
            &self.rides[..usize::from(self.ride_count)]
        }
    }

    /// The first stop after this one, where nothing has the ride yet, at which each of its days is settled or has one of
    /// these rides; the stop count if none.
    fn end_of(&self, stops: &[u64], rides: &[Ridden], stop: usize, days: u64) -> usize {
        let stop_count = usize::from(self.stop_count);
        let (mut end, mut left) = (stop, days);
        loop {
            // On to the next stop where something begins
            let mut next = if self.per_stop { end + 1 } else { stop_count };
            for &begins in self.settled_stop.iter().filter(|_| !self.per_stop) {
                if usize::from(begins) > end {
                    next = next.min(usize::from(begins));
                }
            }
            for ride in rides {
                if usize::from(ride.from) > end {
                    next = next.min(usize::from(ride.from));
                }
            }
            if next >= stop_count {
                return stop_count;
            }
            left &= !self.settled_at(stops, next);
            for ride in rides {
                if usize::from(ride.from) == next {
                    left &= !ride.days;
                }
            }
            if left == 0 {
                return next;
            }
            end = next;
        }
    }

    /// Adds the ride to the round's, whose days it takes where it is no worse; those left without any go.
    fn add(&mut self, lists: &mut Vec<Vec<Ridden>>, ride: Ridden) {
        let stays = |other: &mut Ridden| {
            if other.from >= ride.from && other.start <= ride.start {
                other.days &= !ride.days;
            }
            other.days != 0
        };
        if self.ride_count == LISTED {
            let list = &mut lists[self.rides[0].days as usize];
            list.retain_mut(stays);
            list.insert(started_by(list, ride.start), ride);
            return;
        }
        let mut kept = 0;
        for i in 0..usize::from(self.ride_count) {
            let mut other = self.rides[i];
            let keeps = stays(&mut other);
            self.rides[kept] = other;
            kept += usize::from(keeps);
        }
        let at = started_by(&self.rides[..kept], ride.start);
        if kept < OWN_RIDES {
            self.rides.copy_within(at..kept, at + 1);
            self.rides[at] = ride;
            self.ride_count = kept as u8 + 1;
        } else {
            let mut list = self.rides.to_vec();
            list.insert(at, ride);
            self.rides[0].days = lists.len() as u64;
            self.ride_count = LISTED;
            lists.push(list);
        }
    }

    /// Settles the days of the round's rides; false if that takes more steps than there are.
    fn settle(&mut self, rides: &[Ridden]) -> bool {
        let mut stops = [UNUSED; SETTLED_STEPS];
        let mut all_days = [0; SETTLED_STEPS];
        let (mut count, mut last, mut next) = (0, 0, 0);
        loop {
            let begins = rides.iter().map(|ride| ride.from).chain(self.settled_stop).filter(|&from| from >= next).min();
            let Some(begins) = begins.filter(|&begins| begins != UNUSED) else { break };
            let ridden = rides.iter().filter(|ride| ride.from <= begins).fold(0, |all, ride| all | ride.days);
            let days = self.settled_at(&[], usize::from(begins)) | ridden;
            next = begins + 1;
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
        true
    }

    /// Gives each stop its settled days.
    fn spread(&mut self, stops: &mut Vec<u64>) {
        let first = stops.len();
        stops.extend((0..usize::from(self.stop_count)).map(|stop| self.settled_at(&[], stop)));
        self.per_stop = true;
        self.settled_days[0] = first as u64;
    }
}

/// How many of the rides started then or later.
#[inline(always)]
fn started_by(rides: &[Ridden], start: i16) -> usize {
    rides.iter().take_while(|ride| ride.start >= start).count()
}

/// Of the days those on which none of the rides is there by the stop.
#[inline(always)]
fn left_of(rides: &[Ridden], stop: usize, days: u64) -> u64 {
    let mut left = days;
    for ride in rides.iter().filter(|ride| usize::from(ride.from) <= stop) {
        left &= !ride.days;
        if left == 0 {
            break;
        }
    }
    left
}

impl StatesPart<'_> {
    /// Records a ride that arrives at the stop with these days, open there, up to the first stop where each of them is
    /// settled or has a ride of this round no later started. None if it brings nothing; else that stop, the stop count
    /// if it rides to the end, and the trip's last ride of this round, in whose place `number` now stands.
    #[inline]
    pub fn ride(&mut self, trip: usize, stop: usize, stop_count: u8, days: u64, start: i16, number: u32)
                -> Option<(usize, u32)> {
        let place = &mut self.place[trip - self.first_trip];
        let States { states, stops, lists } = &mut *self.states;
        if *place == 0 {
            if states.len() == states.capacity() {
                states.reserve_exact((states.len() / 2).max(MORE_STATES));
            }
            states.push(State { stop_count, ..NEW_STATE });
            *place = states.len() as u16;
        }
        let state = &mut states[usize::from(*place) - 1];
        let rides = state.rides(lists);
        let rides = &rides[..started_by(rides, start)];
        let left = left_of(rides, stop, days);
        if left == 0 {
            return None;
        }
        let end = state.end_of(stops, rides, stop, left);
        state.add(lists, Ridden { days: left, start, from: stop as u8 });
        Some((end, std::mem::replace(&mut state.last_ride, number)))
    }

    fn state(&mut self, trip: usize) -> &mut State {
        &mut self.states.states[usize::from(self.place[trip - self.first_trip]) - 1]
    }

    /// Ends the round with nothing settled: its rides stay, for the rounds after it to compare with. Answers its last
    /// one.
    pub fn keep(&mut self, trip: usize) -> u32 {
        std::mem::replace(&mut self.state(trip).last_ride, NO_RIDE)
    }

    /// Ends the round and settles the days it reached. Answers its last ride.
    pub fn settle(&mut self, trip: usize) -> u32 {
        let States { states, stops, lists } = &mut *self.states;
        let state = &mut states[usize::from(self.place[trip - self.first_trip]) - 1];
        let ridden = *state;
        let rides = ridden.rides(lists);
        if !state.per_stop && !state.settle(rides) {
            state.spread(stops);
        }
        if state.per_stop {
            let first = state.settled_days[0] as usize;
            for ride in rides {
                stops[first + usize::from(ride.from)..first + usize::from(state.stop_count)].iter_mut()
                    .for_each(|settled| *settled |= ride.days);
            }
        }
        state.ride_count = 0;
        std::mem::replace(&mut state.last_ride, NO_RIDE)
    }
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
            part.lists.clear();
        }
    }

    #[inline(always)]
    pub fn at(&self, trip: usize, stop: usize) -> At {
        At { part: (trip / PART_TRIPS) as u32, state: self.place[trip].checked_sub(1), stop: stop as u8 }
    }

    /// Of the days those on which a ride started then or earlier brings something at the stop that this round has not.
    #[inline(always)]
    pub fn left(&self, at: At, days: u64, start: i32) -> u64 {
        let Some(state) = at.state else { return days };
        let part = &self.parts[at.part as usize];
        let rides = part.states[usize::from(state)].rides(&part.lists);
        let started = rides.iter().take_while(|ride| i32::from(ride.start) >= start).count();
        left_of(&rides[..started], usize::from(at.stop), days)
    }

    /// Every part's states, in order.
    pub fn parts(&mut self) -> impl ExactSizeIterator<Item = StatesPart<'_>> {
        self.place.chunks_mut(PART_TRIPS).zip(&mut self.parts).enumerate().map(|(part, (place, states))| {
            StatesPart { first_trip: part * PART_TRIPS, place, states }
        })
    }

    /// The states of the part the trip is in.
    #[inline(always)]
    pub fn part_of(&mut self, trip: usize) -> StatesPart<'_> {
        let part = trip / PART_TRIPS;
        let first_trip = part * PART_TRIPS;
        let end = self.place.len().min(first_trip + PART_TRIPS);
        StatesPart { first_trip, place: &mut self.place[first_trip..end], states: &mut self.parts[part] }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_trip_keeps_more_rides_and_steps_than_it_has_room_of_its_own_for() {
        let mut states = TripStates::new(1);
        // Boarded a stop later each, started later, on a day of its own: none takes the place of another
        for ride in 0..6u8 {
            let (stop, start) = (usize::from(ride) + 1, i16::from(ride) * 10);
            let last = if ride == 0 { NO_RIDE } else { u32::from(ride) - 1 };
            assert_eq!(states.part_of(0).ride(0, stop, 10, 1 << ride, start, u32::from(ride)), Some((10, last)));
        }
        for ride in 0..6u8 {
            let (at, start) = (states.at(0, usize::from(ride) + 1), i32::from(ride) * 10);
            assert_eq!(states.left(at, 1 << ride, start), 0);
            assert_eq!(states.left(at, 1 << ride, start + 1), 1 << ride);
        }
        assert_eq!(states.left(states.at(0, 3), 0b11_1111, 0), 0b11_1000);
        assert_eq!(states.part_of(0).settle(0), 5);
        // Every day is settled from the last one's stop on, and the rides are gone
        assert_eq!(states.left(states.at(0, 6), 0b11_1111, 0), 0b11_1111);
        assert_eq!(states.part_of(0).ride(0, 1, 10, 1 << 5, 0, 7), Some((6, NO_RIDE)));
    }
}
