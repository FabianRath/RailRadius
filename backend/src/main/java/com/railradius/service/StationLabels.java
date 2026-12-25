package com.railradius.service;

import com.railradius.dto.StationLabel;
import com.railradius.model.Station;

import java.util.List;

/** The stations the map names (#96, #108). */
public final class StationLabels {

    private StationLabels() {
    }

    /** Every station with coordinates; its importance is its number of edges, so hubs win where names collide. */
    public static List<StationLabel> of(TransitGraph graph) {
        return graph.getAllStations().values().stream()
                .filter(StationLabels::has)
                .map(station -> new StationLabel(station.getId(), station.getName(), station.getCountry(),
                        station.getLatitude(), station.getLongitude(), graph.nextStationCount(station.getId())))
                .toList();
    }

    /** Whether the station has a label. */
    static boolean has(Station station) {
        return station.getLatitude() != null && station.getLongitude() != null;
    }
}
