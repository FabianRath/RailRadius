//! One of many candidates, each with the same few traits (such as how long ago it was used): how likely each is
//! follows from weights of its traits, learned as the choices are told. Cheap where many are likely alike.
use super::coder::{Bits, Model};

const FIRST_STEP: f32 = 0.35;
const LEAST_STEP: f32 = 0.015;

pub const TRAIT_BITS: u32 = 15;
/// By how much to shift a hash of 32 bits for a trait. Fewer bits than a trait may have: more of the weights stay in
/// the processor's cache.
pub const HASHED: u32 = 32 - 13;

/// Weights of traits. A trait is a number below 2^TRAIT_BITS of the caller's; each place of a trait has weights of its
/// own.
pub struct Choice<const TRAITS: usize> {
    weights: Vec<Each>,
    steps: Vec<Each>, // how far each moves: the less, the more it was moved so far
    chances: Vec<f32>,
    sums: Vec<f32>,
}

/// A number for each value of a trait.
type Each = [f32; 1 << TRAIT_BITS];

/// 2^x of basic arithmetic only, near enough and alike on every machine.
fn power(x: f32) -> f32 {
    let x = x.clamp(-60.0, 60.0);
    let whole = (x + 64.0) as i32 - 64;
    let rest = x - whole as f32;
    let share = 1.0 + rest * (0.693_147_2 + rest * (0.240_226_5 + rest * (0.055_504_1 + rest * 0.009_618_1)));
    f32::from_bits(((whole + 127) as u32) << 23) * share
}

impl<const TRAITS: usize> Choice<TRAITS> {
    pub fn new() -> Self {
        Choice {
            weights: vec![[0.0; 1 << TRAIT_BITS]; TRAITS], steps: vec![
                [FIRST_STEP; 1 << TRAIT_BITS]; TRAITS
            ], chances: Vec::new(), sums: Vec::new()
        }
    }

    /// Tells which of the candidates (all: the traits of each in turn, of at least one) it is, and learns from it.
    pub fn choose<B: Bits>(&mut self, m: &mut Model<B>, all: &[u16], chosen: usize) -> usize {
        let all = all.as_chunks::<TRAITS>().0;
        let count = all.len();
        let Some(weights) = self.weights.as_mut_slice().as_mut_array::<TRAITS>() else { return 0 };
        let Some(steps) = self.steps.as_mut_slice().as_mut_array::<TRAITS>() else { return 0 };
        self.chances.clear();
        self.sums.clear();
        let mut best = f32::MIN;
        for traits in all {
            let mut score = 0.0;
            for i in 0..TRAITS { score += weights[i][usize::from(traits[i]) % (1 << TRAIT_BITS)]; }
            best = best.max(score);
            self.chances.push(score);
        }
        let mut sum = 0.0;
        for chance in &mut self.chances {
            *chance = power(*chance - best) + 1e-6;
            self.sums.push(sum);
            sum += *chance;
        }
        self.sums.push(sum);
        let (mut low, mut high) = (0, count);
        while high - low > 1 {
            let middle = (low + high) / 2;
            let share = (self.sums[middle] - self.sums[low]) / (self.sums[high] - self.sums[low]);
            if m.known_odds(u32::from(chosen < middle), share) == 1 { high = middle; } else { low = middle; }
        }
        for (i, traits) in all.iter().enumerate() {
            let error = f32::from(u8::from(i == low)) - self.chances[i] / sum;
            if error.abs() < 1e-3 { continue; }
            let shrink = error * error * (0.5 / (FIRST_STEP * FIRST_STEP));
            for i in 0..TRAITS {
                let place = usize::from(traits[i]) % (1 << TRAIT_BITS);
                let step = &mut steps[i][place];
                // As 1 / sqrt(1 + the squares of all errors), but without a root or a division
                *step -= *step * *step * *step * shrink;
                weights[i][place] += error * (*step + LEAST_STEP);
            }
        }
        low
    }
}
