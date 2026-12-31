package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.service.DailyTrains.IndexPair;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What {@link LandscapeStore} makes the landscape of (#349, #464): the stations of Europe with a train and the
 * stretches of track between them, each with its trains per day.
 */
@Slf4j
record LandscapeNetwork(List<Peak> stations, List<Track> stretches) {

    // The box around Europe; leaves out Morocco, Israel and the Caucasus
    private static final double MIN_LAT = 36;
    private static final double MAX_LAT = 72;
    private static final double MIN_LON = -11;
    private static final double MAX_LON = 40;
    private static final int LEFT_OUT = -1;

    record Peak(String id, String name, double latitude, double longitude, double trainsPerDay) {}

    /** Track between two neighbouring stations, the trains of both directions together; points are [lon, lat] each. */
    record Track(double trainsPerDay, float[][] points) {}

    /** Routes every connection of the served graph on the caller's thread, which takes seconds on full data. */
    static LandscapeNetwork of(ServedGraph served, int todayEpochDay, TrackLines trackLines) {
        long startMs = System.currentTimeMillis();
        StationTable table = served.store().stations();
        DailyTrains trains = DailyTrains.of(served.store(), served.feeds(), todayEpochDay);
        List<Station> stations = new ArrayList<>();
        List<Peak> peaks = new ArrayList<>();
        int[] position = new int[table.size()];
        Arrays.fill(position, LEFT_OUT);
        for (int index = 0; index < position.length; index++) {
            Station station = served.station(table.id(index));
            if (trains.atStation()[index] == 0 || !isInEurope(station)) continue;
            position[index] = stations.size();
            stations.add(station);
            peaks.add(new Peak(station.getId(), station.getName(), station.getLatitude(), station.getLongitude(),
                    trains.atStation()[index]));
        }
        Map<IndexPair, Double> between = new HashMap<>();
        trains.between().forEach((pair, perDay) -> {
            int first = position[pair.first()];
            int second = position[pair.second()];
            if (first != LEFT_OUT && second != LEFT_OUT) between.put(IndexPair.of(first, second), perDay);
        });
        LandscapeNetwork network = new LandscapeNetwork(peaks, TrackTraffic.of(stations, between, trackLines));
        log.info("Landscape: {} stations, {} stretches in {} ms", peaks.size(), network.stretches().size(),
                System.currentTimeMillis() - startMs);
        return network;
    }

    private static boolean isInEurope(Station station) {
        return station != null && station.hasCoordinates()
                && station.getLatitude() > MIN_LAT && station.getLatitude() < MAX_LAT
                && station.getLongitude() > MIN_LON && station.getLongitude() < MAX_LON;
    }
}
