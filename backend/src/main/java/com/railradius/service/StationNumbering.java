package com.railradius.service;

import com.railradius.dto.StationLabel;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A region's stations by the numbers of its names files of one version ({@link RegionNames}).
 *
 * @param bounds       of the region, where the packed places start from
 * @param firstNumbers per block of the files its first station's number, and the end
 * @param stations     by number, at the places the files have them
 */
record StationNumbering(String version, String region, double[] bounds, int[] firstNumbers,
                        List<StationLabel> stations, Map<String, Integer> numbers) {

    static final int NO_NUMBER = -1;

    static StationNumbering of(String version, String region, RegionNames.Built built) {
        Map<String, Integer> numbers = HashMap.newHashMap(built.stations().size());
        built.stations().forEach(station -> numbers.put(station.getId(), numbers.size()));
        return new StationNumbering(version, region, built.bounds(), built.firstNumbers(), built.stations(), numbers);
    }

    int numberOf(String stationId) {
        return numbers.getOrDefault(stationId, NO_NUMBER);
    }
}
