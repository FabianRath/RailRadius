package com.railradius.service;

import com.railradius.dto.DebugStation;
import com.railradius.dto.StationLabel;

import java.util.Comparator;
import java.util.List;

/** The stations of the admin's debug overlay: those with coordinates and an edge, the most connected first. */
public final class DebugStations {

    private DebugStations() {
    }

    public static List<DebugStation> of(TransitGraph graph) {
        return StationLabels.of(graph.served()).stream()
                .filter(label -> label.getImportance() > 0)
                .sorted(Comparator.comparingInt(StationLabel::getImportance).reversed())
                .map(label -> new DebugStation(label.getId(),
                        label.getName() != null ? label.getName() : label.getId(),
                        label.getLatitude(), label.getLongitude(), label.getImportance()))
                .toList();
    }
}
