//! An update's stop sequences and their feeds.

use super::*;

pub(super) struct Sequences {
    /// How many sequences the older file leaves; the new ones are numbered after them.
    pub(super) known: usize,
    /// Each older sequence's number now.
    pub(super) now: Vec<u32>,
    /// Whether it has a station that is gone for good.
    pub(super) lost: Vec<bool>,
    /// Each of the new file's sequences' number in the timetable of both; packing only.
    pub(super) new: Vec<u32>,
}

/// The older file's stop sequences, each once, with the stations' numbers now.
pub(super) fn known<B: Bits>(c: &mut Timetable, old: &Timetable, new: &Timetable, stations: &Stations) -> Sequences {
    let Stations { now, numbers, .. } = stations;
    // Sequences known before, each once, with the stations' numbers now
    // The whole stops as the key: two sequences taken for one would give trips another's times
    let mut table: HashMap<Vec<u32>, u32> = HashMap::new();
    let mut lost: Vec<bool> = Vec::new(); // whether it has a station that is gone for good
    let sequence_now: Vec<u32> = old.sequences.iter().map(|stops| {
        let lost_one = stops.iter().any(|&stop| now[stop as usize] == NONE);
        let stops: Vec<u32> = stops.iter().map(|&stop| if lost_one { stop } else { now[stop as usize] }).collect();
        *table.entry(stops).or_insert_with_key(|stops| {
            c.sequences.push(stops.clone());
            lost.push(lost_one);
            c.sequences.len() as u32 - 1
        })
    }).collect();
    let known_sequences = c.sequences.len();
    let new_sequence: Vec<u32> = if B::UNPACKS { Vec::new() } else { new.sequences.iter().map(|stops| {
        let stops: Vec<u32> = stops.iter().map(|&stop| numbers.number_of[stop as usize]).collect();
        table.get(&stops).copied().unwrap_or(NONE)
    }).collect() };
    Sequences { known: known_sequences, now: sequence_now, lost, new: new_sequence }
}

/// The number each of the older file's feeds has now; answers how many feeds there are.
pub(super) fn feeds<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, old: &Timetable, new: &Timetable, sequences: &Sequences,
) -> usize {
    let Sequences { known: known_sequences, now: sequence_now, new: new_sequence, .. } = sequences;
    let known_sequences = *known_sequences;
    // The feeds' new numbers; those that are gone after them
    let old_feeds = old.sequence_feed.iter().max().map_or(0, |&feed| usize::from(feed) + 1);
    let new_feeds = new.sequence_feed.iter().max().map_or(0, |&feed| usize::from(feed) + 1);
    let feeds = m.count(FEED, new_feeds, &[1], 0);
    let mut feed_now = vec![feeds as u16; old_feeds];
    let mut old_feed = vec![0u16; known_sequences];
    for (i, &sequence) in sequence_now.iter().enumerate() { old_feed[sequence as usize] = old.sequence_feed[i]; }
    let successors =
        if B::UNPACKS { Vec::new() } else { feeds_now(old_feeds, feeds, &old_feed, &new_sequence, &new.sequence_feed) };
    let mut expected = 0;
    for feed in 0..old_feeds {
        let most = successors.get(feed).copied().unwrap_or(0);
        let told = (expected + m.signed(FEED, most as i32 - expected, &[2], 1)).clamp(0, feeds as i32);
        feed_now[feed] = told as u16;
        if (told as usize) < feeds { expected = told + 1; }
    }
    c.sequence_feed = old_feed.iter().map(|&feed| feed_now[usize::from(feed)]).collect();
    feeds
}

/// The sequences whose feed is another now; answers whether a trip stays on each.
pub(super) fn moved_feeds<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, new: &Timetable, sequences: &Sequences, trips: &OldTrips, kept: &[bool],
) -> Vec<bool> {
    let Sequences { known: known_sequences, new: new_sequence, .. } = sequences;
    let known_sequences = *known_sequences;
    // Sequences of another feed now
    let mut has_kept = vec![false; known_sequences];
    for i in 0..kept.len() { has_kept[trips.sequence[i] as usize] |= kept[i]; }
    let mut true_feed = Vec::new(); // of those the new file still has
    if !B::UNPACKS {
        true_feed.clone_from(&c.sequence_feed);
        for (i, &sequence) in new_sequence.iter().enumerate() {
            if sequence != NONE { true_feed[sequence as usize] = new.sequence_feed[i]; }
        }
    }
    for sequence in 0..known_sequences {
        let own = u32::from(!B::UNPACKS && true_feed[sequence] != c.sequence_feed[sequence]);
        if ask(m, FEED, 40, own, &rows![(c.sequence_feed[sequence])], 0) == 1 {
            c.sequence_feed[sequence] =
                m.symbol(FEED, true_feed.get(sequence).map_or(0, |&feed| feed.into()), 8, &[3], 2) as u16;
        }
    }
    has_kept
}

