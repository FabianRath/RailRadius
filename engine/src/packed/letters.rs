//! Texts by letters: the ones they use, each with a code of yes/no decisions, the frequent ones with few.
use std::cmp::Reverse;
use std::collections::{BTreeMap, BinaryHeap};

use super::coder::{Bits, Model, in_lines};

pub const END: u32 = 0;

/// A prefix code of the letters of some texts, their END among them.
#[derive(Default)]
pub struct Alphabet {
    // The code's tree: each inner node's two next ones; a leaf is a letter plus LEAF, NONE an end that no code has
    nodes: Vec<[u32; 2]>,
    codes: BTreeMap<u32, (u32, u32)>, // each letter's code and its length; packing only
}

const LEAF: u32 = 1 << 31;
const NONE: u32 = LEAF | END;

impl Alphabet {
    /// Codes the alphabet itself; texts: what it is for, when packing.
    #[inline(never)]
    pub fn code<B: Bits>(m: &mut Model<B>, kind: usize, texts: &[Vec<u32>]) -> Alphabet {
        // Each letter with its code's length above it
        let mut letters: Vec<u64> = if B::UNPACKS { Vec::new() } else { code_lengths(texts) };
        let count = m.count(kind, letters.len(), &[1, 1], 0);
        letters.resize(count, 0);
        let (mut before, mut length) = (0, 0);
        for own in &mut letters {
            before += m.number(kind, (*own as u32).wrapping_sub(before), &[2, 2], 1);
            length = m.number(kind, (*own >> 32) as u32, &[3, context!(length)], 2);
            *own = u64::from(length) << 32 | u64::from(before);
        }
        // Canonical codes: the short ones first, those of one length by letter
        letters.sort_unstable();
        let mut alphabet = Alphabet { nodes: vec![[NONE; 2]], ..Default::default() };
        let (mut code, mut length_before) = (0u32, 0);
        for letter in letters {
            let (length, letter) = ((letter >> 32) as u32, letter as u32);
            assert!(length <= u32::BITS, "The packed file is damaged");
            code = code.wrapping_shl(length - length_before);
            length_before = length;
            let mut node = 0;
            for digit in (0..length).rev() {
                let bit = (code >> digit & 1) as usize;
                if digit == 0 { alphabet.nodes[node][bit] = LEAF | letter; break; }
                if alphabet.nodes[node][bit] == NONE {
                    alphabet.nodes[node][bit] = alphabet.nodes.len() as u32;
                    alphabet.nodes.push([NONE; 2]);
                }
                // Lengths that make no prefix code would make a loop of the tree
                assert!(alphabet.nodes[node][bit] & LEAF == 0, "The packed file is damaged");
                node = alphabet.nodes[node][bit] as usize;
            }
            if !B::UNPACKS { alphabet.codes.insert(letter, (code, length)); }
            code = code.wrapping_add(1);
        }
        alphabet.nodes = in_lines(&alphabet.nodes);
        alphabet
    }

    /// One letter of the texts the alphabet is for.
    pub fn letter<B: Bits>(&self, m: &mut Model<B>, kind: usize, letter: u32, contexts: &[u32], choice: u32) -> u32 {
        let (code, length) = if B::UNPACKS { (0, 0) } else { self.codes[&letter] };
        m.leaf(kind, &self.nodes, code, length, contexts, choice) & !LEAF
    }
}

/// How long each letter's code is, by Huffman's method; packing only.
fn code_lengths(texts: &[Vec<u32>]) -> Vec<u64> {
    let mut counts = BTreeMap::<u32, u32>::from([(END, texts.len() as u32)]);
    for &letter in texts.iter().flatten() { *counts.entry(letter).or_default() += 1; }
    let mut parents: Vec<usize> = vec![0; counts.len()];
    let mut heap: BinaryHeap<_> = counts.values().enumerate().map(|(i, &count)| Reverse((count, i))).collect();
    while heap.len() > 1 {
        let (Some(Reverse((a, i))), Some(Reverse((b, j)))) = (heap.pop(), heap.pop()) else { unreachable!() };
        let node = parents.len();
        parents.push(0);
        (parents[i], parents[j]) = (node, node);
        heap.push(Reverse((a + b, node)));
    }
    let root = parents.len() - 1;
    counts.keys().enumerate().map(|(i, &letter)| {
        let (mut at, mut length) = (i, 0u64);
        while at != root {
            at = parents[at];
            length += 1;
        }
        length.max(1) << 32 | u64::from(letter)
    }).collect()
}

pub fn letters(text: &[u8]) -> Vec<u32> {
    String::from_utf8_lossy(text).chars().map(u32::from).collect()
}

/// The letter's bytes in UTF-8.
pub fn write_letter(text: &mut Vec<u8>, letter: u32) {
    let last = |shift: u32| (letter >> shift & 63 | 0x80) as u8;
    match letter {
        0..0x80 => text.push(letter as u8),
        0x80..0x800 => text.extend([(letter >> 6 | 0xC0) as u8, last(0)]),
        0x800..0x10000 => text.extend([(letter >> 12 | 0xE0) as u8, last(6), last(0)]),
        _ => text.extend([(letter >> 18 | 0xF0) as u8, last(12), last(6), last(0)]),
    }
}

pub fn is_letter(letter: u32) -> bool {
    letter >= 0x80 || (letter as u8).is_ascii_alphanumeric()
}

/// The letter after the same start of a word in another text, plus 1: 1 at the text's end, 0 without one. Only at the
/// text's own start, if at_start.
#[inline(never)]
pub fn following(other: &[u32], start: &[u32], at_start: bool) -> u32 {
    for from in 0..other.len() {
        if from > 0 && at_start { break; }
        if from > 0 && is_letter(other[from - 1]) { continue; }
        if other[from..].starts_with(start) { return other.get(from + start.len()).map_or(1, |&next| next + 1); }
    }
    0
}

// The letters from À to ſ without their accents
const PLAIN: &[u8; 192] = b"aaaaaaaceeeeiiiidnooooo*ouuuuypsaaaaaaaceeeeiiiidnooooo/ouuuuypy\
aaaaaaccccccccddddeeeeeeeeeegggggggghhhhiiiiiiiiiiiijjkkkllllllllllnnnnnnnnnooooo\
ooorrrrrrssssssssttttttuuuuuuuuuuuuwwyyyzzzzzzs";

/// A letter without its accents and case, for the usual ones.
pub fn folded(letter: u32) -> u32 {
    match letter {
        0x41..=0x5A | 0x410..=0x42F => letter + 32,
        0xC0..=0x17F => u32::from(PLAIN[letter as usize - 0xC0]),
        _ => letter,
    }
}

/// 1 a vowel, 2 a consonant, 3 before the text, 0 anything else.
pub fn sound(letter: u32) -> u32 {
    match folded(letter) {
        0x61 | 0x65 | 0x69 | 0x6F | 0x75 | 0x79 | 0x430 | 0x435 | 0x438 | 0x43E | 0x443 | 0x44B | 0x44F => 1,
        0x61.. => 2,
        END => 3,
        _ => 0,
    }
}
