//! The stations' places, moved to a grid of 2^-16 degrees: a station moves by up to 1.2 m, and a grid point is a float
//! exactly. Each coordinate is told as the difference to the last station's that has one, plus one; 0 where there is
//! none.

use super::{Numbers, raw, zigzag};
use crate::blocks::{BlockReader, BlockWriter, VarInts, unzigzag};

pub(crate) const GRID_PER_DEGREE: f32 = 65_536.0;

/// The grid point of a coordinate, which must have one.
pub(crate) fn grid_point(degrees: f32) -> i32 {
    (degrees * GRID_PER_DEGREE).round() as i32
}

/// The coordinate as the unpacked file has it: moved to the grid, NaN as it is.
pub(crate) fn on_grid(degrees: f32) -> f32 {
    if degrees.is_nan() { degrees } else { grid_point(degrees) as f32 / GRID_PER_DEGREE }
}

pub(super) fn pack(latitudes: &[u8], longitudes: &[u8], out: &mut BlockWriter) {
    for planes in [latitudes, longitudes] {
        let stations = planes.len() / 4;
        let (mut codes, mut before) = (Numbers::default(), 0);
        for station in 0..stations {
            let degrees = f32::from_le_bytes(std::array::from_fn(|byte| planes[byte * stations + station]));
            if degrees.is_nan() {
                codes.put(0);
                continue;
            }
            let point = grid_point(degrees);
            codes.put(zigzag(point.wrapping_sub(before)) + 1);
            before = point;
        }
        out.bytes(&codes.0);
    }
}

pub(super) fn unpack(reader: &mut BlockReader, stations: usize, blocks: &mut [Vec<u8>]) -> Result<(), String> {
    for index in [raw::LATITUDES, raw::LONGITUDES] {
        let mut codes = VarInts::new(reader.bytes()?);
        // Each station's code takes a byte at least, so a damaged number of stations reserves no more than that
        if stations > codes.count() {
            return Err("Not a place for each station".to_string());
        }
        let mut planes = vec![0; 4 * stations];
        let mut before = 0i32;
        for station in 0..stations {
            let degrees = match codes.next()? {
                0 => f32::NAN,
                code => {
                    before = before.wrapping_add(unzigzag(code - 1));
                    before as f32 / GRID_PER_DEGREE
                }
            };
            for (byte, value) in degrees.to_le_bytes().into_iter().enumerate() {
                planes[byte * stations + station] = value;
            }
        }
        codes.check_all_read()?;
        blocks[index] = planes;
    }
    Ok(())
}
