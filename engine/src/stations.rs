//! The loaded region's stations as JSON, and their numbers by ID.

use std::fmt::Write;

use crate::data_file::Station;

const LATITUDE: &str = ",\"latitude\":";
const LONGITUDE: &str = ",\"longitude\":";
const ID: &str = "{\"stopId\":\"";
const NAME: &str = ",\"stopName\":";
const COUNTRY: &str = ",\"country\":";
// About what a station's JSON has beside its ID, name and country
const HEAD_BYTES: usize = 104;

pub struct Stations {
    // Per station its JSON without the closing brace
    text: String,
    start: Vec<u32>,
    // The stations by the hash of their ID, in the first free slot from there on; more than half are free
    slots: Vec<u32>,
}

const FREE: u32 = u32::MAX;

impl Stations {
    /// Of so many stations with about so much text beside the coordinates.
    pub fn new<'a>(count: usize, text_bytes: usize, stations: impl Iterator<Item = Result<Station<'a>, String>>)
                   -> Result<Stations, String> {
        let text = String::with_capacity(text_bytes + count * HEAD_BYTES);
        let mut all = Stations { text, start: Vec::with_capacity(count + 1), slots: Vec::new() };
        for station in stations {
            all.start.push(all.text.len() as u32);
            head(&mut all.text, &station?);
        }
        all.start.push(all.text.len() as u32);
        all.text.shrink_to_fit();
        let mut slots = vec![FREE; (2 * count + 1).next_power_of_two()];
        for station in 0..count {
            let mut slot = first_slot(all.id(station), slots.len());
            while slots[slot] != FREE {
                slot = (slot + 1) % slots.len();
            }
            slots[slot] = station as u32;
        }
        all.slots = slots;
        Ok(all)
    }

    pub fn len(&self) -> usize {
        self.start.len() - 1
    }

    /// All stations as JSON, by number.
    pub fn all(&self) -> String {
        let mut json = String::with_capacity(self.text.len() + 2 * self.len() + 2);
        json.push('[');
        for station in 0..self.len() {
            if station > 0 {
                json.push(',');
            }
            json.push_str(self.head(station));
            json.push('}');
        }
        json.push(']');
        json
    }

    fn head(&self, station: usize) -> &str {
        &self.text[self.start[station] as usize..self.start[station + 1] as usize]
    }

    /// The station's ID as JSON text.
    pub fn id(&self, station: usize) -> &str {
        let head = &self.head(station)[ID.len()..];
        let end = head.bytes().enumerate().position(|(i, byte)| byte == b'"' && !escaped(head, i));
        &head[..end.expect("an ID ends")]
    }

    /// The first station with the ID.
    pub fn index_of(&self, id: &str) -> Option<usize> {
        let mut json = String::new();
        text(&mut json, Some(id));
        let id = &json[1..json.len() - 1];
        let first = first_slot(id, self.slots.len());
        let mut stations = self.slots[first..].iter().chain(&self.slots[..first]).take_while(|&&slot| slot != FREE);
        stations.find(|&&station| self.id(station as usize) == id).map(|&station| station as usize)
    }
}

/// Where in the slots, a power of two, an ID is looked for first (FNV-1a).
fn first_slot(id: &str, slots: usize) -> usize {
    let hash = id.bytes().fold(0x811c_9dc5u32, |hash, byte| (hash ^ u32::from(byte)).wrapping_mul(0x0100_0193));
    (hash ^ hash >> 15) as usize % slots
}

fn escaped(text: &str, at: usize) -> bool {
    text.as_bytes()[..at].iter().rev().take_while(|&&byte| byte == b'\\').count() % 2 == 1
}

#[inline(never)]
fn head(json: &mut String, station: &Station) {
    json.push_str("{\"stopId\":");
    text(json, Some(station.id));
    json.push_str(NAME);
    text(json, station.name);
    json.push_str(COUNTRY);
    text(json, station.country);
    json.push_str(LATITUDE);
    number(json, station.latitude);
    json.push_str(LONGITUDE);
    number(json, station.longitude);
}

fn number(json: &mut String, value: Option<f64>) {
    match value {
        Some(value) => {
            let _ = write!(json, "{value}");
        }
        None => json.push_str("null"),
    }
}

fn text(json: &mut String, value: Option<&str>) {
    let Some(value) = value else {
        json.push_str("null");
        return;
    };
    json.push('"');
    for c in value.chars() {
        match c {
            '"' | '\\' => {
                json.push('\\');
                json.push(c);
            }
            c if (c as u32) < 0x20 => {
                let _ = write!(json, "\\u{:04x}", c as u32);
            }
            c => json.push(c),
        }
    }
    json.push('"');
}

#[cfg(test)]
mod tests {
    use super::*;

    fn station<'a>(id: &'a str, name: Option<&'a str>, latitude: Option<f64>) -> Result<Station<'a>, String> {
        Ok(Station { id, name, country: name.map(|_| "AT"), latitude, longitude: latitude.map(|_| 16.0) })
    }

    #[test]
    fn they_are_json_with_text_escaped_and_found_by_id() {
        let stations = Stations::new(2, 0, [
            station("austria:1", Some("Wien \"Hbf\"\\\u{1}"), Some(48.18518412345)),
            station("x:2", None, None),
        ].into_iter()).unwrap();
        assert_eq!(stations.all(), "[{\"stopId\":\"austria:1\",\"stopName\":\"Wien \\\"Hbf\\\"\\\\\\u0001\",\
                                    \"country\":\"AT\",\"latitude\":48.18518412345,\"longitude\":16},\
                                    {\"stopId\":\"x:2\",\"stopName\":null,\"country\":null,\"latitude\":null,\
                                    \"longitude\":null}]");
        assert_eq!((stations.index_of("x:2"), stations.index_of("x:3")), (Some(1), None));
    }
}
