//! The stations' names, IDs, countries and change times: each station's right after another, predicted from the
//! stations around it that came before. Written to be small, as every visitor downloads it.
use super::STATION_KINDS;
use super::coder::{Bits, Model};
use super::timetable::{NO_TIME, Timetable};
use super::letters::{Alphabet, END, following, folded, is_letter, letters, sound, write_letter};
use super::places::{Near, Places};

const BYTE: usize = STATION_KINDS;
const COUNT: usize = STATION_KINDS + 1;
const ID: usize = STATION_KINDS + 2;
const NAME: usize = STATION_KINDS + 3;
const COUNTRY: usize = STATION_KINDS + 4; // and the feed after it
const NEW_WORD: usize = STATION_KINDS + 6; // a country or feed not seen yet, by letters
const MINUTES: usize = STATION_KINDS + 7; // and those with check-in after it
const LETTERS: usize = STATION_KINDS + 9;
const ID_SAME: usize = STATION_KINDS + 10;
const UNUSUAL: usize = STATION_KINDS + 11;
const CHANGED: usize = STATION_KINDS + 12;

pub fn code<B: Bits>(m: &mut Model<B>, c: &mut Timetable) {
    for block in &mut c.copied {
        text(m, BYTE, block);
    }
    unusual(m, c);
    let count = m.count(COUNT, c.ids.len(), &[0], 0);
    let mut places = Places::default();
    places.known(c);
    // Those that no train stops at
    for _ in c.stations_in_sequences()..count { places.place(m, c, None, None); }
    if B::UNPACKS {
        (c.ids, c.names, c.countries) = (vec![Vec::new(); count], vec![Vec::new(); count], vec![Vec::new(); count]);
        (c.change_minutes, c.check_in_minutes) = (vec![0; count], vec![0; count]);
    }
    let mut names = Letters::new(m, &c.names, |_| 0);
    let mut ids = Letters::new(m, &c.ids, feed_end);
    let (mut countries, mut feeds) = (Words::new(count), Words::new(count));
    let mut before = None;
    // Those of an area together, as they share the language and its words
    for station in places.by_area() {
        let i = station as u32 as usize;
        let mut near = places.nearest(i as u32);
        if near.all().is_empty() && let Some(before) = before { near.add(before, 0.0); }
        before = Some(i as u32);
        places.show(i as u32);
        self::station(m, c, i, &near, &mut names, &mut ids, &mut countries, &mut feeds);
    }
}

#[allow(clippy::too_many_arguments)]
#[inline(never)]
fn station<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, i: usize, near: &Near, names: &mut Letters, ids: &mut Letters,
    countries: &mut Words, feeds: &mut Words,
) {
    let country = countries.code(m, COUNTRY, i, &mut c.countries[i], near, 0);
    let mut feed_text = if B::UNPACKS { Vec::new() } else { c.ids[i][..feed_end(&c.ids[i])].to_vec() };
    let feed = feeds.code(m, COUNTRY + 1, i, &mut feed_text, near, country);
    name(m, names, i, near, country);
    id(m, ids, i, near, feeds, &names.texts[i], feed);
    if B::UNPACKS {
        for &letter in &names.texts[i] { write_letter(&mut c.names[i], letter); }
        for &letter in &ids.texts[i] { write_letter(&mut feed_text, letter); }
        c.ids[i] = feed_text;
    }
    minutes(m, MINUTES, &mut c.change_minutes, i, near.get(0), feed);
    minutes(m, MINUTES + 1, &mut c.check_in_minutes, i, near.get(0), feed);
}

/// The older stations as an update knows them before it tells the new ones: their countries, feeds, names and IDs.
struct Around {
    places: Places,
    names: Letters,
    ids: Letters,
    countries: Words,
    feeds: Words,
}

/// In an update: the names, IDs and what else is told of the new stations, those after the first `known`, and what
/// changed of those. `instead`: which station each new one takes the place of, or `u32::MAX`. `before`: the older
/// file's timetable; `c` has the new names when packing.
#[inline(never)]
pub fn code_new<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, known: usize, instead: &[u32], gone: &[bool], before: &Timetable,
) {
    let count = c.latitudes.len();
    if B::UNPACKS {
        c.ids.resize(count, Vec::new());
        c.names.resize(count, Vec::new());
        c.countries.resize(count, Vec::new());
        c.change_minutes.resize(count, 0);
        c.check_in_minutes.resize(count, 0);
    }
    let mut around = Around::of(m, c, known, gone, before);
    changes(m, c, known, gone, before, &mut around);
    let Around { places, names, ids, countries, feeds } = &mut around;
    for i in known..count {
        let mut near = places.nearest(i as u32);
        let from = instead[i - known];
        if from != u32::MAX {
            // Its likeliest model: the one it takes the place of
            near.add(from, -1.0);
        }
        places.show(i as u32);
        station(m, c, i, &near, names, ids, countries, feeds);
    }
}

