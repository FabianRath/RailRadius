//! An adaptive binary coder for numbers and texts: every value is a few yes/no decisions, each predicted from what
//! followed the same contexts before, the predictions mixed by a small online-trained network. The same model code
//! writes and reads: [`Encoder`] writes the decisions it is given, [`Decoder`] answers the ones it reads.
//!
//! Only basic f32 arithmetic and tables made of it, which every machine rounds alike: the server writes natively what
//! the browser reads in WebAssembly.

/// One end of the coder: takes a decision and the probability that it is 1 (of 65,536), and answers the decision.
pub trait Bits {
    const DECODES: bool;
    fn bit(&mut self, bit: u32, one_of_65536: u32) -> u32;
}

pub struct Encoder {
    low: u32,
    high: u32,
    pub bytes: Vec<u8>,
}

impl Default for Encoder {
    fn default() -> Self {
        Encoder { low: 0, high: u32::MAX, bytes: Vec::new() }
    }
}

impl Encoder {
    /// The last bytes: enough to tell the final range from every other.
    pub fn finish(mut self) -> Vec<u8> {
        self.bytes.extend_from_slice(&self.high.to_be_bytes()[..2]);
        self.bytes
    }
}

impl Bits for Encoder {
    const DECODES: bool = false;

    #[inline(always)]
    fn bit(&mut self, bit: u32, one: u32) -> u32 {
        let middle = self.low + ((u64::from(self.high - self.low) * u64::from(one)) >> 16) as u32;
        if bit == 1 { self.high = middle } else { self.low = middle + 1 }
        while (self.low ^ self.high) >> 24 == 0 {
            self.bytes.push((self.high >> 24) as u8);
            self.low <<= 8;
            self.high = self.high << 8 | 0xff;
        }
        bit
    }
}

pub struct Decoder<'a> {
    low: u32,
    high: u32,
    value: u32,
    bytes: &'a [u8],
    at: usize,
}

impl<'a> Decoder<'a> {
    pub fn new(bytes: &'a [u8]) -> Self {
        let mut decoder = Decoder { low: 0, high: u32::MAX, value: 0, bytes, at: 0 };
        for _ in 0..4 {
            decoder.value = decoder.value << 8 | decoder.next_byte();
        }
        decoder
    }

    /// Zeros past the end: a cut file decodes to nonsense, which the checksum of the whole tells.
    fn next_byte(&mut self) -> u32 {
        self.at += 1;
        self.bytes.get(self.at - 1).map_or(0, |&byte| u32::from(byte))
    }
}

impl Bits for Decoder<'_> {
    const DECODES: bool = true;

    #[inline(always)]
    fn bit(&mut self, _: u32, one: u32) -> u32 {
        let middle = self.low + ((u64::from(self.high - self.low) * u64::from(one)) >> 16) as u32;
        let bit = u32::from(self.value <= middle);
        if bit == 1 { self.high = middle } else { self.low = middle + 1 }
        while (self.low ^ self.high) >> 24 == 0 {
            self.low <<= 8;
            self.high = self.high << 8 | 0xff;
            self.value = self.value << 8 | self.next_byte();
        }
        bit
    }
}

// No region's stations, sequences or weeks come near
const MOST_COUNT: usize = 1 << 22;

// How often a context must have been seen until its odds hardly move any more
const MOST_TIMES: u8 = 250;

/// How large the table of what followed the contexts is, as a power of two, for the largest regions and at least.
pub const MOST_LINE_BITS: u32 = 18;
pub const LEAST_LINE_BITS: u32 = 14;
const STRETCH_STEPS: usize = 4096;
// A sum of weighed inputs in steps of 1/128, from -16 to 16
const SQUASH_STEPS: usize = 4096;
const STEPS_PER_ONE: f32 = 128.0;
pub const MAX_CONTEXTS: usize = 16;
const LANES: usize = 4;
const GROUPS: usize = MAX_CONTEXTS / LANES;
// Weight sets a decision mixes with: by the caller's choice, and by how much is known
const SETS: usize = 2;
const SET_SIZE: usize = 1 << 12;
const REFINE_BITS: usize = 7;
const REFINE_STEPS: usize = 33;
const PLACES: usize = 64;
// The decisions that share a line of the table: a number's next three digits, or seven steps of its length. Half a line
// of the processor's cache: the smaller the table, the less the predictor waits for memory
const LINE: usize = 8;
const DIGITS: u32 = LINE.ilog2();
const NODES_IN_LINE: u32 = LINE as u32 - 1;

