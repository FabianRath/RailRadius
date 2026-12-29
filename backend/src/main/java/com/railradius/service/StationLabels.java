package com.railradius.service;

import com.railradius.dto.StationLabel;
import com.railradius.model.Station;

import java.util.List;

/** The stations the map names (#96, #108). */
public final class StationLabels {

    private StationLabels() {
    }

    /** Every station with coordinates; its importance is its number of edges, so hubs win where names collide. */
    static List<StationLabel> of(ServedGraph served) {
        return served.stations().values().stream()
                .filter(Station::hasCoordinates)
                .map(station -> new StationLabel(station.getId(), station.getName(), station.getCountry(),
                        station.getLatitude(), station.getLongitude(),
                        served.store().nextStationCount(station.getId())))
                .toList();
    }
}
