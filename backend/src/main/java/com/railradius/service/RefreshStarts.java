package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.List;

/** The stations {@link StoreComparison} searches from in both stores, from {@code refresh-starts.txt}. */
record RefreshStarts(List<String> stationIds) {

    private static final String RESOURCE = "/refresh-starts.txt";

    // Format: station ID, a space, the name for the reader
    RefreshStarts() {
        this(ResourceLines.read(RESOURCE).stream().map(line -> line.split(" ", 2)[0]).toList());
    }
}
