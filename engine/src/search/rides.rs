//! The rides of the rounds: what a path needs of each, and what the next round needs of the last one's.

use super::common::{NO_RIDE, PART_TRIPS, PART_WORDS, bits_of, is_set, make_room, set};
use super::lists::{stop_of, trip_of};
use super::state::StatesPart;

/// What a path needs of a ride: where in the departures it was boarded, and the ride and place in the arrivals before.
#[derive(Clone, Copy)]
pub struct Ride {
    pub departure: u32,
    pub previous: u32,
    pub left_at: u32,
    // The journey's start on the trip's minutes
    pub start: i16,
}

/// A ride to take: from which departure on which days.
#[derive(Clone, Copy)]
pub struct Boarding {
    pub ride: Ride,
    pub place: u32,
    pub days: u64,
}

/// What a round needs of its rides: which stops of the trip each recorded, its start and days, and the ride before it
/// on its trip; once the round ended the ride's own number instead, with LAST_OF_TRIP on the last of its trip's.
#[derive(Clone, Copy)]
pub struct NewRide {
    pub days: u64,
    link: u32,
    pub start: i16,
    pub first_stop: u8,
    pub end_stop: u8,
}

const LAST_OF_TRIP: u32 = 1 << 31;
pub const MAX_RIDES: usize = LAST_OF_TRIP as usize - 1;
const NO_RIDES: u32 = u32::MAX;

impl NewRide {
    /// Its number, once the round ended.
    pub fn number(&self) -> u32 {
        self.link & !LAST_OF_TRIP
    }

    pub fn calls_at(&self, stop: usize) -> bool {
        (usize::from(self.first_stop)..usize::from(self.end_stop)).contains(&stop)
    }
}

/// What a round and the one before it know of the trips of one part.
#[derive(Default)]
pub struct RoundPart {
    // This round's rides, and their numbers
    fresh: Vec<NewRide>,
    numbers: Vec<u32>,
    // The last round's rides by trip, each trip's by falling start
    last: Vec<NewRide>,
}

/// The last round's rides, which a round reads.
pub struct LastRides {
    parts: Vec<RoundPart>,
    // Per trip where its rides start in its part, and the latest start any has
    first: Vec<u32>,
    pub latest: Vec<i16>,
    // Bits: trips with rides
    has: Vec<u64>,
}

/// One part's last rides and what the round rides of its trips, for the thread that changes them.
pub struct RidesPart<'a> {
    pub rides: &'a mut RoundPart,
    first: &'a mut [u32],
    latest: &'a mut [i16],
    has: &'a mut [u64],
}

impl LastRides {
    pub fn new(trips: usize) -> LastRides {
        let mut parts = Vec::new();
        parts.resize_with(trips.div_ceil(PART_TRIPS), RoundPart::default);
        LastRides { parts, first: vec![NO_RIDES; trips], latest: vec![0; trips], has: vec![0; trips.div_ceil(64)] }
    }

    /// The trip's rides, from the latest started on.
    #[inline(always)]
    pub fn of(&self, trip: usize) -> impl Iterator<Item = &NewRide> {
        let mut ended = false;
        self.parts[trip / PART_TRIPS].last[self.first[trip] as usize..].iter().take_while(move |ride| {
            let is_one = !ended;
            ended = ride.link & LAST_OF_TRIP != 0;
            is_one
        })
    }

    #[inline(always)]
    pub fn has(&self, trip: usize) -> bool {
        is_set(&self.has, trip)
    }

    /// The trips with rides.
    pub fn trips(&self) -> impl Iterator<Item = usize> {
        self.has.iter().enumerate().flat_map(|(word, &bits)| bits_of(word, bits))
    }

    pub fn count(&self) -> usize {
        self.parts.iter().map(|part| part.last.len()).sum()
    }

    /// Gives the last round's rides their new numbers.
    pub fn renumber(&mut self, number: impl Fn(u32) -> u32) {
        for ride in self.parts.iter_mut().flat_map(|part| &mut part.last) {
            ride.link = number(ride.number()) | ride.link & LAST_OF_TRIP;
        }
    }

    /// No trip has rides of the last round any more.
    pub fn forget(&mut self) {
        self.parts().for_each(|mut part| part.forget());
    }

    /// Frees the room its rides took.
    pub fn give_back(&mut self) {
        self.forget();
        self.parts.iter_mut().for_each(|part| *part = RoundPart::default());
    }

    pub fn parts(&mut self) -> impl ExactSizeIterator<Item = RidesPart<'_>> {
        self.parts.iter_mut().zip(self.first.chunks_mut(PART_TRIPS)).zip(self.latest.chunks_mut(PART_TRIPS))
            .zip(self.has.chunks_mut(PART_WORDS))
            .map(|(((rides, first), latest), has)| RidesPart { rides, first, latest, has })
    }

    pub fn part_of(&mut self, trip: usize) -> &mut RoundPart {
        &mut self.parts[trip / PART_TRIPS]
    }
}

impl RoundPart {
    /// Rides the boarding's trip on, recording its stops while days are left that no earlier round reached, until a
    /// ride of this round was there no later started on all of them. False if it brings nothing.
    pub fn ride(&mut self, states: &mut StatesPart, boarding: &Boarding, stop_counts: &[u8], number: u32,
                touched: &mut [u64]) -> bool {
        let Boarding { ride: Ride { start, .. }, place, days } = *boarding;
        let (trip, first_stop) = (trip_of(place), stop_of(place) + 1);
        let place_among_fresh = self.fresh.len() as u32;
        let Some((end_stop, link)) =
            states.ride(trip, first_stop, stop_counts[trip], days, start, place_among_fresh) else { return false };
        make_room(&mut self.fresh);
        make_room(&mut self.numbers);
        self.fresh.push(NewRide { days, link, start, first_stop: first_stop as u8, end_stop: end_stop as u8 });
        self.numbers.push(number);
        set(touched, trip % PART_TRIPS);
        true
    }
}

impl RidesPart<'_> {
    fn forget(&mut self) {
        for (word, bits) in self.has.iter_mut().enumerate() {
            bits_of(word, std::mem::take(bits)).for_each(|trip| self.first[trip] = NO_RIDES);
        }
        self.rides.last.clear();
    }

    /// Ends the round: lists its rides by trip for the stations they reach, and settles the days they reached if the
    /// search does.
    pub fn end_round(&mut self, states: &mut StatesPart, first_trip: usize, touched: &mut [u64], settles: bool) {
        self.forget();
        let RoundPart { fresh, numbers, last } = &mut *self.rides;
        last.reserve_exact(fresh.len());
        for (word, touched) in touched.iter_mut().enumerate() {
            let bits = std::mem::take(touched);
            self.has[word] = bits;
            for trip in bits_of(word, bits) {
                let mut next =
                    if settles { states.settle(first_trip + trip) } else { states.keep(first_trip + trip) };
                let from = last.len();
                while next != NO_RIDE {
                    let ride = fresh[next as usize];
                    last.push(NewRide { link: numbers[next as usize], ..ride });
                    next = ride.link;
                }
                if last.len() > from + 1 {
                    last[from..].sort_unstable_by_key(|ride| (-i32::from(ride.start), ride.link));
                }
                last.last_mut().expect("a ride").link |= LAST_OF_TRIP;
                self.first[trip] = from as u32;
                self.latest[trip] = last[from].start;
            }
        }
        fresh.clear();
        numbers.clear();
    }
}