impl Around {
    /// Tells the alphabets of the names and IDs still to come, and learns the older stations'.
    fn of<B: Bits>(m: &mut Model<B>, c: &Timetable, known: usize, gone: &[bool], before: &Timetable) -> Around {
        let count = c.latitudes.len();
        let mut places = Places::default();
        places.first(c, count);
        // The known ones' as they were until they are told
        let texts = before.names[..known].iter().chain(&c.names[known..]).map(|name| letters(name)).collect();
        let mut names = Letters { texts, alphabet: Alphabet::default() };
        let texts = c.ids.iter().map(|id| letters(&id[feed_end(id)..])).collect();
        let mut ids = Letters { texts, alphabet: Alphabet::default() };
        let mut told: Vec<Vec<u32>> = if B::UNPACKS { Vec::new() } else { names.texts[known..].to_vec() };
        if !B::UNPACKS {
            let renamed = (0..known).filter(|&i| !gone[i] && before.names[i] != c.names[i]);
            told.extend(renamed.map(|i| letters(&c.names[i])));
        }
        names.alphabet = Alphabet::code(m, LETTERS, &told);
        ids.alphabet = Alphabet::code(m, LETTERS, if B::UNPACKS { &[] } else { &ids.texts[known..] });
        let (mut countries, mut feeds) = (Words::new(count), Words::new(count));
        for i in 0..known {
            countries.know(i, &before.countries[i]);
            feeds.know(i, &before.ids[i][..feed_end(&before.ids[i])]);
            places.show(i as u32);
        }
        Around { places, names, ids, countries, feeds }
    }
}

/// What changed of the older stations that stay: name, country and the minutes of a change and of a check-in.
fn changes<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, known: usize, gone: &[bool], before: &Timetable, around: &mut Around,
) {
    // A name of its own for the older one of a station being renamed, which its new one is told after
    around.names.texts.push(Vec::new());
    let mut history = 0u32;
    for i in (0..known).filter(|&i| !gone[i]) {
        let differs = [
            c.names[i] != before.names[i],
            c.countries[i] != before.countries[i],
            c.change_minutes[i] != before.change_minutes[i],
            c.check_in_minutes[i] != before.check_in_minutes[i],
        ];
        let feed = u32::from(around.feeds.of[i]);
        // A feed renames or retimes many of its stations at once, and they follow each other by ID
        let contexts = [context!(feed), context!(history & 7), context!(feed, history & 1)];
        let any = m.decide(CHANGED, 0, u32::from(differs.contains(&true)), &contexts, 0);
        history = history << 1 | any;
        if any == 0 {
            continue;
        }
        let is = std::array::from_fn::<bool, 4, _>(|which| {
            let contexts = [context!(which), context!(which, feed)];
            m.decide(CHANGED, 1 + which as u32, u32::from(differs[which]), &contexts, 1) == 1
        });
        if is[0] {
            renamed(m, c, i, before, around);
        }
        let near = around.places.nearest(i as u32);
        if is[1] {
            around.countries.code(m, COUNTRY, i, &mut c.countries[i], &near, 1);
        }
        for (which, all) in [&mut c.change_minutes, &mut c.check_in_minutes].into_iter().enumerate() {
            if is[2 + which] {
                all[i] = m.symbol(MINUTES + which, all[i].into(), 8, &[0, context!(feed)], 1) as u8;
            }
        }
    }
}

/// A renamed station's new name, told with its older one as the likeliest model.
fn renamed<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, i: usize, before: &Timetable, around: &mut Around,
) {
    // The slot after all stations, which `changes` made
    let older = c.latitudes.len();
    around.names.texts[older] = letters(&before.names[i]);
    let mut near = around.places.nearest(i as u32);
    near.add(older as u32, -1.0);
    around.names.texts[i] = if B::UNPACKS { Vec::new() } else { letters(&c.names[i]) };
    name(m, &mut around.names, i, &near, around.countries.of[i].into());
    if B::UNPACKS {
        c.names[i].clear();
        for &letter in &around.names.texts[i] {
            write_letter(&mut c.names[i], letter);
        }
    }
}

