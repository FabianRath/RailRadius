package com.railradius.service;

import com.railradius.dto.AdminLandscape;
import com.railradius.dto.AdminLandscape.StationPeak;
import com.railradius.model.Station;
import com.railradius.service.DailyTrains.StationPair;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Builds the admin panel's landscape (#349) from the served graph and keeps it until a load replaces the graph. */
@Service
@Slf4j
@RequiredArgsConstructor
public class AdminLandscapeView {

    // The box around Europe; leaves out Morocco, Israel and the Caucasus
    private static final double MIN_LAT = 36;
    private static final double MAX_LAT = 72;
    private static final double MIN_LON = -11;
    private static final double MAX_LON = 40;
    private static final int LEFT_OUT = -1;

    private final TransitGraph transitGraph;
    private final TrackLines trackLines;
    // Weak, as a replaced graph would otherwise stay in memory until the next request, which may never come
    private WeakReference<ServedGraph> builtFrom = new WeakReference<>(null);
    private AdminLandscape landscape;

    /** The first call for a graph routes every connection, about 10 s on the full data; calls meanwhile wait for it. */
    public synchronized AdminLandscape get() {
        ServedGraph served = transitGraph.served();
        if (builtFrom.get() != served) {
            landscape = build(served);
            builtFrom = new WeakReference<>(served);
        }
        return landscape;
    }

    private AdminLandscape build(ServedGraph served) {
        long startMs = System.currentTimeMillis();
        StationTable table = served.store().stations();
        DailyTrains trains = DailyTrains.of(served.store(), served.feeds());
        List<Station> stations = new ArrayList<>();
        List<StationPeak> peaks = new ArrayList<>();
        int[] position = new int[table.size()];
        Arrays.fill(position, LEFT_OUT);
        for (int index = 0; index < position.length; index++) {
            Station station = served.station(table.id(index));
            if (trains.atStation()[index] == 0 || !isInEurope(station)) continue;
            position[index] = stations.size();
            stations.add(station);
            peaks.add(new StationPeak(station.getId(), station.getName(), station.getLatitude(),
                    station.getLongitude(), trains.atStation()[index]));
        }
        Map<StationPair, Double> between = new HashMap<>();
        trains.between().forEach((pair, perDay) -> {
            int first = position[pair.first()];
            int second = position[pair.second()];
            if (first != LEFT_OUT && second != LEFT_OUT) between.put(StationPair.of(first, second), perDay);
        });
        AdminLandscape built = new AdminLandscape(peaks, TrackTraffic.of(stations, between, trackLines));
        log.info("Landscape: {} stations, {} stretches in {} ms", peaks.size(), built.getStretches().size(),
                System.currentTimeMillis() - startMs);
        return built;
    }

    private static boolean isInEurope(Station station) {
        return station != null && station.getLatitude() != null && station.getLongitude() != null
                && station.getLatitude() > MIN_LAT && station.getLatitude() < MAX_LAT
                && station.getLongitude() > MIN_LON && station.getLongitude() < MAX_LON;
    }
}