/// What followed a context at one decision: how likely a 1 is, how often it was seen, and the last seven decisions
/// after a leading 1. The first place of a line holds whose line it is instead.
#[derive(Clone, Copy)]
struct Seen {
    one: u16,
    times: u8,
    past: u8,
}

const UNSEEN: Seen = Seen { one: 32768, times: 0, past: 1 };

/// Eight places that lie in one line of the processor's cache.
#[derive(Clone, Copy)]
#[repr(align(32))]
struct Line([Seen; LINE]);

/// Where in the table each context's line begins, for so many fours of contexts.
struct Lines {
    groups: usize,
    at: [u32; MAX_CONTEXTS],
}

const NO_LINES: Lines = Lines { groups: 0, at: [0; MAX_CONTEXTS] };

type Four = [f32; LANES];
/// Four contexts' two inputs each: what followed, by how often it was seen, and what follows such a past.
type Group = [Four; 2];

/// The weights of a set; aligned so that those of the first eight contexts share a line of the cache.
#[derive(Clone, Copy)]
#[repr(align(64))]
struct Weights([Group; GROUPS]);

/// A table of a size the compiler knows: then a masked place in it needs no check.
type Fixed<T, const SIZE: usize> = Box<[T; SIZE]>;

fn fixed<T, const SIZE: usize>(all: Vec<T>) -> Fixed<T, SIZE> {
    all.into_boxed_slice().try_into().ok().expect("as many as the table has")
}

/// The predictor and the coder's end it works for. Every kind of number is a small number of the caller's.
pub struct Model<B: Bits> {
    pub end: B,
    /// How many more lines of the table may be looked up: damaged bytes must not keep a model going for ever.
    lookups_left: u64,
    lines: Vec<Line>, // a power of two, as many as line_bits says
    line_bits: u32,
    // How likely a 1 is after such a past, per kind and place of the context
    past_odds: Fixed<u16, { KINDS * MAX_CONTEXTS * 256 }>,
    stretch: Fixed<f32, STRETCH_STEPS>,
    squash: Fixed<f32, SQUASH_STEPS>,
    // By how often a place was seen: how far its odds move, of 32,768, and what they count
    rate: [i32; 256],
    confidence: [f32; 256],
    weights: Fixed<Weights, { SETS * SET_SIZE }>,
    set_steps: Fixed<u16, { SETS * SET_SIZE }>,
    refine: Fixed<u16, { KINDS * PLACES * (REFINE_STEPS + 1) }>,
    /// 0, then the shares of the choices of [`split`](Model::split), each with all before it added.
    pub sums: Vec<u64>,
    // How far a set of weights moves, by how often it did
    step_size: [f32; 1024],
}

/// e^x by its series, of basic arithmetic only.
fn exp(x: f64) -> f64 {
    let (mut term, mut sum) = (1.0, 1.0);
    let reduced = x / 1024.0;
    for i in 1..12 {
        term *= reduced / f64::from(i);
        sum += term;
    }
    (0..10).fold(sum, |power, _| power * power)
}

/// The natural logarithm by Newton's method on [`exp`].
fn ln(x: f64) -> f64 {
    (0..12).fold(0.0, |guess, _| guess + 2.0 * (x - exp(guess)) / (x + exp(guess)))
}

pub const KINDS: usize = 64;

#[inline(always)]
pub fn hash(a: u32, b: u32) -> u32 {
    let mixed = (a ^ b.rotate_left(16)).wrapping_mul(0x9E37_79B1) ^ b.wrapping_mul(0x85EB_CA6B);
    (mixed ^ mixed >> 15).wrapping_mul(0xC2B2_AE35)
}

/// A context and a number that also belongs to it: those near each other share a line of the table.
#[inline(always)]
pub fn among(context: u32, number: u32) -> (u32, u32) {
    (hash(context, number / (LINE as u32 - 1)), number % (LINE as u32 - 1))
}

/// A context of several numbers.
macro_rules! context {
    ($first:expr $(, $rest:expr)* $(,)?) => {{
        #[allow(unused_mut)]
        let mut hashed = $crate::updates::coder::hash(0x1234_5678, $first as u32);
        $(hashed = $crate::updates::coder::hash(hashed, $rest as u32);)*
        hashed
    }};
}

