//! Where the stations are. Their places are points of the quick file's grid (`quick::places`), and a new one is coded
//! as seen from the stop before it: how far, in which direction from the line's, and which grid point of that patch of
//! ground.
use super::coder::{Bits, Model};
use super::{PLACE_KINDS, timetable::Timetable};

use crate::quick::places::{GRID_PER_DEGREE, grid_point};

/// Rows are latitudes and columns longitudes, both in grid points.
const DEGREE_M: f64 = 111_320.0;
const ROW_DEGREES: f64 = 1.0 / GRID_PER_DEGREE as f64;
const ROW_M: f64 = ROW_DEGREES * DEGREE_M;
pub const NONE: i32 = i32::MIN;
const HALF_ROWS: i64 = 90 * GRID_PER_DEGREE as i64;
const HALF_COLUMNS: i64 = 360 * GRID_PER_DEGREE as i64;

const HAS: usize = PLACE_KINDS;
const RING: usize = PLACE_KINDS + 1;
const SECTOR: usize = PLACE_KINDS + 2;

// The patches: rings around the stop before, each this much wider than the one inside it, cut into sectors
const FIRST_RING_M: f64 = 16.0;
const RING_GROWTH: f64 = 1.189_207_115_002_721; // four rings double the distance
const RINGS: usize = 84;
const RING_BITS: u32 = 7;
const SECTOR_BITS: u32 = 6;
const SECTORS: usize = 1 << SECTOR_BITS;

/// The cosine of degrees, of basic arithmetic only.
#[inline(never)]
fn cosine(degrees: f64) -> f64 {
    let x = degrees * (std::f64::consts::PI / 180.0);
    let square = x * x;
    let (mut term, mut sum) = (1.0, 1.0);
    for i in 1..14 {
        term *= -square / f64::from((2 * i - 1) * 2 * i);
        sum += term;
    }
    sum
}

/// A row's metres per degree of longitude.
fn row_scale(row: i32) -> f64 {
    DEGREE_M * cosine(f64::from(row) * ROW_DEGREES)
}

/// A grid point's latitude and longitude.
pub fn degrees(row: i32, column: i32) -> (f64, f64) {
    (f64::from(row) * ROW_DEGREES, f64::from(column) * ROW_DEGREES)
}

#[derive(Clone, Copy, Default)]
pub struct Way {
    pub x: f64, // metres to the east
    pub y: f64, // to the north
    pub length: f64,
}

pub const NEAR: usize = 4;
// The squares of the table that finds the stations around another, about 22 km high
const CELL_ROWS: i32 = 13_000;
const CELLS: usize = 1 << 14;
const NOBODY: u32 = u32::MAX;

/// Up to four stations around another, the nearest first.
#[derive(Clone, Copy)]
pub struct Near {
    stations: [u32; NEAR],
    away: [f64; NEAR],
    count: usize,
}

impl Near {
    pub fn all(&self) -> &[u32] {
        &self.stations[..self.count]
    }

    pub fn get(&self, place: usize) -> Option<usize> {
        self.all().get(place).map(|&station| station as usize)
    }

    #[inline(never)]
    pub fn add(&mut self, station: u32, away: f64) {
        // Of two equally near ones the smaller number first
        let mut place = self.count;
        while place > 0 && (away, station) < (self.away[place - 1], self.stations[place - 1]) { place -= 1; }
        if place == NEAR { return; }
        self.count = (self.count + 1).min(NEAR);
        self.stations[place..self.count].rotate_right(1);
        self.away[place..self.count].rotate_right(1);
        (self.stations[place], self.away[place]) = (station, away);
    }
}

pub struct Places {
    rows: Vec<i32>, // NONE: without a place
    longitudes: Vec<f64>,
    scales: Vec<f64>, // each one's metres per degree of longitude
    rings: Vec<u8>, // how far each was from the stop before it when it was new
    ring_ends: Vec<f64>,
    directions: Vec<(f64, f64)>,
    last_placed: usize,
    // The shown stations: the last one of each square, and per station the one before it there
    cells: Vec<u32>,
    before: Vec<u32>,
}

