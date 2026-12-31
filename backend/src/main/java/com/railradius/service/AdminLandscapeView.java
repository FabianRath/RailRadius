package com.railradius.service;

import com.railradius.dto.AdminLandscape;
import com.railradius.dto.AdminLandscape.StationPeak;
import com.railradius.model.Station;
import com.railradius.service.DailyTrains.IndexPair;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The landscape's stations and stretches of track with their trains per day (#349), built from the served graph and
 * kept until a load replaces it or the memory is needed: for {@link LandscapeStore} (#464) and the admin panel.
 */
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
    private SoftReference<AdminLandscape> landscape = new SoftReference<>(null);

    /** The first call for a graph routes every connection on its own thread; calls meanwhile wait for it. */
    public synchronized AdminLandscape get() {
        ServedGraph served = transitGraph.served();
        AdminLandscape kept = landscape.get();
        if (builtFrom.get() != served || kept == null) {
            kept = build(served);
            landscape = new SoftReference<>(kept);
            builtFrom = new WeakReference<>(served);
        }
        return kept;
    }

    private AdminLandscape build(ServedGraph served) {
        long startMs = System.currentTimeMillis();
        StationTable table = served.store().stations();
        DailyTrains trains = DailyTrains.of(served.store(), served.feeds(), transitGraph.todayEpochDay());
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
        Map<IndexPair, Double> between = new HashMap<>();
        trains.between().forEach((pair, perDay) -> {
            int first = position[pair.first()];
            int second = position[pair.second()];
            if (first != LEFT_OUT && second != LEFT_OUT) between.put(IndexPair.of(first, second), perDay);
        });
        AdminLandscape built = new AdminLandscape(peaks, TrackTraffic.of(stations, between, trackLines));
        log.info("Landscape: {} stations, {} stretches in {} ms", peaks.size(), built.getStretches().size(),
                System.currentTimeMillis() - startMs);
        return built;
    }

    private static boolean isInEurope(Station station) {
        return station != null && station.hasCoordinates()
                && station.getLatitude() > MIN_LAT && station.getLatitude() < MAX_LAT
                && station.getLongitude() > MIN_LON && station.getLongitude() < MAX_LON;
    }
}