impl<B: Bits> Model<B> {
    /// With a table of so many lines, as a power of two: a small one is quicker to set up.
    pub fn with_lines(end: B, line_bits: u32) -> Self {
        let stretch: Vec<f32> = (0..STRETCH_STEPS)
            .map(|step| {
                let one = (step as f64 + 0.5) / STRETCH_STEPS as f64;
                ln(one / (1.0 - one)) as f32
            })
            .collect();
        let odds = |x: f64| 1.0 / (1.0 + exp(-x));
        let squash = (0..SQUASH_STEPS)
            .map(|step| odds((step as f64 - (SQUASH_STEPS / 2) as f64) / f64::from(STEPS_PER_ONE)) as f32)
            .collect();
        let steps: Vec<u16> = (0..REFINE_STEPS + 1)
            .map(|i| (65535.0 * odds(i as f64 - (REFINE_STEPS / 2) as f64)) as u16)
            .collect();
        // At first a past says what its ones and zeros say, the last ones more
        let pasts: Vec<u16> = (0..256u32)
            .map(|past| {
                let (mut ones, mut all) = (0.4, 0.8);
                for back in 0..past.max(1).ilog2() {
                    let weight = 1.0 / (1.0 + 0.3 * f64::from(back));
                    ones += weight * f64::from(past >> back & 1);
                    all += weight;
                }
                (ones / all * 65535.0) as u16
            })
            .collect();
        Model {
            end,
            lookups_left: u64::MAX,
            lines: vec![Line([UNSEEN; LINE]); 1 << line_bits],
            line_bits,
            past_odds: fixed(pasts.repeat(KINDS * MAX_CONTEXTS)),
            stretch: fixed(stretch),
            squash: fixed(squash),
            rate: std::array::from_fn(|times| (32768.0 / (times as f32 + 1.6)) as i32),
            confidence: std::array::from_fn(|times| times as f32 / (times as f32 + 0.4)),
            weights: fixed(vec![Weights([[[0.0; LANES]; 2]; GROUPS]); SETS * SET_SIZE]),
            set_steps: fixed(vec![0; SETS * SET_SIZE]),
            refine: fixed(steps.repeat(KINDS * PLACES)),
            sums: Vec::new(),
            step_size: std::array::from_fn(|steps| 0.002 + 0.02 / (1.0 + steps as f32 * 0.05)),
        }
    }

    /// Counts one lookup or one decision without one against what the model may still spend.
    #[inline(always)]
    fn spend(&mut self) {
        if B::DECODES {
            self.lookups_left = self.lookups_left.checked_sub(1).expect("The update is damaged");
        }
    }

    /// Panics once the model has looked its table up so often: damaged bytes must not keep it going for ever.
    pub fn give_up_after(&mut self, lookups: u64) {
        self.lookups_left = lookups;
    }

    /// Each context's line for a group of decisions: the one it has, or else the less used of two, emptied for it.
    /// Contexts are taken in fours: what is missing counts as one that is always the same.
    #[inline(never)]
    fn lines_of(&mut self, kind: usize, group: u32, contexts: &[u32]) -> Lines {
        self.spend();
        let mut found = [0u32; MAX_CONTEXTS];
        assert!(B::DECODES || contexts.len() <= MAX_CONTEXTS, "too many contexts");
        let groups = contexts.len().div_ceil(LANES).min(GROUPS);
        for (found, &context) in found.iter_mut().zip(contexts) { *found = context; }
        let seed = hash(group, kind as u32);
        for (i, found) in found.iter_mut().enumerate() {
            let hashed = (*found ^ seed.wrapping_add((i as u32).wrapping_mul(0x1F35_7BD1))).wrapping_mul(0x9E37_79B1);
            *found = (hashed ^ hashed >> 15).wrapping_mul(0xC2B2_AE35);
        }
        let (lines, bits) = (&mut self.lines[..], self.line_bits);
        for found in &mut found[..groups * LANES] {
            let first = (*found >> (32 - bits)) as usize & (lines.len() - 1);
            let check = *found as u16 | 1;
            let mut line = first;
            let one = lines[first].0[0];
            if one.one != check {
                line = first ^ 1;
                let other = lines[line].0[0];
                if other.one != check {
                    if one.times <= other.times { line = first; }
                    lines[line] = Line([UNSEEN; LINE]);
                    lines[line].0[0].one = check;
                    // What stays unused for long goes
                    let kept = &mut lines[line ^ 1].0[0].times;
                    *kept -= *kept / 4;
                }
            }
            let used = &mut lines[line].0[0].times;
            *used = used.saturating_add(1);
            *found = (line * LINE) as u32;
        }
        Lines { groups, at: found }
    }