impl Default for Places {
    fn default() -> Self {
        let mut end = FIRST_RING_M;
        let ring_ends = (0..RINGS).map(|_| { let this = end; end *= RING_GROWTH; this }).collect();
        // Sector i lies between i and i + 1; the middle one is straight on
        let directions = (0..=SECTORS).map(|i| {
            let angle = (i as f64 - 0.5) * 360.0 / SECTORS as f64 - 180.0;
            (cosine(angle), if angle < 0.0 { -cosine(angle + 90.0) } else { cosine(angle - 90.0) })
        }).collect();
        Places { rows: Vec::new(), longitudes: Vec::new(), scales: Vec::new(), rings: Vec::new(), ring_ends, directions,
            last_placed: usize::MAX, cells: Vec::new(), before: Vec::new() }
    }
}

impl Places {
    /// Takes over the places of the stations in the sequences.
    pub fn known(&mut self, c: &Timetable) {
        self.first(c, c.stations_in_sequences());
    }

    /// Takes over the places of the first stations.
    #[inline(never)]
    pub fn first(&mut self, c: &Timetable, stations: usize) {
        for station in 0..stations {
            let (row, column) = place_in(c, station);
            self.add(row, column, 0);
        }
    }

    fn add(&mut self, row: i32, column: i32, ring: usize) {
        if row != NONE { self.last_placed = self.rows.len(); }
        self.longitudes.push(if row == NONE { 0.0 } else { degrees(row, column).1 });
        self.scales.push(if row == NONE { 1.0 } else { row_scale(row) });
        self.rows.push(row);
        self.rings.push(ring as u8);
    }

    /// Codes where a station known before is now, as seen from where it was.
    #[inline(never)]
    pub fn moved<B: Bits>(&mut self, m: &mut Model<B>, c: &mut Timetable, station: usize) {
        let has = self.rows[station] != NONE;
        let truth = if B::UNPACKS { (NONE, NONE) } else { place_in(c, station) };
        let (row, column, _) =
            self.patch(m, truth.0, truth.1, if has { station } else { self.last_placed }, None, true);
        let (y, x) = degrees(row, column);
        (c.latitudes[station], c.longitudes[station]) = ((y as f32).to_bits(), (x as f32).to_bits());
        (self.rows[station], self.longitudes[station]) = (row, x);
    }

    /// The way from one station to another; None if one has no place.
    #[inline(never)]
    pub fn way(&self, from: u32, to: u32) -> Option<Way> {
        let (from, to) = (from as usize, to as usize);
        if self.rows[from] == NONE || self.rows[to] == NONE { return None; }
        let y = f64::from(self.rows[to] - self.rows[from]) * ROW_M;
        let x = (self.longitudes[to] - self.longitudes[from]) * self.scales[from];
        Some(Way { x, y, length: (x * x + y * y).sqrt() })
    }

    /// The stations in an order that keeps those of an area together, those without a place at the end: a number to
    /// sort by with the station in its lower half.
    pub fn by_area(&self) -> Vec<u64> {
        let mut order: Vec<u64> = (0..self.rows.len()).map(|station| {
            let row = self.rows[station];
            let up = (f64::from(row) * ROW_DEGREES + 90.0) / AREA_DEGREES;
            let right = (self.longitudes[station] + 180.0) / AREA_DEGREES;
            let area = if row == NONE { u64::from(u32::MAX) } else { along_curve(up as u32, right as u32) };
            area << 32 | station as u64
        }).collect();
        order.sort_unstable();
        order
    }

    /// Makes room for the station placed last among those shown.
    #[inline(never)]
    pub fn grow(&mut self) {
        if !self.cells.is_empty() { self.before.resize(self.rows.len(), NOBODY); }
    }

    /// From now on nearest answers this station too.
    pub fn show(&mut self, station: u32) {
        if self.cells.is_empty() {
            self.cells = vec![NOBODY; CELLS];
            self.before = vec![NOBODY; self.rows.len()];
        }
        let row = self.rows[station as usize];
        if row == NONE { return; }
        let last = &mut self.cells[cell(row / CELL_ROWS, across(self.longitudes[station as usize]))];
        self.before[station as usize] = *last;
        *last = station;
    }

