//! An update's stop sequences and their feeds: which of the older ones there are still, with the stations' numbers now,
//! and the new ones, each as stop sequences are told (`super::super::sequences`) once all the older ones are known.

use super::*;

pub(super) struct Sequences {
    /// How many sequences the older file leaves; the new ones are numbered after them.
    pub(super) known: usize,
    /// Each older sequence's number now.
    pub(super) now: Vec<u32>,
    /// Whether it has a station that is gone for good.
    pub(super) lost: Vec<bool>,
    /// Each of the newer file's sequences' number in the timetable of both; packing only.
    pub(super) new: Vec<u32>,
}

/// The older file's stop sequences, each once, with the stations' numbers now. Two that a station's successor made
/// alike become one; one with a station gone for good keeps the old numbers, and none of its trips stays.
pub(super) fn known<B: Bits>(c: &mut Timetable, old: &Timetable, new: &Timetable, stations: &Stations) -> Sequences {
    let Stations { now, numbers, .. } = stations;
    // The whole stops as the key: two sequences taken for one would give trips another's times
    let mut table: HashMap<Vec<u32>, u32> = HashMap::new();
    let mut lost: Vec<bool> = Vec::new();
    let sequence_now: Vec<u32> = old.sequences.iter().map(|stops| {
        let lost_one = stops.iter().any(|&stop| now[stop as usize] == NONE);
        let stops: Vec<u32> = stops.iter().map(|&stop| if lost_one { stop } else { now[stop as usize] }).collect();
        *table.entry(stops).or_insert_with_key(|stops| {
            c.sequences.push(stops.clone());
            lost.push(lost_one);
            c.sequences.len() as u32 - 1
        })
    }).collect();
    let known = c.sequences.len();
    let new_sequence = if B::UNPACKS {
        Vec::new()
    } else {
        new.sequences.iter().map(|stops| {
            let stops: Vec<u32> = stops.iter().map(|&stop| numbers.number_of[stop as usize]).collect();
            table.get(&stops).copied().unwrap_or(NONE)
        }).collect()
    };
    Sequences { known, now: sequence_now, lost, new: new_sequence }
}

/// The number each of the older file's feeds has now; answers how many feeds there are. A feed that is gone gets that
/// number.
pub(super) fn feeds<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, old: &Timetable, new: &Timetable, sequences: &Sequences,
) -> usize {
    let count = |feed: &[u16]| feed.iter().max().map_or(0, |&feed| usize::from(feed) + 1);
    let old_feeds = count(&old.sequence_feed);
    let feeds = m.count(FEED, count(&new.sequence_feed), &[1], 0);
    let mut feed_now = vec![feeds as u16; old_feeds];
    let mut old_feed = vec![0u16; sequences.known];
    for (i, &sequence) in sequences.now.iter().enumerate() {
        old_feed[sequence as usize] = old.sequence_feed[i];
    }
    let successors = if B::UNPACKS {
        Vec::new()
    } else {
        feeds_now(old_feeds, feeds, &old_feed, &sequences.new, &new.sequence_feed)
    };
    // Feeds keep their order, so each is mostly the one after the last one
    let mut expected = 0;
    for (feed, now) in feed_now.iter_mut().enumerate() {
        let most = successors.get(feed).copied().unwrap_or(0);
        let told = (expected + m.signed(FEED, most as i32 - expected, &[2], 1)).clamp(0, feeds as i32);
        *now = told as u16;
        if (told as usize) < feeds {
            expected = told + 1;
        }
    }
    c.sequence_feed = old_feed.iter().map(|&feed| feed_now[usize::from(feed)]).collect();
    feeds
}

/// Tells the sequences whose trips another feed has now, as a border line may; answers whether a trip stays on each.
pub(super) fn moved_feeds<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, new: &Timetable, sequences: &Sequences, trips: &OldTrips, kept: &[bool],
) -> Vec<bool> {
    let mut has_kept = vec![false; sequences.known];
    for (i, &kept) in kept.iter().enumerate() {
        has_kept[trips.sequence[i] as usize] |= kept;
    }
    // Of those the newer file still has; packing only
    let mut true_feed = Vec::new();
    if !B::UNPACKS {
        true_feed.clone_from(&c.sequence_feed);
        for (i, &sequence) in sequences.new.iter().enumerate() {
            if sequence != NONE {
                true_feed[sequence as usize] = new.sequence_feed[i];
            }
        }
    }
    for sequence in 0..sequences.known {
        let feed = c.sequence_feed[sequence];
        let moved = u32::from(!B::UNPACKS && true_feed[sequence] != feed);
        // Nearly none moves, and those that do are of few feeds
        if ask(m, FEED, 40, moved, &rows![(feed)], 0) == 1 {
            let truth = true_feed.get(sequence).map_or(0, |&feed| feed.into());
            c.sequence_feed[sequence] = m.symbol(FEED, truth, 8, &[3], 2) as u16;
        }
    }
    has_kept
}

