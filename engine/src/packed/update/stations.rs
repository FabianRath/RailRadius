//! An update's stations: who stays, where they are, and what is told of the new ones.

use super::*;

/// What the update's stations phases know.
pub(super) struct Stations {
    /// The older stations that are not there any more.
    pub(super) gone: Vec<bool>,
    /// Each older station's number now, `NONE` if nothing took its place.
    pub(super) now: Vec<u32>,
    /// Of each new station that took one's place, that one.
    pub(super) instead: Vec<u32>,
    pub(super) numbers: Numbers,
}

/// What the new file's new stations are numbered by while they are told.
pub(super) struct Numbers {
    pub(super) old_count: usize,
    /// Each of the new file's stations' number in the timetable of both, `NONE` until it has one; packing only.
    pub(super) number_of: Vec<u32>,
    /// The new file's stations that are new, in the order numbered.
    pub(super) added: Vec<u32>,
}

impl Numbers {
    /// The old stations that stay have their numbers.
    pub(super) fn of_known(old_count: usize, truth: &Truth) -> Self {
        let mut number_of = vec![NONE; truth.new.ids.len()];
        for (i, &at) in truth.station.iter().enumerate() {
            if at != NONE {
                number_of[at as usize] = i as u32;
            }
        }
        Numbers { old_count, number_of, added: Vec::new() }
    }

    /// Numbers a new station of the new file next; packing only.
    pub(super) fn add(&mut self, c: &mut Timetable, new: &Timetable, at: u32) {
        self.number_of[at as usize] = (self.old_count + self.added.len()) as u32;
        self.added.push(at);
        c.latitudes.push(new.latitudes[at as usize]);
        c.longitudes.push(new.longitudes[at as usize]);
    }
}

/// Who of the older file's stations stays, which new station took the place of each one gone, and where those moved
/// that stay.
pub(super) fn stations<B: Bits>(m: &mut Model<B>, c: &mut Timetable, old: &Timetable, truth: &Truth) -> Stations {
    let new = &truth.new;
    // Stations: who stays, and who took the place of the others
    let old_count = old.ids.len();
    let feed_of = |id: &[u8]| id.iter().take_while(|&&byte| byte != b':').fold(0, |hash, &byte| context!(hash, byte));
    let mut places = Places::default();
    places.first(&c, old_count);
    let mut gone = vec![false; old_count];
    let mut history = 0u32;
    for i in 0..old_count {
        let feed = feed_of(&old.ids[i]);
        let stays = ask(
            m,
            STATION,
            1,
            u32::from(truth.stays.get(i) == Some(&true)),
            &rows![(feed), (history & 7), (feed, history & 3)],
            0,
        );
        history = history << 1 | (1 - stays);
        gone[i] = stays == 0;
        if stays == 1 { places.show(i as u32); }
    }
    let mut numbers = Numbers::of_known(old_count, truth);
    // each old station's number here, NONE if nothing took its place
    let mut now: Vec<u32> = (0..old_count as u32).collect();
    let mut instead: Vec<u32> = Vec::new(); // of each new station the one whose place it took
    let mut before = 0u32;
    for i in (0..old_count).filter(|&i| gone[i]) {
        let near = places.nearest(i as u32);
        let successor = truth.successor.get(i).copied().unwrap_or(NONE);
        let known = if successor == NONE { NONE } else { numbers.number_of[successor as usize] };
        let place = if successor == NONE {
            0
        } else if known == NONE { 1 } else { near.all().iter().position(|&other| other == known).map_or(
            0,
            |place| place as u32 + 2,
        ) };
        let feed = feed_of(&old.ids[i]);
        let answer = m.symbol(
            STATION,
            place,
            3,
            &[context!(1), context!(1, feed), context!(1, before), context!(1, feed, before)],
            1,
        );
        before = answer;
        now[i] = match answer {
            0 => NONE,
            1 => {
                if !B::UNPACKS { numbers.add(c, new, successor); }
                let station = (old_count + instead.len()) as u32;
                places.place(m, c, Some(i as u32), None);
                places.grow();
                places.show(station);
                instead.push(i as u32);
                station
            }
            place => near.get(place as usize - 2).map_or(NONE, |station| station as u32),
        };
    }
    // Those that moved
    if !B::UNPACKS {
        for i in (0..old_count).filter(|&i| !gone[i]) {
            (c.latitudes[i], c.longitudes[i]) = (
                new.latitudes[truth.station[i] as usize],
                new.longitudes[truth.station[i] as usize],
            );
        }
    }
    let mut history = 0u32;
    for i in (0..old_count).filter(|&i| !gone[i]) {
        let moved = (c.latitudes[i], c.longitudes[i]) != (old.latitudes[i], old.longitudes[i]);
        let feed = feed_of(&old.ids[i]);
        let moved = ask(m, STATION, 2, moved.into(), &rows![(2, feed), (2, history & 7), (2, feed, history & 1)], 2);
        history = history << 1 | moved;
        if moved == 1 { places.moved(m, c, i); }
    }
    Stations { gone, now, instead, numbers }
}

/// The stations no train stops at, then what else is told of the new ones and what changed of the known ones.
pub(super) fn rest_of_stations<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, old: &Timetable, truth: &Truth, stations: &mut Stations, so_far: usize,
) {
    let new = &truth.new;
    let Stations { gone, instead, numbers, .. } = stations;
    let old_count = numbers.old_count;
    // The stations no train stops at, then what else is told of the new ones
    let mut places = Places::default();
    places.first(&c, so_far);
    let rest = m.number(STATION, (c.latitudes.len() - so_far) as u32, &[3], 3);
    for _ in 0..rest { places.place(m, c, None, None); }
    instead.resize(c.latitudes.len() - old_count, NONE);
    if !B::UNPACKS {
        for i in (0..old_count).filter(|&i| !gone[i]) {
            let at = truth.station[i] as usize;
            (c.names[i], c.countries[i]) = (new.names[at].clone(), new.countries[at].clone());
            (c.change_minutes[i], c.check_in_minutes[i]) = (new.change_minutes[at], new.check_in_minutes[at]);
        }
        for &at in &numbers.added {
            let at = at as usize;
            c.ids.push(new.ids[at].clone());
            c.names.push(new.names[at].clone());
            c.countries.push(new.countries[at].clone());
            c.change_minutes.push(new.change_minutes[at]);
            c.check_in_minutes.push(new.check_in_minutes[at]);
        }
    }
    packed_stations::code_new(m, c, old_count, &instead, &gone, old);
}