    /// The shown stations nearest to this one.
    #[inline(never)]
    pub fn nearest(&self, station: u32) -> Near {
        let mut near = Near { stations: [0; NEAR], away: [0.0; NEAR], count: 0 };
        let row = self.rows[station as usize];
        if row == NONE || self.cells.is_empty() { return near; }
        let (up, right) = (row / CELL_ROWS, across(self.longitudes[station as usize]));
        let scale = self.scales[station as usize];
        for reach in [1, 3, 9, 27] {
            near.count = 0;
            for up in up - reach..=up + reach {
                for right in right - reach..=right + reach {
                    let mut other = self.cells[cell(up, right)];
                    while other != NOBODY {
                        let at = other as usize;
                        // Another square may share the table's place
                        if self.rows[at] / CELL_ROWS == up && across(self.longitudes[at]) == right {
                            let y = f64::from(self.rows[at] - row) * ROW_M;
                            let x = (self.longitudes[at] - self.longitudes[station as usize]) * scale;
                            near.add(other, x * x + y * y);
                        }
                        other = self.before[at];
                    }
                }
            }
            if near.count == NEAR { break; }
        }
        near
    }

    /// Codes the place of the next station (its number is how many there are) and writes it into the columns.
    /// before, second: the two stops before it in its sequence; None at the sequence's start.
    #[inline(never)]
    pub fn place<B: Bits>(&mut self, m: &mut Model<B>, c: &mut Timetable, before: Option<u32>, second: Option<u32>) {
        let station = self.rows.len();
        if B::UNPACKS {
            c.latitudes.push(f32::NAN.to_bits());
            c.longitudes.push(f32::NAN.to_bits());
        }
        let (mut row, mut column) = if B::UNPACKS { (NONE, NONE) } else { place_in(c, station) };
        let has = m.decide(HAS, 1, u32::from(row != NONE), &[context!(before.is_some())], 0) == 1;
        let mut ring = 0;
        if has {
            if self.last_placed == usize::MAX {
                // The first one anywhere on Earth
                row = m.even(
                    i64::from(row).wrapping_add(HALF_ROWS) as u64,
                    2 * HALF_ROWS as u64,
                ) as i32 - HALF_ROWS as i32;
                column = m.even(i64::from(column).wrapping_add(HALF_COLUMNS) as u64, 2 * HALF_COLUMNS as u64) as i32
                    - HALF_COLUMNS as i32;
            } else {
                let base = before.map(|station| station as usize).filter(|&station| self.rows[station] != NONE);
                let way = base.and_then(|base| self.way(second?, base as u32)).filter(|way| way.length > 0.0);
                (row, column, ring) = self.patch(m, row, column, base.unwrap_or(self.last_placed), way, base.is_none());
            }
            let (y, x) = degrees(row, column);
            (c.latitudes[station], c.longitudes[station]) = ((y as f32).to_bits(), (x as f32).to_bits());
        }
        self.add(row, column, ring);
    }

    fn patch<B: Bits>(
        &self, m: &mut Model<B>, mut row: i32, mut column: i32, base: usize, way: Option<Way>, start: bool,
    )
            -> (i32, i32, usize) {
        let ahead = way.map_or((1.0, 0.0), |way| (way.x / way.length, way.y / way.length));
        let (mut ring, mut sector) = if B::UNPACKS { (0, 0) } else { self.ring_and_sector(row, column, base, ahead) };
        let known = if start { 200 } else { way.map_or(0, |way| 1 + self.ring_of(way.length)) };
        let before = u32::from(self.rings[base]);
        let contexts = [context!(start), context!(known), context!(known / 2, before / 2)];
        ring = m.symbol(RING, ring as u32, RING_BITS, &contexts, u32::from(start)) as usize;
        let straight = u32::from(way.is_some());
        let contexts = [context!(straight), context!(straight, ring / 2), context!(known / 2, ring / 2)];
        if ring > 0 { sector = m.symbol(SECTOR, sector as u32, SECTOR_BITS, &contexts, straight) as usize; }
        let patch = self.patch_at(base, ahead, ring.min(RINGS - 1), sector);
        (row, column) = patch.point(m, row, column);
        (row, column, ring)
    }

