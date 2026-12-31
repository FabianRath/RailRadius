package com.railradius.service;

import com.railradius.dto.StationLabel;

import java.util.List;

/**
 * A region's stations by the numbers of its names files of one version ({@link RegionNames}).
 *
 * @param bounds       of the region, where the packed places start from
 * @param firstNumbers per block of the files its first station's number, and the end
 * @param stations     by number, at the places the files have them
 */
record StationNumbering(String version, String region, double[] bounds, int[] firstNumbers,
                        List<StationLabel> stations, NumberedIds numberedIds) {

    static StationNumbering of(String version, String region, RegionNames.Built built) {
        NumberedIds ids = NumberedIds.of(built.stations().stream().map(StationLabel::getId).toList());
        return new StationNumbering(version, region, built.bounds(), built.firstNumbers(), built.stations(), ids);
    }

    int numberOf(String stationId) {
        return numberedIds.numberOf(stationId);
    }
}