    /// One decision. node: which decision of the value it is; contexts: what may predict it, hashed; choice: a small
    /// number (below 256) that picks a set of weights.
    #[inline(never)]
    pub fn decide(&mut self, kind: usize, node: u32, bit: u32, contexts: &[u32], choice: u32) -> u32 {
        let lines = self.lines_of(kind, node / NODES_IN_LINE, contexts);
        self.decide_on(kind, &lines, node % NODES_IN_LINE + 1, node.min(63), bit, choice)
    }

    /// One decision about a guess, such as whether a time is this one. Every context comes with its place in the line,
    /// below 7: guesses beside each other can share a line (see [`among`]). node: below 64.
    #[inline(never)]
    pub fn decide_among(&mut self, kind: usize, node: u32, bit: u32, contexts: &[(u32, u32)], choice: u32) -> u32 {
        let mut hashes = [0; MAX_CONTEXTS];
        for (hash, context) in hashes.iter_mut().zip(contexts) { *hash = context.0; }
        let mut lines = self.lines_of(kind, 0, &hashes[..contexts.len()]);
        for (line, context) in lines.at.iter_mut().zip(contexts) { *line += context.1; }
        self.decide_on(kind, &lines, 1, node, bit, choice)
    }

    /// One decision, at this place of each context's line; small_node (below 64) tells it from the
    /// kind's others.
    // A function of its own: a browser compiles a loop it is already in no better (V8 replaces code at calls only)
    #[inline(never)]
    #[allow(clippy::too_many_arguments)]
    fn decide_on(&mut self, kind: usize, lines: &Lines, at: u32, small_node: u32, bit: u32,
                 choice: u32) -> u32 {
        let groups = lines.groups.min(GROUPS);
        let mut inputs = [[[0f32; LANES]; 2]; GROUPS];
        let mut pasts = [[0usize; LANES]; GROUPS];
        let (mut met, mut often) = (0u32, 0u32);
        let (all, _) = lines.at.as_chunks::<LANES>();
        let table = &mut self.lines[..];
        for (g, four) in all[..groups].iter().enumerate() {
            // All of a four at once: stored one by one they would be slow to load as one vector
            let seen = four.map(|line| {
                let place = (line + at) as usize;
                table[place / LINE & (table.len() - 1)].0[place % LINE]
            });
            for lane in 0..LANES {
                pasts[g][lane] = (kind * MAX_CONTEXTS + g * LANES + lane) << 8 | usize::from(seen[lane].past);
                met |= u32::from(seen[lane].times > 0) << (g * LANES + lane);
                often |= u32::from(seen[lane].times > 3) << (g * LANES + lane);
            }
            let odds = |Seen {
                one,
                times,
                ..
            }: Seen| self.stretch[usize::from(one >> 4)] * self.confidence[usize::from(times)];
            let after =
                |past: usize| self.stretch[usize::from(self.past_odds[past % (KINDS * MAX_CONTEXTS * 256)] >> 4)];
            inputs[g] = [seen.map(odds), pasts[g].map(after)];
        }
        // The last contexts are the most special ones by convention: the last one that was met, and whether often
        let last_met = u32::BITS - met.leading_zeros();
        let known = last_met * 2 + (often << 1 >> last_met & 1);
        let node = kind * PLACES + small_node as usize;
        let sets = [
            hash(choice, node as u32) as usize % SET_SIZE,
            SET_SIZE + (kind * PLACES + known as usize) % SET_SIZE,
        ];
        let mut sums = [0f32; LANES];
        for set in sets {
            if self.set_steps[set] == 0 {
                self.weights[set].0[..groups].fill(
                    [[0.25 / (groups * LANES) as f32; LANES], [0.25 / (groups * LANES) as f32; LANES]]
                );
            }
            for (weights, inputs) in self.weights[set].0[..groups].iter().zip(&inputs[..groups]) {
                for lane in 0..LANES {
                    sums[lane] += weights[0][lane] * inputs[0][lane] + weights[1][lane] * inputs[1][lane];
                }
            }
        }
        // In steps of 1/128
        let mixed = (sums[0] + sums[1] + (sums[2] + sums[3])).clamp(-11.99, 11.99);
        let step = whole(mixed * STEPS_PER_ONE);
        let predicted = self.squash[(step + (SQUASH_STEPS / 2) as i32) as usize % SQUASH_STEPS];
        // What came of such predictions here before
        let step = (step + (REFINE_STEPS / 2 << REFINE_BITS) as i32) as usize;
        let share = step as i32 & ((1 << REFINE_BITS) - 1);
        let refine = (node % (KINDS * PLACES)) * (REFINE_STEPS + 1) + (step >> REFINE_BITS) % REFINE_STEPS;
        let [low, high] = [self.refine[refine], self.refine[refine + 1]].map(i32::from);
        let refined = ((low << REFINE_BITS) + (high - low) * share) >> REFINE_BITS;
        let one = ((whole(predicted * 65535.0) + refined) >> 1).clamp(24, 65536 - 24) as u32;

        let bit = self.end.bit(bit, one);

        let error = bit as f32 - predicted;
        for set in sets {
            let steps = usize::from(self.set_steps[set]);
            self.set_steps[set] = (steps + 1).min(1000) as u16;
            let step = error * self.step_size[steps % 1024];
            for (weights, inputs) in self.weights[set].0[..groups].iter_mut().zip(&inputs[..groups]) {
                for of in 0..2 { for lane in 0..LANES { weights[of][lane] += step * inputs[of][lane]; } }
            }
        }
        let target = bit as i32 * 65535;
        let nearer = &mut self.refine[refine + (share >> (REFINE_BITS - 1)) as usize];
        *nearer = (i32::from(*nearer) + ((target - i32::from(*nearer)) * 5 >> 8)) as u16;
        for (four, pasts) in all[..groups].iter().zip(pasts) {
            for (line, past) in four.iter().zip(pasts) {
                let place = (line + at) as usize;
                let seen = &mut table[place / LINE & (table.len() - 1)].0[place % LINE];
                let after = &mut self.past_odds[past % (KINDS * MAX_CONTEXTS * 256)];
                *after = (i32::from(*after) + ((target - i32::from(*after)) >> 6)) as u16;
                let one = i32::from(seen.one);
                seen.one = (one + ((target - one) * self.rate[usize::from(seen.times)] >> 15)) as u16;
                seen.times += u8::from(seen.times < MOST_TIMES);
                let past = u32::from(seen.past) << 1 | bit;
                seen.past = (past | past >> 1 & 128) as u8;
            }
        }
        bit
    }

