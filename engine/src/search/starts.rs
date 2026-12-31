//! Where a search starts: at one station, or at all of a city's at once (#423). No journey changes at one or ends there.

use super::common::{is_set, set};
use super::timetable::Timetable;

#[derive(Default)]
pub struct Starts {
    // By number, so that their departures come in the order of the timetable's list
    stations: Vec<usize>,
    // Bits: the same, by station
    among: Vec<u64>,
    // Where each one's departures end in the timetable's list
    departures_end: Vec<usize>,
}

impl Starts {
    fn new(mut stations: Vec<usize>, table: &Timetable) -> Starts {
        stations.sort_unstable();
        stations.dedup();
        let mut among = vec![0; table.station_count.div_ceil(64)];
        stations.iter().for_each(|&station| set(&mut among, station));
        let departures_end = stations.iter().map(|&station| table.departures.range(station).end).collect();
        Starts { stations, among, departures_end }
    }

    pub fn stations(&self) -> impl Iterator<Item = usize> {
        self.stations.iter().copied()
    }

    #[inline(always)]
    pub fn contains(&self, station: usize) -> bool {
        is_set(&self.among, station)
    }

    pub fn count(&self) -> usize {
        self.stations.len()
    }

    /// Which of them the departure at the position leaves, one of [`Timetable::first_departures`], counted from 0.
    #[inline(always)]
    pub fn of_departure(&self, position: usize) -> usize {
        self.departures_end.partition_point(|&end| end <= position)
    }
}

impl Timetable {
    /// The stations a search from the start begins at. A city is a start too, numbered on after the stations.
    pub fn starts(&self, start: usize) -> Starts {
        let stations = match start.checked_sub(self.station_count) {
            None => vec![start],
            Some(city) => self.cities[city].iter().map(|&station| station as usize).collect(),
        };
        Starts::new(stations, self)
    }

    /// Where the starts' departures are in the list, in its order.
    pub fn first_departures(&self, starts: &Starts) -> impl Iterator<Item = usize> {
        starts.stations().flat_map(|station| self.departures.range(station))
    }
}
