//! What is told per trip or stop once the days are known: how exactly they are, which departures are rare, and where
//! nobody may board or leave.
use super::DAY_KINDS;
use super::coder::{Bits, Model};
use super::timetable::{Timetable, bits};
use super::day_sets::{Patterns, Set, add, count as days_in, has};
use super::departures::{seconds_of, stop_of, trip_of};
use super::table::ByStation;

const COUNT: usize = DAY_KINDS;
const QUALITY: usize = DAY_KINDS + 8;
const RARE: usize = DAY_KINDS + 9;
const ACCESS: usize = DAY_KINDS + 10;
const STOP: usize = DAY_KINDS + 11;

/// What the trips of an update had in the older file; nothing when a whole file is told.
#[derive(Default)]
pub struct Was {
    pub first_event: Vec<u32>, // each trip's there, or NO_EVENT
    pub quality: Vec<u8>, // of those trips
    pub rare: Vec<u64>, // and what was at its events, a bit each
    pub access: [Vec<u64>; 3],
}

pub const NO_EVENT: u32 = u32::MAX;

impl Was {
    fn event(&self, trip: usize) -> Option<usize> {
        self.first_event.get(trip).filter(|&&event| event != NO_EVENT).map(|&event| event as usize)
    }
}

pub fn quality<B: Bits>(m: &mut Model<B>, c: &mut Timetable, was: &Was) {
    let trips = c.trip_sequence.len();
    c.trip_quality.resize(trips, 0);
    let mut above = 0;
    let mut trip = 0;
    while trip < trips {
        let sequence = c.trip_sequence[trip];
        let end = trip + c.trip_sequence[trip..].iter().take_while(|&&other| other == sequence).count();
        let feed = c.sequence_feed[sequence as usize];
        let expected = |trip: usize| if was.event(trip).is_some() { was.quality[trip] } else { above };
        let alike = (trip..end).all(|trip| c.trip_quality[trip] == expected(trip));
        let new = u32::from(was.event(trip).is_none());
        if m.decide(QUALITY, 1, alike.into(), &[context!(feed, new), context!(above, new)], 0) == 1 {
            for trip in trip..end { c.trip_quality[trip] = expected(trip); }
            above = c.trip_quality[end - 1];
        } else {
            for trip in trip..end {
                let expected = if was.event(trip).is_some() { was.quality[trip] } else { above };
                let contexts =
                    [context!(above, expected), context!(feed, c.trip_days[trip]), context!(feed, above, expected)];
                above = m.number(QUALITY, u32::from(c.trip_quality[trip]), &contexts, 1) as u8;
                c.trip_quality[trip] = above;
            }
        }
        trip = end;
    }
}

/// The departures too rare to ride on from. The server counts the days of all trips that leave a station at the same
/// second (`TimetableStoreBuilder.regularDepartures`), also those before the file's first day: so those with as many
/// days in the file as any feed asks for are regular.
const ENOUGH_DAYS: u32 = 8;

pub fn rare<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, departures: &ByStation, starts: &[usize], patterns: &Patterns, was: &Was,
) {
    let events = starts[starts.len() - 1];
    let is_rare = bits(&c.rare, if B::UNPACKS { 0 } else { events });
    let mut rare = vec![0u64; events.div_ceil(64)];
    let mut before = vec![2u8; c.trip_sequence.len()]; // what the trip's last asked departure was
    let mut days = Set::new();
    for station in 0..c.latitudes.len() {
        for at_once in departures.of(station).chunk_by(|&a, &b| seconds_of(a) == seconds_of(b)) {
            let pattern = |ride: u64| usize::from(c.trip_days[trip_of(ride)]);
            if at_once.iter().any(|&ride| u32::from(patterns.about(pattern(ride)).days) >= ENOUGH_DAYS) { continue; }
            days.clear();
            for &ride in at_once { add(&mut days, patterns.get(pattern(ride))); }
            let count = days_in(&days);
            if count >= ENOUGH_DAYS { continue; }
            // Feeds ask for different numbers of days: each is asked at its first trip here
            let feed = |ride: u64| c.sequence_feed[c.trip_sequence[trip_of(ride)] as usize];
            for (i, &ride) in at_once.iter().enumerate() {
                if at_once[..i].iter().any(|&other| feed(other) == feed(ride)) { continue; }
                let trip = trip_of(ride);
                let was = at_once[i..].iter().filter(|&&other| feed(other) == feed(ride))
                    .find_map(
                        |&other| was.event(trip_of(other)).map(
                            |event| u32::from(has(&was.rare, event + stop_of(other)))
                        )
                    ).unwrap_or(2);
                let contexts = [
                    context!(feed(ride), count, was),
                    context!(feed(ride), count, before[trip], was),
                    context!(feed(ride), pattern(ride)),
                    context!(before[trip], count, at_once.len(), was),
                ];
                let is = m.decide(
                    RARE,
                    1,
                    u32::from(!B::UNPACKS && has(&is_rare, starts[trip] + stop_of(ride))),
                    &contexts,
                    count,
                );
                for &other in at_once.iter().filter(|&&other| feed(other) == feed(ride)) {
                    before[trip_of(other)] = is as u8;
                    let event = starts[trip_of(other)] + stop_of(other);
                    rare[event / 64] |= u64::from(is) << (event % 64);
                }
            }
        }
    }
    // Where the rule is another one than thought here
    let wrong: Vec<usize> = if B::UNPACKS {
        Vec::new()
    } else { (0..events).filter(|&event| has(&rare, event) != has(&is_rare, event)).collect() };
    let count = m.number(COUNT, wrong.len() as u32, &[5], 5) as usize;
    let mut event = 0;
    for i in 0..count {
        event += m.number(COUNT, wrong.get(i).map_or(0, |&wrong| (wrong - event) as u32), &[6], 6) as usize;
        rare[event / 64] ^= 1 << (event % 64);
    }
    c.rare = events_of(&rare);
}