/// The new stop sequences, feed by feed, those of a feed by their first stations as its known ones come to them, and
/// the stations that are new with them; answers how many stations the sequences have told.
pub(super) fn new_sequences<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, new: &Timetable, sequences: &mut Sequences, stations: &mut Stations,
    has_kept: &[bool], feeds: usize,
) -> usize {
    let mut of_feed = vec![Vec::new(); feeds + 1];
    for sequence in 0..sequences.known {
        of_feed[usize::from(c.sequence_feed[sequence])].push(sequence as u32);
    }
    let placed = stations.numbers.old_count + stations.instead.len();
    let order = if B::UNPACKS {
        vec![Vec::new(); feeds]
    } else {
        order_of_new(c, new, sequences, &mut stations.numbers, &of_feed[..feeds], placed)
    };
    let numbers = &stations.numbers;
    let mut met = vec![u32::MAX; placed];
    let mut teller = packed_sequences::Teller::default();
    teller.know(c, placed);
    for feed in 0..feeds {
        let count = m.number(FEED, order[feed].len() as u32, &[4], 3) as usize;
        if count == 0 {
            continue;
        }
        // Those still used first, as the others are what the new ones are like
        for wanted in [true, false] {
            for &sequence in of_feed[feed].iter().filter(|&&sequence| has_kept[sequence as usize] == wanted) {
                teller.learn(sequence, &c.sequences[sequence as usize]);
            }
        }
        if !of_feed[feed].is_empty() {
            teller.begin(feed as u16, reached(&of_feed[feed], &c.sequences, &mut met, feed as u32));
        }
        for i in 0..count {
            let truth: Vec<u32> = order[feed].get(i).map_or(Vec::new(), |&sequence| {
                let stops = &new.sequences[sequence as usize];
                stops.iter().map(|&stop| numbers.number_of[stop as usize]).collect()
            });
            let number = c.sequences.len();
            let stops = teller.tell(m, c, number, feed as u16, &truth);
            if let Some(&sequence) = order[feed].get(i) {
                sequences.new[sequence as usize] = number as u32;
            }
            c.sequences.push(stops);
            c.sequence_feed.push(feed as u16);
        }
    }
    teller.stations()
}

/// The stations these sequences stop at, in the order they come to them.
fn reached(of_feed: &[u32], sequences: &[Vec<u32>], met: &mut [u32], feed: u32) -> Vec<u32> {
    let mut reached = Vec::new();
    for &sequence in of_feed {
        for &stop in &sequences[sequence as usize] {
            if std::mem::replace(&mut met[stop as usize], feed) != feed {
                reached.push(stop);
            }
        }
    }
    reached
}

/// Per feed the newer file's new sequences in the order they are told in; numbers their new stations in the order
/// reached, then the newer file's other new ones. Packing only.
fn order_of_new(
    c: &mut Timetable, new: &Timetable, sequences: &Sequences, numbers: &mut Numbers, of_feed: &[Vec<u32>],
    placed: usize,
) -> Vec<Vec<u32>> {
    // The newer file's number of each station placed
    let mut back = vec![NONE; placed];
    for (at, &number) in numbers.number_of.iter().enumerate() {
        if number != NONE && (number as usize) < placed {
            back[number as usize] = at as u32;
        }
    }
    let mut met = vec![u32::MAX; placed];
    let order = of_feed.iter().enumerate().map(|(feed, known)| {
        let mut waiting: Vec<u32> = (0..new.sequences.len() as u32)
            .filter(|&i| sequences.new[i as usize] == NONE && usize::from(new.sequence_feed[i as usize]) == feed)
            .collect();
        // The newer file's stations are numbered by their IDs
        waiting.sort_by_key(|&i| &new.sequences[i as usize]);
        let known = reached(known, &c.sequences, &mut met, feed as u32);
        let from: Vec<u32> = known.into_iter().map(|stop| back[stop as usize]).collect();
        by_first_station(c, new, waiting, from, numbers)
    }).collect();
    for at in 0..new.ids.len() as u32 {
        if numbers.number_of[at as usize] == NONE {
            numbers.add(c, new, at);
        }
    }
    order
}

/// The waiting sequences by their first stations: the reached ones in turn, then the new ones their stops lead to.
fn by_first_station(
    c: &mut Timetable, new: &Timetable, mut waiting: Vec<u32>, mut reached: Vec<u32>, numbers: &mut Numbers,
) -> Vec<u32> {
    let first_stop = |sequence: u32| new.sequences[sequence as usize][0];
    let mut order = Vec::new();
    let mut is_reached: HashSet<u32> = reached.iter().copied().collect();
    let mut next = 0;
    while !waiting.is_empty() {
        if next == reached.len() {
            let first = first_stop(waiting[0]);
            is_reached.insert(first);
            reached.push(first);
        }
        let first = reached[next];
        let (here, rest): (Vec<u32>, Vec<u32>) = waiting.iter().partition(|&&i| first_stop(i) == first);
        waiting = rest;
        for sequence in here {
            for &stop in &new.sequences[sequence as usize] {
                if is_reached.insert(stop) {
                    reached.push(stop);
                }
                if numbers.number_of[stop as usize] == NONE {
                    numbers.add(c, new, stop);
                }
            }
            order.push(sequence);
        }
        next += 1;
    }
    order
}