    /// One decision whose chance to be 1 the caller knows.
    pub fn known_odds(&mut self, bit: u32, share: f32) -> u32 {
        self.spend();
        let one = ((share * 65536.0) as u32).clamp(8, 65536 - 8);
        self.end.bit(bit, one)
    }

    /// A number below count (below 2^47), each as likely as the others.
    pub fn even(&mut self, value: u64, count: u64) -> u64 {
        let (mut low, mut size) = (0, count);
        while size > 1 {
            let half = size / 2;
            let one = ((half << 16) / size) as u32;
            if self.end.bit(u32::from(value < low + half), one) == 1 { size = half } else { low += half; size -= half }
        }
        low
    }

    /// One of several, each as likely as its share of [`sums`](Model::sums) says: by halves of them.
    #[inline(never)]
    pub fn split(&mut self, place: usize) -> usize {
        let (mut low, mut high) = (0, self.sums.len() - 1);
        while high - low > 1 {
            let middle = (low + high) / 2;
            let one = ((self.sums[middle] - self.sums[low]) << 16) / (self.sums[high] - self.sums[low]).max(1);
            let one = one.clamp(8, 65536 - 8) as u32;
            let bit = self.end.bit(u32::from(place < middle), one);
            if bit == 1 { high = middle } else { low = middle }
        }
        low
    }

    /// A number: how many binary digits it has, then those after its first, the high ones first.
    #[inline(never)]
    pub fn number(&mut self, kind: usize, value: u32, contexts: &[u32], choice: u32) -> u32 {
        let value = value.wrapping_add(1); // so that 0 has a digit too; u32::MAX is not allowed
        let digits = if B::DECODES { 0 } else { 32 - value.leading_zeros() };
        let mut lines = self.lines_of(kind, 0, contexts);
        let mut length = 1;
        while self.decide_on(
            kind, &lines, (length - 1) % NODES_IN_LINE + 1, length.min(31), u32::from(length < digits), choice,
        ) == 1 {
            length += 1;
            if length % (LINE as u32 - 1) == 1 { lines = self.lines_of(kind, length / (LINE as u32 - 1), contexts); }
        }
        let mut read = 1;
        for done in 0..length - 1 {
            let digit = length - 2 - done;
            // Three digits share a line. The first nine by all before them, the later ones by their place alone
            if done % DIGITS == 0 {
                let before = if done < 9 { read } else { 0 };
                lines = self.lines_of(kind, 4 + (before << 10 | done << 5 | length), contexts);
            }
            let within = 1 << (done % DIGITS) | read & ((1 << (done % DIGITS)) - 1);
            let small_node = 32 + done.min(3) + 4 * (length - 2).min(7);
            read = read << 1 | self.decide_on(kind, &lines, within, small_node, value >> digit & 1, choice);
        }
        read - 1
    }

