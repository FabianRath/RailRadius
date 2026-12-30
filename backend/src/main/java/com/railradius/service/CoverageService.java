package com.railradius.service;

import com.railradius.dto.Coverage;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

/**
 * The countries the loaded data covers in a mode: the home country of each feed with a trip the mode rides, until the
 * last of its trains has run (#401). A cross-border train's last stops abroad don't count, as only those few stations
 * of that country are there. In the live mode an expired feed doesn't count either, as its trains have all run (#211);
 * the theoretical mode rides them (#280).
 */
final class CoverageService {

    private CoverageService() {
    }

    /** For each mode: country → the last day, as an epoch day, on which its feeds' trains run. */
    static Map<NetworkMode, Map<String, Integer>> lastDays(ServedGraph served, int todayEpochDay) {
        Map<String, String> homes = HomeCountries.bySource(served.stations().values());
        Map<NetworkMode, Map<String, Integer>> lastDays = new EnumMap<>(NetworkMode.class);
        TimetableEnds.bySource(served, todayEpochDay).forEach((mode, bySource) -> {
            Map<String, Integer> byCountry = new HashMap<>();
            bySource.forEach((source, lastDay) -> {
                if (homes.containsKey(source)) byCountry.merge(homes.get(source), lastDay, Math::max);
            });
            lastDays.put(mode, byCountry);
        });
        return lastDays;
    }

    /** {@code lastDays} of one mode. */
    static Coverage on(int todayEpochDay, Map<String, Integer> lastDays) {
        return new Coverage(lastDays.entrySet().stream()
                .filter(country -> country.getValue() >= todayEpochDay)
                .map(Map.Entry::getKey)
                .sorted()
                .toList());
    }
}
