package com.railradius.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A region's station IDs by their numbers in the names files of one version, and each ID's number. */
record NumberedIds(List<String> ids, Map<String, Integer> numbers) {

    static final int NO_NUMBER = -1;

    static NumberedIds of(List<String> ids) {
        Map<String, Integer> numbers = HashMap.newHashMap(ids.size());
        ids.forEach(id -> numbers.put(id, numbers.size()));
        return new NumberedIds(ids, numbers);
    }

    int numberOf(String stationId) {
        return numbers.getOrDefault(stationId, NO_NUMBER);
    }
}