/// The new stop sequences, those of a feed by their first stations as its known ones come to them, and the stations
/// that are new with them; answers how many stations the sequences have told.
pub(super) fn new_sequences<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, new: &Timetable, sequences: &mut Sequences, stations: &mut Stations,
    has_kept: &[bool], feeds: usize,
) -> usize {
    let Sequences { known: known_sequences, new: new_sequence, .. } = sequences;
    let known_sequences = *known_sequences;
    let Stations { numbers, instead, .. } = stations;
    let old_count = numbers.old_count;
    // New sequences, those of a feed by their first stations as its known ones come to them
    let mut order: Vec<Vec<u32>> = vec![Vec::new(); feeds]; // the new file's numbers
    let of_feed: Vec<Vec<u32>> = {
        let mut all = vec![Vec::new(); feeds + 1];
        for sequence in 0..known_sequences { all[usize::from(c.sequence_feed[sequence])].push(sequence as u32); }
        all
    };
    let mut met = vec![u32::MAX; old_count + instead.len()];
    let mut reached_of = |feed: usize, sequences: &[Vec<u32>]| -> Vec<u32> {
        let mut reached = Vec::new();
        for &sequence in &of_feed[feed] { for &stop in &sequences[sequence as usize] {
            if std::mem::replace(&mut met[stop as usize], feed as u32) != feed as u32 { reached.push(stop); }
        } }
        reached
    };
    if !B::UNPACKS {
        for feed in 0..feeds {
            let mut waiting: Vec<u32> = (0..new.sequences.len() as u32).filter(
                |&i| new_sequence[i as usize] == NONE && usize::from(new.sequence_feed[i as usize]) == feed
            ).collect();
            // The new file's stations are numbered by their IDs
            waiting.sort_by_key(|&i| &new.sequences[i as usize]);
            let mut back = vec![NONE; old_count + instead.len()];
            for (at, &number) in numbers.number_of.iter().enumerate() {
                if number != NONE && (number as usize) < back.len() { back[number as usize] = at as u32; }
            }
            let mut reached: Vec<u32> =
                reached_of(feed, &c.sequences).into_iter().map(|stop| back[stop as usize]).collect();
            let mut is_reached: std::collections::HashSet<u32> = reached.iter().copied().collect();
            let mut next = 0;
            while !waiting.is_empty() {
                if next == reached.len() {
                    let first = new.sequences[waiting[0] as usize][0];
                    is_reached.insert(first);
                    reached.push(first);
                }
                let first = reached[next];
                let (here, rest): (Vec<u32>, Vec<u32>) =
                    waiting.iter().partition(|&&i| new.sequences[i as usize][0] == first);
                waiting = rest;
                for sequence in here {
                    for &stop in &new.sequences[sequence as usize] {
                        if is_reached.insert(stop) { reached.push(stop); }
                        if numbers.number_of[stop as usize] == NONE { numbers.add(c, new, stop); }
                    }
                    order[feed].push(sequence);
                }
                next += 1;
            }
        }
        for at in 0..new.ids.len() as u32 {
            if numbers.number_of[at as usize] == NONE { numbers.add(c, new, at); }
        }
    }
    met.fill(u32::MAX);
    let mut teller = packed_sequences::Teller::default();
    let placed = old_count + instead.len();
    teller.know(&c, placed);
    let mut reached_of = |feed: usize, sequences: &[Vec<u32>]| -> Vec<u32> {
        let mut reached = Vec::new();
        for &sequence in &of_feed[feed] { for &stop in &sequences[sequence as usize] {
            if std::mem::replace(&mut met[stop as usize], feed as u32) != feed as u32 { reached.push(stop); }
        } }
        reached
    };
    for feed in 0..feeds {
        let count = m.number(FEED, order[feed].len() as u32, &[4], 3) as usize;
        if count == 0 { continue; }
        // Those still used first, as the others are what the new ones are like
        for wanted in [true, false] {
            for &sequence in of_feed[feed].iter().filter(|&&sequence| has_kept[sequence as usize] == wanted) {
                teller.learn(sequence, &c.sequences[sequence as usize]);
            }
        }
        if !of_feed[feed].is_empty() { teller.begin(feed as u16, reached_of(feed, &c.sequences)); }
        for i in 0..count {
            let stops: Vec<u32> = order[feed].get(i).map_or(
                Vec::new(),
                |&sequence| new.sequences[sequence as usize].iter().map(
                    |&stop| numbers.number_of[stop as usize]
                ).collect(),
            );
            let number = c.sequences.len();
            let stops = teller.tell(m, c, number, feed as u16, &stops);
            if let Some(&sequence) = order[feed].get(i) { new_sequence[sequence as usize] = number as u32; }
            c.sequences.push(stops);
            c.sequence_feed.push(feed as u16);
        }
    }
    teller.stations()
}