/// The times that the models' profiles stand in for (`Timetable::even_out_profiles`): there are next to none, so they
/// are told simply, each trip as how far it is after the one before.
pub fn unusual<B: Bits>(m: &mut Model<B>, c: &mut Timetable) {
    let count = m.count(UNUSUAL, c.unusual.len(), &[0], 0);
    c.unusual.resize(count, (0, 0, 0));
    let mut before = 0;
    for (trip, place, time) in &mut c.unusual {
        *trip = before + m.number(UNUSUAL, trip.wrapping_sub(before), &[1], 1);
        before = *trip;
        *place = m.number(UNUSUAL, *place, &[2], 2);
        let has = m.decide(UNUSUAL, 0, u32::from(*time != NO_TIME), &[3], 3) == 1;
        *time = if has { m.signed(UNUSUAL, *time, &[4], 4) } else { NO_TIME };
    }
}

#[inline(never)]
fn minutes<B: Bits>(m: &mut Model<B>, kind: usize, all: &mut [u8], i: usize, near: Option<usize>, feed: u32) {
    let around = near.map_or(0, |near| u32::from(all[near]));
    let contexts = [0, context!(around), context!(feed, around), context!(feed)];
    let own = u32::from(all[i]);
    let usual = m.decide(kind, 0, u32::from(own == around), &contexts, 0) == 1;
    all[i] = if usual { around } else { m.symbol(kind, own, 8, &contexts, 0) } as u8;
}

/// A text of bytes, a 0 at its end.
#[inline(never)]
fn text<B: Bits>(m: &mut Model<B>, kind: usize, text: &mut Vec<u8>) {
    // The file's hash has zeros too, so its length goes first
    let length = if kind == BYTE { m.count(COUNT, text.len(), &[1], 0) } else { usize::MAX };
    let (mut before, mut second) = (0, 0);
    for i in 0..length {
        let contexts = [context!(before), context!(before, second)];
        let byte = m.symbol(kind, text.get(i).map_or(0, |&byte| u32::from(byte)), 8, &contexts, 0);
        if byte == 0 && kind != BYTE { break; }
        if B::UNPACKS { text.push(byte as u8); }
        (second, before) = (before, byte);
    }
}

/// After the colon.
fn feed_end(id: &[u8]) -> usize {
    id.iter().position(|&byte| byte == b':').map_or(0, |colon| colon + 1)
}

/// Few texts that come again and again, numbered as first met.
struct Words {
    known: Vec<Vec<u8>>,
    of: Vec<u8>, // each station's, once coded
}

impl Words {
    fn new(count: usize) -> Words {
        Words { known: Vec::new(), of: vec![0; count] }
    }

    fn know(&mut self, station: usize, word: &[u8]) {
        let number = self.known.iter().position(|known| known == word).unwrap_or_else(
            || { self.known.push(word.to_vec()); self.known.len() - 1 }
        );
        self.of[station] = number as u8;
    }

    #[inline(never)]
    fn code<B: Bits>(
        &mut self, m: &mut Model<B>, kind: usize, station: usize, word: &mut Vec<u8>, near: &Near, given: u32,
    ) -> u32 {
        let around = |place: usize| near.get(place).map_or(255, |near| u32::from(self.of[near]));
        let usual = around(0);
        let alike = near.all().iter().filter(|&&near| u32::from(self.of[near as usize]) == usual).count();
        let contexts =
            [context!(given), context!(usual, given), context!(usual, around(1), given), context!(usual, alike, given)];
        let own = if B::UNPACKS {
            0
        } else { self.known.iter().position(|known| known == word).unwrap_or(self.known.len()) as u32 };
        let mut number = usual;
        if m.decide(kind, 0, u32::from(own == usual), &contexts, 0) == 0 {
            number = m.symbol(kind, own, 7, &contexts, 1);
            if number as usize == self.known.len() {
                text(m, NEW_WORD, word);
                self.known.push(word.clone());
            }
        }
        if B::UNPACKS { *word = self.known.get(number as usize).cloned().unwrap_or_default(); }
        self.of[station] = number as u8;
        number
    }
}

/// The stations' names, or their IDs after the feed.
struct Letters {
    texts: Vec<Vec<u32>>,
    alphabet: Alphabet,
}

impl Letters {
    #[inline(never)]
    fn new<B: Bits>(m: &mut Model<B>, all: &[Vec<u8>], start: fn(&[u8]) -> usize) -> Letters {
        let texts = if B::UNPACKS {
            vec![Vec::new(); all.len()]
        } else { all.iter().map(|text| letters(&text[start(text)..])).collect() };
        Letters { alphabet: Alphabet::code(m, LETTERS, &texts), texts }
    }
}

