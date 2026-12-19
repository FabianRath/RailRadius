//! The search oracle as the browser engine writes it (Java's `SearchSnapshot` with `STORE_POSITIONS` or
//! `STATIONS_AND_TIMES`): every path of a search from every station as one sorted line, which the build check
//! compares with the server's (#10). Strict names each ride by its store positions; same result by where and when it
//! is boarded and left (#32).

use std::collections::BTreeMap;
use std::fmt::Write;

use crate::days::{Horizon, Mode, ServiceDays};
use crate::engine::Loaded;
use crate::search::{MAX_TRANSFERS, PathSummary, Ride, SearchResult, describe};
use crate::time::format_date;

// The API's defaults for a request without a transfer window
const MIN_TRANSFER_MINUTES: i32 = 0;
const MAX_TRANSFER_MINUTES: i32 = 180;
const RIDE_SEPARATOR: &str = " | ";

/// Today first, then one section per start, by ID, and transfer limit 0 to [`MAX_TRANSFERS`].
pub fn write(loaded: &mut Loaded, same_result: bool, mode: Mode, horizon: Horizon) -> Result<String, String> {
    let mut out = format!("# today {}\n", format_date(loaded.today));
    let mut start_ids: Vec<String> = loaded.stations.iter().map(|station| station.id.clone()).collect();
    start_ids.sort();
    start_ids.dedup();
    for start_id in &start_ids {
        for max_transfers in 0..=MAX_TRANSFERS {
            let _ = writeln!(out, "## {start_id} maxTransfers {max_transfers}");
            let mut search = loaded.start_search(start_id, max_transfers, MIN_TRANSFER_MINUTES, MAX_TRANSFER_MINUTES,
                                                 mode, horizon)?;
            while search.next_round(|_| {}) {}
            let result = search.result();
            loaded.give_back(search);
            let mut by_station: BTreeMap<String, (Option<usize>, Vec<PathSummary>)> = BTreeMap::new();
            result.for_each_station(|station, paths| {
                let id = station.map_or_else(|| start_id.clone(), |station| loaded.stations[station].id.clone());
                by_station.insert(id, (station, paths));
            });
            for (id, (station, paths)) in &by_station {
                for path in paths {
                    let line = line(&result, loaded, start_id, id, *station, path, same_result)?;
                    out.push_str(&line);
                    out.push('\n');
                }
            }
        }
    }
    Ok(out)
}

fn line(result: &SearchResult, loaded: &Loaded, start_id: &str, id: &str, station: Option<usize>,
        path: &PathSummary, same_result: bool) -> Result<String, String> {
    let rides = result.rides(station, path.transfers)?;
    let store = result.store();
    let rides_field = if same_result {
        let mut station_ids = vec![start_id.to_string()];
        for ride in &rides {
            for event in ride.board_event..ride.alight_event {
                station_ids.push(loaded.stations[store.station(event + 1)].id.clone());
            }
        }
        format!("{}\t{}", station_ids.join(" "), stations_and_times(loaded, result, &rides))
    } else {
        positions(&rides)
    };
    let mut line = format!("{id}\t{}\t{}\t{rides_field}\t{}", path.transfers, path.duration_minutes,
                           days(&result.running_days(&rides)));
    if path.estimated {
        line.push_str("\testimated");
    }
    Ok(line)
}

/// Each ride as trip, board event and alight event.
fn positions(rides: &[Ride]) -> String {
    rides
        .iter()
        .map(|ride| format!("{} {} {}", ride.trip, ride.board_event, ride.alight_event))
        .collect::<Vec<_>>()
        .join(RIDE_SEPARATOR)
}

/// Each ride as board station and departure, alight station and arrival: what it is, not which train.
fn stations_and_times(loaded: &Loaded, result: &SearchResult, rides: &[Ride]) -> String {
    let store = result.store();
    rides
        .iter()
        .map(|ride| {
            format!("{} {} {} {}", loaded.stations[store.station(ride.board_event)].id,
                    store.departure_seconds(ride.board_event), loaded.stations[store.station(ride.alight_event)].id,
                    store.arrival_seconds(ride.alight_event))
        })
        .collect::<Vec<_>>()
        .join(RIDE_SEPARATOR)
}

/// The day ranges and their label, such as "weekdays 1,2,3,4,5 of 20 days".
fn days(days: &ServiceDays) -> String {
    let label = describe(days).map_or_else(|| "-".to_string(), |(weekdays, day_count)| {
        let pattern = if weekdays.is_empty() {
            "none".to_string()
        } else {
            weekdays.iter().map(i32::to_string).collect::<Vec<_>>().join(",")
        };
        format!("weekdays {pattern} of {day_count} days")
    });
    format!("{}\t{label}", day_ranges(days))
}

/// The epoch days as ranges, such as "20458-20470,20475".
fn day_ranges(days: &ServiceDays) -> String {
    if days.is_every_day() {
        return "every day".to_string();
    }
    let epoch_days: Vec<i32> = days.epoch_days().collect();
    if epoch_days.is_empty() {
        return "none".to_string();
    }
    let mut ranges = Vec::new();
    let mut range_start = 0;
    for i in 1..=epoch_days.len() {
        if i < epoch_days.len() && epoch_days[i] == epoch_days[i - 1] + 1 {
            continue;
        }
        ranges.push(if range_start == i - 1 {
            epoch_days[range_start].to_string()
        } else {
            format!("{}-{}", epoch_days[range_start], epoch_days[i - 1])
        });
        range_start = i;
    }
    ranges.join(",")
}
