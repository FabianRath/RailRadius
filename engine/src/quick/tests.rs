use super::*;

/// A browser timetable file as Java writes it: three stations, two stop sequences and four trips, one of them without
/// its last times, one with seconds, on days of two patterns. The first station lies at this latitude.
pub(crate) fn timetable(latitude: f32) -> Vec<u8> {
    let numbers = |list: &[u64]| {
        let mut all = Numbers::default();
        list.iter().for_each(|&number| all.put(number));
        all.0
    };
    let planes = |degrees: [f32; 3]| (0..4).flat_map(|byte| degrees.map(|value| value.to_le_bytes()[byte])).collect();
    let words = |list: &[u64]| list.iter().flat_map(|word| word.to_le_bytes()).collect();
    let blocks: [Vec<u8>; raw::COUNT] = [
        b"region test".to_vec(),
        numbers(&[0, 2, 2]),
        b"x:A\0B\0C\0".to_vec(),
        b"Ahof\0Bdorf\0\0".to_vec(),
        b"AT\0AT\0\0".to_vec(),
        planes([latitude, 48.5, f32::NAN]),
        planes([16.25, -73.75, f32::NAN]),
        b"c:Xdorf\0".to_vec(),
        numbers(&[2]),
        numbers(&[0, 1]),
        numbers(&[3, 2]),
        numbers(&[0, 3, 3, 1, 5]),
        numbers(&[0, 0, 2, 2]),
        numbers(&[0, 1, 41, 5, 41, 0, 0, 1, 2406, 0, 0, 1, 45, 1, 0, 0]),
        numbers(&[0, 0, 1, 0]),
        numbers(&[240, 1601, 6401, 0]),
        words(&[1 << 2 | 1 << 9]),
        words(&[1 << 1]),
        numbers(&[624, 0]),
        numbers(&[2, 0]),
        words(&[0x8000_0000_0000_000b, 5]),
        numbers(&[1]),
        vec![0, 0, 1, 0, 0, 0, 1, 0],
        vec![0, 1, 0, 2],
        numbers(&[3, 2]),
        vec![1, 2, 3],
        vec![0, 4, 0],
        numbers(&[6]),
        numbers(&[0]),
        numbers(&[20_500]),
    ];
    let mut out = BlockWriter::new(FORMAT_VERSION);
    for (index, block) in blocks.iter().enumerate() {
        if raw::LONGS.contains(&index) { out.longs(block) } else { out.bytes(block) }
    }
    out.finish()
}

fn with_checksum(mut file: Vec<u8>) -> Vec<u8> {
    if file.len() >= HEAD_BYTES {
        let checksum = checksum(&file[HEAD_BYTES..]);
        file[CHECKSUM].copy_from_slice(&checksum);
    }
    file
}

#[test]
fn a_quick_file_unpacks_to_the_file_it_was_made_of() {
    let file = timetable(48.25);
    assert_eq!(unpack(&pack(&file).unwrap()).unwrap(), file);
}

#[test]
fn a_station_off_the_grid_moves_onto_it() {
    let file = unpack(&pack(&timetable(48.200_01)).unwrap()).unwrap();
    let moved = (48.200_01f32 * 65_536.0).round() / 65_536.0;
    assert_eq!(file, timetable(moved));
}

#[test]
fn a_file_cut_short_or_changed_is_refused() {
    let quick = pack(&timetable(48.25)).unwrap();
    for length in 0..quick.len() {
        assert!(unpack(&quick[..length]).is_err(), "cut at {length}");
    }
    for at in (0..quick.len()).filter(|&at| !(16..40).contains(&at)) {
        let mut damaged = quick.clone();
        damaged[at] ^= 0x10;
        assert!(unpack(&damaged).is_err(), "changed at {at}");
    }
}

// Beyond the checksum, so that the reads behind it meet numbers that make no sense: an error or another timetable, but
// no panic and no endless loop
#[test]
fn damage_the_checksum_does_not_see_never_panics() {
    let quick = pack(&timetable(48.25)).unwrap();
    for at in HEAD_BYTES..quick.len() {
        for value in [0, 1, 2, 0x7f, 0x80, 0xff, quick[at].wrapping_add(1), quick[at] ^ 0x40] {
            let mut damaged = quick.clone();
            damaged[at] = value;
            if let Ok(file) = unpack(&with_checksum(damaged)) {
                let _ = data_file::read(&file);
            }
        }
    }
    for length in HEAD_BYTES..quick.len() {
        let _ = unpack(&with_checksum(quick[..length].to_vec()));
    }
}

#[test]
fn a_file_of_another_format_version_is_refused_by_its_head() {
    let mut old = timetable(48.25);
    old[4..8].copy_from_slice(&12i32.to_le_bytes());
    let refusal = Some("The file has format version 12, expected 13".to_string());
    assert_eq!(unpack(&old).err(), refusal);
    // As the engine before refuses the quick file
    assert_eq!(pack(&timetable(48.25)).unwrap()[4..8], 13i32.to_le_bytes());
}