    /// In which ring and sector a grid point lies; packing only.
    fn ring_and_sector(&self, row: i32, column: i32, base: usize, ahead: (f64, f64)) -> (usize, usize) {
        let y = f64::from(row - self.rows[base]) * ROW_M;
        let x = (f64::from(column) * ROW_DEGREES - self.longitudes[base]) * row_scale(row);
        let ring = self.ring_of((x * x + y * y).sqrt()) as i32;
        let turn = (y * ahead.0 - x * ahead.1).atan2(x * ahead.0 + y * ahead.1) / std::f64::consts::TAU + 0.5;
        let sector = (turn * SECTORS as f64 + 0.5) as usize % SECTORS;
        // At a patch's edge the float arithmetic may say its neighbour
        [0, 1, SECTORS - 1].into_iter().flat_map(|turn| [0, 1, -1].map(|out| (turn, out)))
            .map(|(turn, out)| ((ring + out).clamp(0, RINGS as i32 - 1) as usize, (sector + turn) % SECTORS))
            .find(|&(ring, sector)| self.patch_at(base, ahead, ring, sector).has(row, column))
            .expect("in a patch")
    }

    #[inline(never)]
    pub fn ring_of(&self, length: f64) -> u32 {
        let mut ring = 0;
        while ring < RINGS - 1 && length >= self.ring_ends[ring] { ring += 1; }
        ring as u32
    }

    #[inline(never)]
    fn patch_at(&self, base: usize, ahead: (f64, f64), ring: usize, sector: usize) -> Patch {
        let turned = |(along, left): (f64, f64)| (along * ahead.0 - left * ahead.1, along * ahead.1 + left * ahead.0);
        let row = self.rows[base];
        // How wide a degree is changes little and evenly from row to row
        let (below, here, above) = (row_scale(row - 1000), row_scale(row), row_scale(row + 1000));
        Patch {
            row,
            origin: self.longitudes[base] / ROW_DEGREES,
            scale: [here, (above - below) / 2000.0, (above + below - 2.0 * here) / 2e6],
            inner: if ring == 0 { 0.0 } else { self.ring_ends[ring - 1] },
            outer: self.ring_ends[ring],
            edges: [turned(self.directions[sector]), turned(self.directions[sector + 1])],
        }
    }
}

/// A piece of ground: between two circles around a station and two directions from it.
struct Patch {
    row: i32,
    origin: f64, // the station's longitude in columns
    scale: [f64; 3], // a row's metres per degree by how far it is from the station's
    inner: f64,
    outer: f64,
    edges: [(f64, f64); 2],
}

/// Rows are told in at most about so many blocks, then by the row in the block.
const BLOCKS: i32 = 48;

/// The next whole number from one up, as `ceil` but without a call where the processor has none.
#[inline(always)]
fn up(x: f64) -> i32 {
    let below = x as i32;
    below + i32::from(f64::from(below) < x)
}

impl Patch {
    /// The rows that may have points of the patch, counted from the station's.
    fn rows(&self) -> (i32, i32) {
        let [right, left] = self.edges;
        // The innermost ring is one patch
        let (mut low, mut high) = (-self.outer, self.outer);
        if self.inner > 0.0 {
            let ends = [right.1 * self.inner, right.1 * self.outer, left.1 * self.inner, left.1 * self.outer];
            (low, high) = (ends[0], ends[0]);
            for end in ends { (low, high) = (low.min(end), high.max(end)); }
            if (right.0 < 0.0) != (left.0 < 0.0) {
                if right.1 + left.1 > 0.0 { high = self.outer } else { low = -self.outer }
            }
        }
        ((low / ROW_M) as i32 - 1, (high / ROW_M) as i32 + 2)
    }