    /// A number of things to make room for, or a power of two of them: damaged bytes must not ask for all the memory.
    pub fn count(&mut self, kind: usize, value: usize, contexts: &[u32], choice: u32) -> usize {
        let count = self.number(kind, value as u32, contexts, choice) as usize;
        assert!(count <= MOST_COUNT, "The update is damaged");
        count
    }

    /// A number that may be below 0.
    pub fn signed(&mut self, kind: usize, value: i32, contexts: &[u32], choice: u32) -> i32 {
        let code = self.number(kind, (value << 1 ^ value >> 31) as u32, contexts, choice);
        (code >> 1) as i32 ^ -((code & 1) as i32)
    }

    /// The decisions from a tree's root to one of its leaves, a number with the highest bit set. Each inner node has
    /// the two next ones; seven nodes in a row share a line (see [`in_lines`]). way: the decisions, the first one
    /// highest, when writing.
    #[inline(never)]
    pub fn leaf(
        &mut self, kind: usize, nodes: &[[u32; 2]], way: u32, mut length: u32, contexts: &[u32], choice: u32,
    ) -> u32 {
        let mut node = 0;
        let mut lines = NO_LINES;
        let mut group = u32::MAX;
        while node >> 31 == 0 {
            if node / NODES_IN_LINE != group {
                group = node / NODES_IN_LINE;
                lines = self.lines_of(kind, group, contexts);
            }
            length = length.wrapping_sub(1);
            let at = node % NODES_IN_LINE + 1;
            let bit = self.decide_on(kind, &lines, at, node.min(63), way >> (length & 31) & 1, choice);
            node = nodes[node as usize][bit as usize];
        }
        node
    }

    /// One of 2^bits symbols that are no quantities, such as a letter.
    #[inline(never)]
    pub fn symbol(&mut self, kind: usize, value: u32, bits: u32, contexts: &[u32], choice: u32) -> u32 {
        let mut read = 1;
        let mut lines = NO_LINES;
        for done in 0..bits {
            if done % DIGITS == 0 { lines = self.lines_of(kind, read, contexts); }
            let within = 1 << (done % DIGITS) | read & ((1 << (done % DIGITS)) - 1);
            read = read << 1 | self.decide_on(kind, &lines, within, read.min(63),
                                              value >> (bits - 1 - done) & 1, choice);
        }
        read - (1 << bits)
    }
}

/// The tree with its nodes numbered so that those met one after another share a line: seven from a node down, then
/// the same from each node below them. Unused numbers stay between.
pub fn in_lines(tree: &[[u32; 2]]) -> Vec<[u32; 2]> {
    let mut nodes: Vec<[u32; 2]> = Vec::new();
    // A line's first node in the tree, and who names it: its new number times 2 plus which of the two
    let mut tops = vec![(0u32, u32::MAX)];
    let mut done = 0;
    while done < tops.len() {
        let first = nodes.len() as u32;
        let mut line = vec![tops[done]];
        let mut at = 0;
        while at < line.len() {
            let (node, from) = line[at];
            let number = first + at as u32;
            if from != u32::MAX { nodes[from as usize / 2][from as usize % 2] = number; }
            nodes.push(tree[node as usize]);
            for side in 0..2 {
                let next = tree[node as usize][side as usize];
                if next >> 31 == 1 { continue; }
                let below = (next, 2 * number + side);
                if line.len() < NODES_IN_LINE as usize { line.push(below) } else { tops.push(below) }
            }
            at += 1;
        }
        done += 1;
        if done < tops.len() { nodes.resize(first as usize + NODES_IN_LINE as usize, [u32::MAX; 2]); }
    }
    nodes
}

/// The nearest whole number of one below 2^22 either way: in this sum the last bits are the number's.
#[inline(always)]
fn whole(x: f32) -> i32 {
    (x + 12_582_912.0).to_bits() as i32 - 0x4B40_0000
}