fn events_of(bits: &[u64]) -> Vec<u32> {
    (0..64 * bits.len()).filter(|&event| has(bits, event)).map(|event| event as u32).collect()
}

/// Where nobody may board or leave, and where one has to check in: at no stop of most sequences, else mostly as on the
/// trip before with the same stops.
pub fn access<B: Bits>(m: &mut Model<B>, c: &mut Timetable, starts: &[usize], was: &Was) {
    let events = starts[starts.len() - 1];
    let check_in = bits(&c.check_in, if B::UNPACKS { 0 } else { events });
    let mut told = [const { Vec::new() }; 3];
    for (kind, truth) in [&c.no_boarding, &c.no_alighting, &check_in].into_iter().enumerate() {
        let told = &mut told[kind];
        *told = vec![0u64; events.div_ceil(64)];
        if m.decide(ACCESS, 2, u32::from(truth.iter().any(|&word| word != 0)), &[kind as u32], 0) == 0 { continue; }
        let trips = c.trip_sequence.len();
        let (mut trip, mut any_before) = (0, 0);
        while trip < trips {
            let sequence = c.trip_sequence[trip];
            let feed = c.sequence_feed[sequence as usize];
                let stops = &c.sequences[sequence as usize];
            let end = trip + c.trip_sequence[trip..].iter().take_while(|&&other| other == sequence).count();
            let any = !B::UNPACKS && (starts[trip]..starts[end]).any(|event| has(truth, event));
            let (first, last) = (stops[0], stops[stops.len() - 1]);
            let any_was = (trip..end).fold(
                2,
                |any,
                trip| was.event(trip).map_or(
                    any,
                    |event| any & 1 | u32::from(
                        (event..event + stops.len()).any(|event| has(&was.access[kind], event))
                    ),
                ),
            );
            let contexts = [
                context!(kind, feed, any_before, any_was),
                context!(kind, any_before & 3, any_was),
                context!(kind, feed, first),
                context!(kind, feed, last),
            ];
            let any = m.decide(ACCESS, 1, any.into(), &contexts, kind as u32);
            any_before = (any_before << 1 | any) & 15;
            let group = trip;
            trip = end;
            if any == 0 { continue; }
            let mut before = 0;
            for trip in group..end {
                let from = starts[trip];
                let older = was.event(trip);
                let above = |told: &Vec<u64>, i: usize| older.map_or(
                    trip > group && has(told, starts[trip.max(1) - 1] + i),
                    |event| has(&was.access[kind], event + i),
                );
                let first = trip == group && older.is_none();
                let known = older.is_some();
                let same = !B::UNPACKS && (0..stops.len()).all(|i| has(truth, from + i) == above(told, i));
                let contexts = [
                    context!(kind, first, known),
                    context!(kind, feed, first, known),
                    context!(kind, sequence, before),
                    context!(kind, before, first, known),
                    context!(kind, feed, c.trip_days[trip]),
                ];
                let same = !first && m.decide(ACCESS, 3, same.into(), &contexts, before) == 1;
                before = u32::from(same);
                let mut last = 0;
                for (i, &stop) in stops.iter().enumerate() {
                    let is_above = u32::from(above(told, i));
                    if same { last = is_above; } else {
                        let place = i.min(2) * 4 + (stops.len() - 1 - i).min(2);
                        let contexts = [
                            context!(kind, place, last), context!(kind, feed, place, last),
                            context!(kind, stop, is_above), context!(kind, is_above, last, place),
                            context!(kind, feed, stop, place),
                        ];
                        last = m.decide(STOP, 1, has(truth, from + i).into(), &contexts, kind as u32);
                    }
                    told[(from + i) / 64] |= u64::from(last) << ((from + i) % 64);
                }
            }
        }
    }
    if !B::UNPACKS { return; }
    let [mut no_boarding, mut no_alighting, check_in] = told;
    for words in [&mut no_boarding, &mut no_alighting] { while words.last() == Some(&0) { words.pop(); } }
    c.no_boarding = no_boarding;
    c.no_alighting = no_alighting;
    c.check_in = events_of(&check_in);
}
