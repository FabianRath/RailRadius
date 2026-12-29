//! The loaded region's stations as the page reads them, in JSON.

use std::fmt::Write;

use crate::data_file::{self, Station};

const LATITUDE: &str = ",\"latitude\":";
const LONGITUDE: &str = ",\"longitude\":";
const NAME: &str = ",\"stopName\":";
const COUNTRY: &str = ",\"country\":";
// About what a station's JSON has beside its ID, name and country
const STATION_BYTES: usize = 106;

/// All stations as a JSON array, by number.
pub fn json(stations: &data_file::Stations) -> Result<String, String> {
    array(stations.text_bytes() + stations.len() * STATION_BYTES, stations.iter())
}

/// Of the stations, in about so many bytes.
fn array<'a>(bytes: usize, stations: impl Iterator<Item = Result<Station<'a>, String>>) -> Result<String, String> {
    let mut json = String::with_capacity(bytes);
    json.push('[');
    for station in stations {
        if json.len() > 1 {
            json.push(',');
        }
        station_json(&mut json, &station?);
    }
    json.push(']');
    Ok(json)
}

#[inline(never)]
fn station_json(json: &mut String, station: &Station) {
    json.push_str("{\"stopId\":");
    text(json, Some(&station.id));
    json.push_str(NAME);
    text(json, station.name);
    json.push_str(COUNTRY);
    text(json, station.country);
    json.push_str(LATITUDE);
    number(json, station.latitude);
    json.push_str(LONGITUDE);
    number(json, station.longitude);
    json.push('}');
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
        let (id, country) = (id.to_string(), name.map(|_| "AT"));
        Ok(Station { id, name, country, latitude, longitude: latitude.map(|_| 16.0) })
    }

    #[test]
    fn they_are_json_with_text_escaped() {
        let stations = [
            station("austria:1", Some("Wien \"Hbf\"\\\u{1}"), Some(48.18518412345)),
            station("x:2", None, None),
        ];
        assert_eq!(array(0, stations.into_iter()).unwrap(),
                   "[{\"stopId\":\"austria:1\",\"stopName\":\"Wien \\\"Hbf\\\"\\\\\\u0001\",\
                    \"country\":\"AT\",\"latitude\":48.18518412345,\
                    \"longitude\":16},\
                    {\"stopId\":\"x:2\",\"stopName\":null,\"country\":null,\"latitude\":null,\
                    \"longitude\":null}]");
    }
}