#[inline(never)]
fn name<B: Bits>(m: &mut Model<B>, names: &mut Letters, i: usize, near: &Near, country: u32) {
    let mut text = std::mem::take(&mut names.texts[i]);
    // The hash of the word so far and its beginning's place
    let (mut word, mut word_start) = (0, 0);
    for at in 0.. {
        let back = |back: usize| if at >= back { text[at - back] } else { 0 };
        let two = context!(back(1), back(2));
        let three = context!(two, back(3));
        let mut shape = 0;
        for k in 1..6 { shape = shape * 4 + sound(back(k)); }
        // What follows in the names around where they have the same word so far
        let start = &text[word_start..at];
        let (mut guess, mut other, mut votes) = (0, 0, 0);
        for &near in near.all() {
            let next = following(&names.texts[near as usize], start, false);
            if next == 0 { continue; }
            if guess == 0 { guess = next }
            else if next != guess && other == 0 { other = next }
            votes += u32::from(next == guess);
        }
        let nearest = near.get(0).map_or(0, |near| following(&names.texts[near], &text[..at], true));
        let place = (at - word_start).min(7) as u32;
        let votes = votes.min(3);
        let contexts =
            [context!(country, place == 0), context!(country, two), context!(country, three), context!(word, country),
            context!(folded(back(1)), folded(back(2)), folded(back(3)), folded(back(4))),
            context!(guess, other, back(1)), context!(nearest, at.min(3)), context!(shape, back(1))];
        let letter = names.alphabet.letter(m, NAME, text.get(at).copied().unwrap_or(END), &contexts, 8 * votes + place);
        if letter == END { break; }
        if B::UNPACKS { text.push(letter); }
        word = context!(word, letter);
        if !is_letter(letter) { (word, word_start) = (0, at + 1); }
    }
    names.texts[i] = text;
}

#[inline(never)]
fn id<B: Bits>(m: &mut Model<B>, ids: &mut Letters, i: usize, near: &Near, feeds: &Words, name: &[u32], feed: u32) {
    let mut text = std::mem::take(&mut ids.texts[i]);
    // The two nearest stations of the feed
    let mut same = near.all().iter().filter(
        |&&near| u32::from(feeds.of[near as usize]) == feed
    ).map(|&near| &ids.texts[near as usize][..]);
    let (first, second) = (same.next().unwrap_or(&[]), same.next().unwrap_or(&[]));
    let (mut alike, mut alike2) = (!first.is_empty(), true);
    let mut in_name = 0; // the place in the name of the letters the ID took from it
    let mut sums = (0, 0); // of the digits so far, every other doubled: a check digit follows from it
    for at in 0.. {
        let own = text.get(at).copied().unwrap_or(END);
        let back = |back: usize| if at >= back { text[at - back] } else { 0 };
        let above = first.get(at).copied().unwrap_or(END);
        let above2 = second.get(at).copied().unwrap_or(END);
        let two = context!(feed, back(1), back(2));
        // While it is the first one's, one decision says that it goes on so
        let mut letter = above;
        if !alike || {
            let contexts = [
                context!(feed, at),
                context!(feed, above),
                context!(feed, at, above),
                context!(feed, at, above == above2, alike2),
                context!(two, above),
            ];
            m.decide(ID_SAME, 1, u32::from(own == above), &contexts, u32::from(alike2)) == 0
        } {
            let next = |ahead: usize| name.get(in_name + ahead).map_or(0, |&letter| folded(letter));
            let contexts = [context!(feed, at), context!(feed, at, back(1)), context!(two, back(3), back(4)),
                context!(feed, above, alike, at), context!(feed, above, above2, alike, alike2),
                context!(feed, next(0)), context!(feed, next(0), next(1)), context!(feed, at, sums.0 % 10)];
            letter = ids.alphabet.letter(m, ID, own, &contexts, 2 * u32::from(alike) + u32::from(alike2));
        }
        if letter == END { break; }
        alike &= letter == above;
        alike2 &= letter == above2;
        for step in 0..5 {
            if name.get(in_name + step).is_some_and(|&other| folded(other) == folded(letter)) {
                in_name += step + 1;
                break;
            }
        }
        let digit = letter.wrapping_sub(u32::from('0'));
        if digit < 10 { sums = (sums.1 + 2 * digit - if digit > 4 { 9 } else { 0 }, sums.0 + digit); }
        if B::UNPACKS { text.push(letter); }
    }
    ids.texts[i] = text;
}
