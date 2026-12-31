//! An update's stations: who stays, who took the place of those gone, where those that stay are now, and, once the
//! stop sequences are told, what is told of the new ones and what changed of the known ones.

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

/// What the newer file's new stations are numbered by while they are told.
pub(super) struct Numbers {
    pub(super) old_count: usize,
    /// Each of the newer file's stations' number in the timetable of both, `NONE` until it has one; packing only.
    pub(super) number_of: Vec<u32>,
    /// The newer file's stations that are new, in the order numbered.
    pub(super) added: Vec<u32>,
}

impl Numbers {
    /// The older stations that stay have their numbers.
    fn of_known(old_count: usize, truth: &Truth) -> Self {
        let mut number_of = vec![NONE; truth.new.ids.len()];
        for (i, &at) in truth.station.iter().enumerate() {
            if at != NONE {
                number_of[at as usize] = i as u32;
            }
        }
        Numbers { old_count, number_of, added: Vec::new() }
    }

    /// Numbers a new station of the newer file next; packing only.
    pub(super) fn add(&mut self, c: &mut Timetable, new: &Timetable, at: u32) {
        self.number_of[at as usize] = (self.old_count + self.added.len()) as u32;
        self.added.push(at);
        c.latitudes.push(new.latitudes[at as usize]);
        c.longitudes.push(new.longitudes[at as usize]);
    }
}

/// Who of the older file's stations stays, which station took the place of each one gone, and where those moved that
/// stay.
pub(super) fn stations<B: Bits>(m: &mut Model<B>, c: &mut Timetable, old: &Timetable, truth: &Truth) -> Stations {
    let mut places = Places::default();
    places.first(c, old.ids.len());
    let gone = who_is_gone(m, old, truth, &mut places);
    let mut numbers = Numbers::of_known(old.ids.len(), truth);
    let (now, instead) = successors(m, c, old, truth, &mut places, &gone, &mut numbers);
    moves(m, c, old, truth, &mut places, &gone);
    Stations { gone, now, instead, numbers }
}

fn feed_of(id: &[u8]) -> u32 {
    id.iter().take_while(|&&byte| byte != b':').fold(0, |hash, &byte| context!(hash, byte))
}

/// Which stations are not there any more. Shows the others to `places`.
fn who_is_gone<B: Bits>(m: &mut Model<B>, old: &Timetable, truth: &Truth, places: &mut Places) -> Vec<bool> {
    let mut history = 0u32;
    (0..old.ids.len())
        .map(|i| {
            let feed = feed_of(&old.ids[i]);
            // A feed that renumbers its stations does so for many after each other, as the IDs are sorted
            let contexts = rows![(feed), (history & 7), (feed, history & 3)];
            let stays = ask(m, STATION, 1, u32::from(truth.stays.get(i) == Some(&true)), &contexts, 0);
            history = history << 1 | (1 - stays);
            if stays == 1 {
                places.show(i as u32);
            }
            stays == 0
        })
        .collect()
}

/// What took the place of each gone station: nothing, a new station, or a known one near it. Answers each older
/// station's number now, and of each new one the one whose place it took.
fn successors<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, old: &Timetable, truth: &Truth, places: &mut Places, gone: &[bool],
    numbers: &mut Numbers,
) -> (Vec<u32>, Vec<u32>) {
    let old_count = old.ids.len();
    let mut now: Vec<u32> = (0..old_count as u32).collect();
    let mut instead: Vec<u32> = Vec::new();
    let mut before = 0u32;
    for i in (0..old_count).filter(|&i| gone[i]) {
        let near = places.nearest(i as u32);
        let successor = truth.successor.get(i).copied().unwrap_or(NONE);
        // 0: nothing, 1: a new station, else 2 plus its place among the nearest
        let answer = if successor == NONE {
            0
        } else if numbers.number_of[successor as usize] == NONE {
            1
        } else {
            let known = numbers.number_of[successor as usize];
            near.all().iter().position(|&other| other == known).map_or(0, |place| place as u32 + 2)
        };
        let feed = feed_of(&old.ids[i]);
        // Feeds differ in whether a gone station was renamed, merged or closed, and do the same for many in turn
        let contexts = [context!(1), context!(1, feed), context!(1, before), context!(1, feed, before)];
        before = m.symbol(STATION, answer, 3, &contexts, 1);
        now[i] = match before {
            0 => NONE,
            1 => {
                if !B::UNPACKS {
                    numbers.add(c, &truth.new, successor);
                }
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
    (now, instead)
}

/// Which of the stations that stay are elsewhere now, and where.
fn moves<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, old: &Timetable, truth: &Truth, places: &mut Places, gone: &[bool],
) {
    let staying = || (0..old.ids.len()).filter(|&i| !gone[i]);
    if !B::UNPACKS {
        for i in staying() {
            let at = truth.station[i] as usize;
            (c.latitudes[i], c.longitudes[i]) = (truth.new.latitudes[at], truth.new.longitudes[at]);
        }
    }
    let mut history = 0u32;
    for i in staying() {
        let moved = (c.latitudes[i], c.longitudes[i]) != (old.latitudes[i], old.longitudes[i]);
        let feed = feed_of(&old.ids[i]);
        // A feed that measured its stations anew did so for many of them
        let contexts = rows![(2, feed), (2, history & 7), (2, feed, history & 1)];
        let moved = ask(m, STATION, 2, moved.into(), &contexts, 2);
        history = history << 1 | moved;
        if moved == 1 {
            places.moved(m, c, i);
        }
    }
}

/// The stations no train stops at, then what else is told of the new ones and what changed of the known ones. `so_far`
/// is how many the stop sequences have placed.
pub(super) fn rest_of_stations<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, old: &Timetable, truth: &Truth, stations: &mut Stations, so_far: usize,
) {
    let new = &truth.new;
    let Stations { gone, instead, numbers, .. } = stations;
    let old_count = numbers.old_count;
    let mut places = Places::default();
    places.first(c, so_far);
    let rest = m.number(STATION, (c.latitudes.len() - so_far) as u32, &[3], 3);
    for _ in 0..rest {
        places.place(m, c, None, None);
    }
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
    packed_stations::code_new(m, c, old_count, instead, gone, old);
}