    /// The columns of a row in the patch: left of the hole in the middle and right of it, from and up to.
    #[inline(always)]
    fn columns(&self, above: i32) -> [(i32, i32); 2] {
        let y = f64::from(above) * ROW_M;
        let (mut from, mut to) = (f64::MIN, f64::MAX);
        if self.inner > 0.0 {
            // Left of the right edge: dx * y - dy * x >= 0, and right of the left one
            for (side, (dx, dy)) in [(1.0, self.edges[0]), (-1.0, self.edges[1])] {
                let bound = dx * y / dy;
                if side * dy > 0.0 { to = to.min(bound) } else if side * dy < 0.0 { from = from.max(bound) }
                else if side * dx * y < 0.0 { to = f64::MIN; }
            }
        }
        let across = |radius: f64| (radius * radius - y * y).max(0.0).sqrt();
        let (hole, end) = (across(self.inner), across(self.outer));
        let steps = f64::from(above);
        // Metres to a column in this row
        let column_m = (self.scale[0] + steps * (self.scale[1] + steps * self.scale[2])) * ROW_DEGREES;
        let span = |from: f64, to: f64| {
            if from < to { (up(from / column_m + self.origin), up(to / column_m + self.origin)) } else { (0, 0) }
        };
        [span(from.max(-end), to.min(-hole)), span(from.max(hole), to.min(end))]
    }

    fn count(&self, above: i32) -> u64 {
        self.columns(above).iter().map(|(from, to)| (to - from) as u64).sum()
    }

    /// Whether the grid point is in it; packing only.
    fn has(&self, row: i32, column: i32) -> bool {
        let (low, high) = self.rows();
        (low..high).contains(&(row - self.row)) && self.columns(row - self.row).iter().any(
            |&(from, to)| (from..to).contains(&column)
        )
    }

    /// Codes one of its points, all as likely: a block of rows by the points of its middle row, the row, the column.
    #[inline(never)]
    fn point<B: Bits>(&self, m: &mut Model<B>, row: i32, column: i32) -> (i32, i32) {
        let (low, high) = self.rows();
        let block = (high - low - 1) / BLOCKS + 1;
        let sums = |m: &mut Model<B>, count: i32, place: i32, points: &dyn Fn(i32) -> u64| {
            let mut sum = 0;
            m.sums.clear();
            m.sums.push(0);
            for i in 0..count { sum += points(i); m.sums.push(sum); }
            m.split(place as usize) as i32
        };
        let place = row.wrapping_sub(self.row + low);
        let blocks = (high - low - 1) / block + 1;
        // One more, as a block without points in its middle may have some at its edge
        let first = low + block * sums(
            m,
            blocks,
            place / block,
            &|i| 1 + self.count(low + i * block + block / 2) * block as u64,
        );
        let above = first + sums(m, block, place % block, &|i| self.count(first + i));
        let [one, other] = self.columns(above);
        let points = (one.1 - one.0) as u64;
        let index = if (one.0..one.1).contains(&column) {
            (column - one.0) as u64
        } else { points.wrapping_add(column.wrapping_sub(other.0) as u64) };
        let index = m.even(index, self.count(above).max(1));
        (self.row + above, if index < points { one.0 + index as i32 } else { other.0 + (index - points) as i32 })
    }
}

/// A station's grid point as the timetable has it.
pub fn place_in(c: &Timetable, station: usize) -> (i32, i32) {
    let (y, x) = (f32::from_bits(c.latitudes[station]), f32::from_bits(c.longitudes[station]));
    if y.is_nan() || x.is_nan() { (NONE, NONE) } else { (grid_point(y), grid_point(x)) }
}

fn cell(up: i32, right: i32) -> usize {
    (up.wrapping_mul(331) ^ right) as usize % CELLS
}

fn across(longitude: f64) -> i32 {
    (longitude * (1.0 / 0.3) + 1000.0) as i32
}

const AREA_DEGREES: f64 = 2.0;

/// An area's place on a curve that fills the plane and never jumps (Hilbert's).
fn along_curve(mut up: u32, mut right: u32) -> u64 {
    const SIDE: u32 = 1 << 8;
    let (mut at, mut half) = (0, SIDE / 2);
    while half > 0 {
        let (above, beside) = (u32::from(up & half > 0), u32::from(right & half > 0));
        at += half * half * (3 * beside ^ above);
        if above == 0 {
            if beside == 1 { (up, right) = (SIDE - 1 - up, SIDE - 1 - right); }
            (up, right) = (right, up);
        }
        half /= 2;
    }
    u64::from(at)
}
